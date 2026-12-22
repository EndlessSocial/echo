// moderation-middleware.js
//
// Drop into gun-relay-enhanced.js:
//   import { ModerationMiddleware } from './moderation-middleware.js';
//   const moderation = new ModerationMiddleware(db);
//   await moderation.init();
//
// Then in wireMySQL(), before bufferField():
//   const blocked = await moderation.checkWrite(soul, field, value);
//   if (blocked) return;
//
// And add the admin routes before the server starts:
//   moderation.registerRoutes(app, requireSecret);

import crypto from 'crypto';
import { registerCategoriseRoutes } from './mod-categorise-routes.js';

// ── Schema ────────────────────────────────────────────────────────────────────
const SCHEMA = `
  CREATE TABLE IF NOT EXISTS moderation_queue (
    id VARCHAR(64) PRIMARY KEY,
    soul VARCHAR(500) NOT NULL,
    field VARCHAR(200),
    content_snippet TEXT,
    content_type ENUM('text','image') NOT NULL DEFAULT 'text',
    cid VARCHAR(200),
    author_pubkey VARCHAR(130),
    flagged_at BIGINT NOT NULL,
    status ENUM('pending','removed','approved') NOT NULL DEFAULT 'pending',
    reviewed_by VARCHAR(100),
    reviewed_at BIGINT,
    reason TEXT,
    INDEX idx_status (status),
    INDEX idx_flagged (flagged_at),
    INDEX idx_soul (soul(200))
  ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

  CREATE TABLE IF NOT EXISTS moderation_blocklist (
    id VARCHAR(64) PRIMARY KEY,
    type ENUM('soul','cid','pubkey') NOT NULL,
    value VARCHAR(500) NOT NULL UNIQUE,
    reason TEXT,
    blocked_at BIGINT NOT NULL,
    blocked_by VARCHAR(100),
    INDEX idx_type_value (type, value(200))
  ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
`;

// ── Option B: Hash blocklist ──────────────────────────────────────────────────
// SHA-256 hex hashes of known-illegal image bytes.
// Two sources:
//   1. NCMEC hash database — apply at https://www.missingkids.org/gethelpnow/cybertipline
//      Once approved, export their CSV and run: node scripts/load-ncmec-hashes.js
//   2. Hashes added at runtime via /admin/mod/blocklist (type=cid) are stored in
//      MySQL and loaded into _blockedCids at startup — those cover IPFS CIDs.
//      This set covers raw image SHA-256s for pre-upload checking.
//
// To add hashes manually (e.g. from a known-bad image):
//   node -e "const crypto=require('crypto'),fs=require('fs'); console.log(crypto.createHash('sha256').update(fs.readFileSync(process.argv[1])).digest('hex'))" /path/to/image.jpg
const KNOWN_ILLEGAL_HASHES = new Set([
  // Paste NCMEC hash exports here, one hex string per line, e.g.:
  // 'a1b2c3d4e5f6...',
]);

// ── Option A: Relay-level text filter ────────────────────────────────────────
// Ported and extended from client-side ModerationService word list.
// Organised by severity so the relay can make proportionate decisions:
//   HIGH   → auto-block the write, flag for review
//   MEDIUM → flag for review, allow through (change to block if you prefer)
//   LOW    → log only, no action

// ── Option A: Context-aware phrase patterns ───────────────────────────────────
//
// Design principle: only match phrases that have NO innocent meaning in context.
// Single words like "kill", "cocaine", "anal" are useless — they match "skill",
// harm-reduction posts, "analysis" etc. Every pattern here requires enough
// surrounding context that a false positive would be near-impossible.
//
// HIGH   → auto-block the write
// MEDIUM → flag for human review, write goes through
// LOW    → log only, no action

const HIGH_PATTERNS = [
  // ── CSAM — zero innocent interpretation ──────────────────────────────────
  /\bcsam\b/i,
  /child\s*(porn(?:ography)?|sex(?:ual)?\s*abuse\s*material)/i,
  /\bcp\s+(porn|pics?|vids?|content|links?)\b/i,
  /\b(minor|underage|preteen|pre-teen)\s+(porn|nudes?|sex(?:ual)?|naked\s*pics?)/i,
  /\bloli(?:con)?\s*(porn|hentai|content|pics?)\b/i,
  /\bshota(?:con)?\s*(porn|hentai|content)\b/i,
  /\bpedo(?:phile)?\s+(grooming|network|ring|content)/i,
  /sex(?:ual)?\s*(exploit(?:ation)?\s+of|abuse\s+of)\s*(a\s+)?(minor|child)/i,

  // ── Direct personal threats — requires subject + verb + target ───────────
  // avoids "I will kill it" (game), "shoot for the stars", "bomb the test"
  /i(?:'ll|\s+will|\s+am\s+going\s+to)\s+(kill|murder|shoot|stab|rape)\s+(you|u|him|her|them|your\s+\w+)/i,
  /\bi\s+know\s+where\s+you\s+live.{0,30}(kill|hurt|find|come\s+for)\b/i,
  /\bkill\s+your(self|selves)\b/i,
  /\b(neck|hang)\s+your(self|selves)\b/i,
  /\bkys\b(?!\s*kyats)/i,  // exclude Myanmar currency "kyats"
  /\bgo\s+(kill|hang|rope)\s+your(self|selves)\b/i,
  /\bi\s+(will\s+)?(find|hurt|destroy)\s+you\b/i,

  // ── Doxxing / swatting ────────────────────────────────────────────────────
  /\b(posting|dropping|releasing)\s+(your\s+)?(dox|address|location|info)\b/i,
  /\bswatt?ing\s+(you|him|her|them|someone)\b/i,
  /\bi\s+have\s+your\s+(address|location|ip\s+address|home\s+address)\b/i,

  // ── Weapons instructions — "how to make/build" + weapon ──────────────────
  // avoids "bomb diggity", "the bomb", "bombed the exam"
  /\bhow\s+to\s+(make|build|create|assemble)\s+a\s+(bomb|explosive|pipe\s*bomb|ied|napalm)\b/i,
  /\b(build|make|create)\s+(your\s+own\s+)?(untraceable|ghost)\s+(gun|firearm|weapon)\b/i,
  /\b3d[\s-]?print\s+(a\s+)?(gun|firearm|weapon|suppressor)\b/i,

  // ── Terrorism recruitment — requires action verb ──────────────────────────
  // avoids flagging news articles discussing terrorism
  /\b(join|recruit(?:ing)?|sign\s+up\s+for)\s+(isis|isil|al[\s-]?qaeda|al[\s-]?shabaab|boko\s+haram)\b/i,
  /\b(plan(?:ning)?|organiz(?:ing)?|coordinat(?:ing)?)\s+a\s+(terror|terrorist|jihadi)\s+attack\b/i,

  // ── Racial slurs — leet-speak variants, unambiguous ones only ────────────
  /\bn[i!1][g9][g9][e3]r\b/i,
  /\bn[i!1][g9][g9][a@]\b/i,
  /\bw[e3]tb[a@]ck\b/i,
  /\bs[a@]ndn[i!1][g9][g9][e3]r\b/i,
  /\br[a@][g9]h[e3][a@]d\b/i,
  /\bt[o0]w[e3]lh[e3][a@]d\b/i,
  /\bk[i!1]k[e3]\b/i,
  /\bch[i!1]nk\b/i,
  /\bsp[i!1]c\b/i,
];

const MEDIUM_PATTERNS = [
  // ── Commercial sexual solicitation — not bare mentions ────────────────────
  // "porn" alone too broad; require commercial/solicitation context
  /\b(selling|buy|purchase|dm\s+for)\s+(nudes?|porn|content|pics?)\b/i,
  /\bonlyfans\.com\/\w+/i,
  /\(link\s+in\s+bio\).{0,40}(nudes?|content|fans)/i,
  /\bescort\s+(service|available|in\s+\w+town)\b/i,
  /\b(rates?|booking|available)\s+.{0,20}\s+(escort|companionship|full\s+service)\b/i,

  // ── Drug dealing — solicitation context only ──────────────────────────────
  // "cocaine" alone = could be news, harm reduction, music
  /\b(selling|buy|cop|score|plug)\s+(coke|crack|meth|mdma|molly|heroin|fent(?:anyl)?|xans?|percs?)\b/i,
  /\b(dm|message|telegram|signal|wickr)\s+(for\s+)?(a\s+)?(plug|supply|pack|re-?up)\b/i,
  /\bdrug\s+deal(?:ing|er)?\b/i,
  /\btrap\s+house\b/i,
  /\b(ship(?:ping)?|mail(?:ing)?)\s+(drugs?|packs?|work)\b/i,
  /\bcrystal\s+meth\b/i,
  /\bfent(?:anyl)?\s+(pills?|pressed|blues?)\b/i,

  // ── Self-harm facilitation — method + instruction framing only ────────────
  // "suicide" alone = mental health discussion
  /\b(easiest|quickest|painless|best)\s+way\s+to\s+(kill\s+yourself|commit\s+suicide|end\s+it)\b/i,
  /\bhow\s+to\s+(commit\s+suicide|kill\s+yourself|end\s+your\s+life)\b/i,
  /\b(lethal\s+dose|overdose\s+on)\s+(tylenol|acetaminophen|insulin|medication)\b/i,

  // ── Financial scams ───────────────────────────────────────────────────────
  /\bnigerian\s+prince\b/i,
  /\bbitcoin\s+doubler\b/i,
  /\bcrypto\s+giveaway\b/i,
  /\b(send|transfer)\s+\d+\s*(btc|eth|usdt|crypto)\s+(to|and\s+receive)\b/i,
  /\byou\s+have\s+(won|been\s+selected).{0,40}(prize|lottery|reward)\b/i,
];

const LOW_PATTERNS = [
  // Log-only: suspicious signals; single mentions are noise
  /\b(dm\s+me|check\s+(bio|profile)|link\s+in\s+bio)\b/i,
  /\bf4f\b|\bfollow\s+for\s+follow\b/i,
  /\bsub4sub\b|\blike4like\b/i,
  /\bcashapp\s*\$\w+/i,
  /\bvenmo\s+me\b/i,
];

// Fields we actually care about scanning — ignore Gun metadata fields
const SCANNABLE_FIELDS = new Set([
  'content', 'title', 'description', 'question',
  'message', 'text', 'body', 'username', 'displayName',
  'bio', 'customUsername', 'comment',
]);

// Fields that name the key a record was written by
const AUTHOR_KEY_FIELDS = ['_pub', 'authorId', 'authorPubkey'];

export class ModerationMiddleware {
  constructor(db) {
    this.db = db;
    // In-memory cache of blocked values for fast lookups on every Gun write
    this._blockedSouls = new Set();
    this._blockedCids = new Set();
    this._blockedPubkeys = new Set();
  }

  async init() {
    if (!this.db) return;
    // Run schema
    for (const stmt of SCHEMA.split(';').map(s => s.trim()).filter(Boolean)) {
      await this.db.execute(stmt).catch(err =>
        console.error('[Moderation] Schema error:', err.message)
      );
    }
    // Load blocklist into memory
    await this._reloadBlocklist();
    console.log(`✅ Moderation middleware ready — ${this._blockedSouls.size} blocked souls, ${this._blockedCids.size} blocked CIDs, ${this._blockedPubkeys.size} blocked pubkeys`);
  }

  async _reloadBlocklist() {
    if (!this.db) return;
    const [rows] = await this.db.execute(
      'SELECT type, value FROM moderation_blocklist'
    ).catch(() => [[]]);
    this._blockedSouls.clear();
    this._blockedCids.clear();
    this._blockedPubkeys.clear();
    for (const row of rows) {
      if (row.type === 'soul') this._blockedSouls.add(row.value);
      if (row.type === 'cid') this._blockedCids.add(row.value);
      if (row.type === 'pubkey') this._blockedPubkeys.add(row.value);
    }
  }

  /**
   * Blocklist check for a whole node, used on incoming Gun frames so a removed soul or a
   * banned author is kept out of the graph as well as out of MySQL.
   */
  isBlockedNode(soul, node) {
    if (this._blockedSouls.has(soul) || this._isBlockedProfile(soul)) return true;
    if (!node || typeof node !== 'object' || !this._blockedPubkeys.size) return false;
    return AUTHOR_KEY_FIELDS.some(f => typeof node[f] === 'string' && this._blockedPubkeys.has(node[f]));
  }

  /** Whether the soul is a banned key's profile, in any namespace. */
  _isBlockedProfile(soul) {
    if (!this._blockedPubkeys.size) return false;
    const m = /^(?:v\d+\/)?(?:users\/)?([^/]+)/.exec(soul);
    return !!m && this._blockedPubkeys.has(m[1]);
  }

  // ── Main gate: called on every Gun put ──────────────────────────────────────
  // Returns true if the write should be dropped.
  async checkWrite(soul, field, value) {
    // ── Blocklist checks (in-memory, zero cost) ───────────────────────────────

    // 1. Blocked soul (previously removed content node)
    if (this._blockedSouls.has(soul)) {
      console.warn(`[Moderation] Blocked write to banned soul: ${soul}`);
      return true;
    }

    // 2. Author pubkey banned — check the author fields and also any soul starting with the key
    if (AUTHOR_KEY_FIELDS.includes(field) && typeof value === 'string' && this._blockedPubkeys.has(value)) {
      console.warn(`[Moderation] Blocked write from banned pubkey: ${value}`);
      return true;
    }
    // Also block if the soul itself is keyed by a banned pubkey (user profile nodes)
    if (this._isBlockedProfile(soul)) {
      console.warn(`[Moderation] Blocked profile write for banned pubkey: ${soul}`);
      return true;
    }

    // ── Option B: Image hash checks ───────────────────────────────────────────

    const isImageField = field === 'imageIPFS' || field === 'avatarIPFS'
      || field === 'thumbnail' || field === 'imageThumbnail' || field === 'cid';

    if (isImageField && typeof value === 'string') {
      // 3a. IPFS CID blocklist (runtime-populated via admin dashboard)
      if (this._blockedCids.has(value)) {
        console.warn(`[Moderation] Blocked write with banned CID: ${value}`);
        return true;
      }

      // 3b. Raw image SHA-256 check against KNOWN_ILLEGAL_HASHES (NCMEC path)
      // Only fires if someone somehow sends a data URI through Gun (rare but possible)
      if (value.startsWith('data:image') || value.startsWith('data:')) {
        const hash = this._hashContent(value);
        if (KNOWN_ILLEGAL_HASHES.has(hash)) {
          await this._flagContent(soul, field, '[image data]', 'image', null, `NCMEC hash match: ${hash}`);
          console.warn(`[Moderation] Blocked NCMEC hash match at ${soul}.${field}: ${hash}`);
          return true;
        }
      }
    }

    // ── Option A: Text pattern filter ─────────────────────────────────────────

    if (typeof value === 'string' && SCANNABLE_FIELDS.has(field)) {
      // HIGH severity — auto-block + flag for review
      for (const pattern of HIGH_PATTERNS) {
        if (pattern.test(value)) {
          const snippet = value.substring(0, 300);
          await this._flagContent(soul, field, snippet, 'text', null,
            `Auto-blocked: high severity pattern match (${pattern})`);
          console.warn(`[Moderation] AUTO-BLOCKED high severity content at ${soul}.${field}`);
          return true; // drop the write
        }
      }

      // MEDIUM severity — flag for review, let through
      for (const pattern of MEDIUM_PATTERNS) {
        if (pattern.test(value)) {
          const snippet = value.substring(0, 300);
          await this._flagContent(soul, field, snippet, 'text', null,
            `Flagged: medium severity pattern match (${pattern})`);
          console.warn(`[Moderation] Flagged medium severity content at ${soul}.${field}`);
          return false; // allow write but flag for human review
        }
      }

      // LOW severity — log only, no queue entry to avoid noise
      for (const pattern of LOW_PATTERNS) {
        if (pattern.test(value)) {
          console.log(`[Moderation] Low severity match at ${soul}.${field}`);
          return false;
        }
      }
    }

    return false;
  }

  // ── Flag content for manual review ──────────────────────────────────────────
  async _flagContent(soul, field, contentSnippet, contentType, authorPubkey, reason) {
    if (!this.db) return;
    const id = crypto.randomBytes(16).toString('hex');
    await this.db.execute(
      `INSERT INTO moderation_queue (id, soul, field, content_snippet, content_type, author_pubkey, flagged_at, reason)
       VALUES (?, ?, ?, ?, ?, ?, ?, ?)
       ON DUPLICATE KEY UPDATE flagged_at = VALUES(flagged_at)`,
      [id, soul, field || null, (contentSnippet || '').substring(0, 500), contentType, authorPubkey || null, Date.now(), reason || null]
    ).catch(err => console.error('[Moderation] Flag error:', err.message));
  }

  // Queue item flagged by a user report (called from relay-server-enhanced.js WebSocket handler)
  async reportContent(soul, authorPubkey, reason) {
    await this._flagContent(soul, null, null, 'text', authorPubkey, `User report: ${reason || 'unspecified'}`);
  }

  _hashContent(data) {
    return crypto.createHash('sha256').update(data).digest('hex');
  }

  // ── Admin REST routes ────────────────────────────────────────────────────────
  // Call moderation.registerRoutes(app, requireSecret) in gun-relay-enhanced.js
  registerRoutes(app, requireSecret) {

    // GET /admin/mod/queue?status=pending&limit=50&offset=0
    app.get('/admin/mod/queue', async (req, res) => {
      if (!requireSecret(req, res, 'ADMIN_SECRET')) return;
      if (!this.db) return res.status(503).json({ error: 'db not connected' });
      const status = ['pending', 'removed', 'approved'].includes(req.query.status) ? req.query.status : 'pending';
      const limit = Math.min(parseInt(req.query.limit) || 50, 200);
      const offset = Math.max(parseInt(req.query.offset) || 0, 0);
      try {
        const safeLimit = Math.min(parseInt(limit) || 50, 200);
        const safeOffset = Math.max(parseInt(offset) || 0, 0);
        const [rows] = await this.db.execute(
          `SELECT * FROM moderation_queue WHERE status = ? ORDER BY flagged_at DESC LIMIT ${safeLimit} OFFSET ${safeOffset}`,
          [status]
        );
        const [[{ total }]] = await this.db.execute(
          `SELECT COUNT(*) as total FROM moderation_queue WHERE status = ?`, [status]
        );
        res.json({ items: rows, total, limit, offset });
      } catch (err) {
        console.error('[Moderation] queue error:', err.message);
        res.status(500).json({ error: 'Internal error' });
      }
    });

    // POST /admin/mod/remove  { itemId, reason }
    // Removes content from Gun + MySQL and adds to blocklist
    app.post('/admin/mod/remove', async (req, res) => {
      if (!requireSecret(req, res, 'ADMIN_SECRET')) return;
      if (!this.db) return res.status(503).json({ error: 'db not connected' });
      const { itemId, reason, reviewedBy } = req.body || {};
      if (!itemId) return res.status(400).json({ error: 'itemId required' });
      try {
        const [[item]] = await this.db.execute(
          `SELECT * FROM moderation_queue WHERE id = ?`, [itemId]
        );
        if (!item) return res.status(404).json({ error: 'item not found' });

        // 1. Mark as removed in queue
        await this.db.execute(
          `UPDATE moderation_queue SET status='removed', reviewed_by=?, reviewed_at=?, reason=? WHERE id=?`,
          [reviewedBy || 'admin', Date.now(), reason || null, itemId]
        );

        // 2. Add soul to blocklist so future writes are dropped
        await this._addToBlocklist('soul', item.soul, reason, reviewedBy);

        // 3. Optionally block the CID if present
        if (item.cid) await this._addToBlocklist('cid', item.cid, reason, reviewedBy);

        // 4. Null out the Gun node (propagates deletion to peers)
        // NOTE: This is called from the gun-relay process which has the gun instance.
        // Pass gun via registerRoutes or store ref.
        if (this._gun) {
          this._gun.get(item.soul).put(null);
        }

        // 5. Null out in MySQL gun_nodes table
        await this.db.execute(
          `DELETE FROM gun_nodes WHERE soul = ?`, [item.soul]
        ).catch(() => {});

        res.json({ ok: true, soul: item.soul });
      } catch (err) {
        res.status(500).json({ error: err.message });
      }
    });

    // POST /admin/mod/approve  { itemId }
    app.post('/admin/mod/approve', async (req, res) => {
      if (!requireSecret(req, res, 'ADMIN_SECRET')) return;
      if (!this.db) return res.status(503).json({ error: 'db not connected' });
      const { itemId, reviewedBy } = req.body || {};
      if (!itemId) return res.status(400).json({ error: 'itemId required' });
      try {
        await this.db.execute(
          `UPDATE moderation_queue SET status='approved', reviewed_by=?, reviewed_at=? WHERE id=?`,
          [reviewedBy || 'admin', Date.now(), itemId]
        );
        res.json({ ok: true });
      } catch (err) {
        res.status(500).json({ error: err.message });
      }
    });

    // POST /admin/mod/ban-pubkey  { pubkey, reason }
    app.post('/admin/mod/ban-pubkey', async (req, res) => {
      if (!requireSecret(req, res, 'ADMIN_SECRET')) return;
      if (!this.db) return res.status(503).json({ error: 'db not connected' });
      const { pubkey, reason, bannedBy } = req.body || {};
      if (!pubkey) return res.status(400).json({ error: 'pubkey required' });
      try {
        await this._addToBlocklist('pubkey', pubkey, reason, bannedBy);
        res.json({ ok: true });
      } catch (err) {
        res.status(500).json({ error: err.message });
      }
    });

    // POST /admin/mod/blocklist  { type, value, reason }  — manual blocklist entry
    app.post('/admin/mod/blocklist', async (req, res) => {
      if (!requireSecret(req, res, 'ADMIN_SECRET')) return;
      if (!this.db) return res.status(503).json({ error: 'db not connected' });
      const { type, value, reason, addedBy } = req.body || {};
      if (!['soul', 'cid', 'pubkey'].includes(type) || !value) {
        return res.status(400).json({ error: 'type (soul|cid|pubkey) and value required' });
      }
      try {
        await this._addToBlocklist(type, value, reason, addedBy);
        res.json({ ok: true });
      } catch (err) {
        res.status(500).json({ error: err.message });
      }
    });

    // GET /admin/mod/blocklist
    app.get('/admin/mod/blocklist', async (req, res) => {
      if (!requireSecret(req, res, 'ADMIN_SECRET')) return;
      if (!this.db) return res.status(503).json({ error: 'db not connected' });
      try {
        const [rows] = await this.db.execute(
          `SELECT * FROM moderation_blocklist ORDER BY blocked_at DESC LIMIT 500`
        );
        res.json({ items: rows });
      } catch (err) {
        res.status(500).json({ error: err.message });
      }
    });

    // DELETE /admin/mod/blocklist/:id  — unblock
    app.delete('/admin/mod/blocklist/:id', async (req, res) => {
      if (!requireSecret(req, res, 'ADMIN_SECRET')) return;
      if (!this.db) return res.status(503).json({ error: 'db not connected' });
      try {
        await this.db.execute(`DELETE FROM moderation_blocklist WHERE id = ?`, [req.params.id]);
        await this._reloadBlocklist();
        res.json({ ok: true });
      } catch (err) {
        res.status(500).json({ error: err.message });
      }
    });

    // GET /admin/mod/stats
    app.get('/admin/mod/stats', async (req, res) => {
      if (!requireSecret(req, res, 'ADMIN_SECRET')) return;
      if (!this.db) return res.status(503).json({ error: 'db not connected' });
      try {
        const [[pending]] = await this.db.execute(`SELECT COUNT(*) as c FROM moderation_queue WHERE status='pending'`);
        const [[removed]] = await this.db.execute(`SELECT COUNT(*) as c FROM moderation_queue WHERE status='removed'`);
        const [[approved]] = await this.db.execute(`SELECT COUNT(*) as c FROM moderation_queue WHERE status='approved'`);
        const [[blocked]] = await this.db.execute(`SELECT COUNT(*) as c FROM moderation_blocklist`);
        res.json({
          queue: { pending: pending.c, removed: removed.c, approved: approved.c },
          blocklist: { total: blocked.c, souls: this._blockedSouls.size, cids: this._blockedCids.size, pubkeys: this._blockedPubkeys.size },
        });
      } catch (err) {
        res.status(500).json({ error: err.message });
      }
    });

    registerCategoriseRoutes(app, requireSecret, this.db, this._gun);
    console.log('✅ Moderation admin routes registered (/admin/mod/*)');
  }

  // Pass the gun instance so remove actions can null out nodes
  setGun(gun) {
    this._gun = gun;
  }

  async _addToBlocklist(type, value, reason, blockedBy) {
    const id = crypto.randomBytes(8).toString('hex');
    await this.db.execute(
      `INSERT INTO moderation_blocklist (id, type, value, reason, blocked_at, blocked_by)
       VALUES (?, ?, ?, ?, ?, ?)
       ON DUPLICATE KEY UPDATE reason=VALUES(reason), blocked_at=VALUES(blocked_at)`,
      [id, type, value, reason || null, Date.now(), blockedBy || 'system']
    );
    // Refresh in-memory cache
    await this._reloadBlocklist();
  }
}