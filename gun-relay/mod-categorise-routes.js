import crypto from 'node:crypto';
import { getCategorisationQueueStats, queueForCategorisation, CATEGORIES, NSFW_TYPES } from '../relay-server/auto-categorise.js';

// Use CATEGORIES directly from auto-categorise.js — single source of truth.
const VALID_CATEGORIES = CATEGORIES;
const VALID_NSFW       = NSFW_TYPES;

const GUN_NAMESPACE = process.env.GUN_NAMESPACE || 'v3';

export function registerCategoriseRoutes(app, requireSecret, db, gun) {

  // GET /admin/categorisation-stats
  app.get('/admin/categorisation-stats', async (req, res) => {
    if (!requireSecret(req, res, 'ADMIN_SECRET')) return;
    try {
      let queueStats = { queued: 0, maxQueue: 500, apiReady: false };
      try { queueStats = getCategorisationQueueStats(); } catch {}

      if (!db) {
        res.writeHead(200, { 'Content-Type': 'application/json' });
        res.end(JSON.stringify({ queue: queueStats, categories: [], counts: { uncategorised: 0, nsfw: 0, controversial: 0 } }));
        return;
      }

      const [catRows] = await db.execute(
        'SELECT category, COUNT(*) as count FROM search_index WHERE category IS NOT NULL AND category != "" GROUP BY category ORDER BY count DESC'
      );
      const [[{ uncategorised }]] = await db.execute(
        'SELECT COUNT(*) as uncategorised FROM search_index WHERE category IS NULL OR category = ""'
      );
      // nsfw is now an enum — count anything that isn't 'none'
      const [[{ nsfw }]] = await db.execute(
        `SELECT COUNT(*) as nsfw FROM search_index WHERE nsfw IS NOT NULL AND nsfw != 'none' AND nsfw != ''`
      );
      const [[{ controversial }]] = await db.execute(
        'SELECT COUNT(*) as controversial FROM search_index WHERE controversial = 1'
      );

      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({ queue: queueStats, categories: catRows, counts: { uncategorised, nsfw, controversial } }));
    } catch (err) {
      console.error('[mod-categorise] stats error:', err.message);
      res.writeHead(500, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({ error: err.message }));
    }
  });

  // GET /admin/mod/categorise-list
  app.get('/admin/mod/categorise-list', async (req, res) => {
    if (!requireSecret(req, res, 'ADMIN_SECRET')) return;
    if (!db) { res.writeHead(503); res.end(JSON.stringify({ error: 'DB unavailable' })); return; }
    try {
      const tab      = req.query.tab      || 'uncategorised';
      const category = req.query.category || '';
      const type     = req.query.type     || '';
      const locale   = req.query.locale   || '';
      const limit    = Math.min(parseInt(req.query.limit  || '50', 10), 200);
      const offset   = Math.max(parseInt(req.query.offset || '0',  10), 0);

      const conditions = [];
      const params     = [];

      if (tab === 'uncategorised') {
        conditions.push('(category IS NULL OR category = "")');
      } else if (tab === 'nsfw') {
        conditions.push(`nsfw IS NOT NULL AND nsfw != 'none' AND nsfw != ''`);
      } else if (tab === 'controversial') {
        conditions.push('controversial = 1');
      }
      if (category) { conditions.push('category = ?');        params.push(category); }
      if (type)     { conditions.push('type = ?');            params.push(type); }
      if (locale)   { conditions.push('locale = ?');          params.push(locale); }

      const where = conditions.length ? 'WHERE ' + conditions.join(' AND ') : '';

      const [[{ total }]] = await db.execute(
        'SELECT COUNT(*) as total FROM search_index ' + where, params
      );
      const [rows] = await db.execute(
        `SELECT id, type, title, content, category, tags, sentiment, nsfw,
                controversial, evergreen, locale, created_at
         FROM search_index ` + where +
        ' ORDER BY created_at DESC LIMIT ' + limit + ' OFFSET ' + offset,
        params
      );

      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({ items: rows, total }));
    } catch (err) {
      console.error('[mod-categorise] list error:', err.message);
      res.writeHead(500, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({ error: err.message }));
    }
  });

  // POST /admin/mod/categorise — admin manual override
  app.post('/admin/mod/categorise', async (req, res) => {
    if (!requireSecret(req, res, 'ADMIN_SECRET')) return;
    if (!db) { res.writeHead(503); res.end(JSON.stringify({ error: 'DB unavailable' })); return; }
    try {
      const {
        itemId, category, tags = [],
        nsfw = 'none', controversial = false, evergreen = true, locale = 'global',
      } = req.body || {};

      if (!itemId || !category) {
        res.writeHead(400, { 'Content-Type': 'application/json' });
        res.end(JSON.stringify({ error: 'itemId and category are required' }));
        return;
      }
      if (!VALID_CATEGORIES.includes(category)) {
        res.writeHead(400, { 'Content-Type': 'application/json' });
        res.end(JSON.stringify({ error: 'Invalid category: ' + category }));
        return;
      }
      if (!VALID_NSFW.includes(nsfw)) {
        res.writeHead(400, { 'Content-Type': 'application/json' });
        res.end(JSON.stringify({ error: 'Invalid nsfw value: ' + nsfw }));
        return;
      }

      const tagStr = Array.isArray(tags) ? tags.slice(0, 5).join(',') : String(tags);
      await db.execute(
        `UPDATE search_index
         SET category = ?, tags = ?, nsfw = ?,
             controversial = ?, evergreen = ?, locale = ?
         WHERE id = ?`,
        [category, tagStr, nsfw, controversial ? 1 : 0, evergreen ? 1 : 0, locale, itemId]
      );
      await writeToGun(gun, db, itemId, { category, tags: tagStr, nsfw, controversial, evergreen, locale });
      console.info('[mod-categorise] Override:', itemId, '→', category, '| nsfw:', nsfw);
      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({ ok: true, itemId, category, tags: tagStr, nsfw }));
    } catch (err) {
      console.error('[mod-categorise] override error:', err.message);
      res.writeHead(500, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({ error: err.message }));
    }
  });

  // POST /admin/mod/requeue-uncategorised
  app.post('/admin/mod/requeue-uncategorised', async (req, res) => {
    if (!requireSecret(req, res, 'ADMIN_SECRET')) return;
    if (!db) { res.writeHead(503); res.end(JSON.stringify({ error: 'DB unavailable' })); return; }
    try {
      const limit = Math.min(parseInt((req.body && req.body.limit) || '500', 10), 2000);
      const [rows] = await db.execute(
        'SELECT id, type, title, content, community FROM search_index WHERE (category IS NULL OR category = "") ORDER BY created_at DESC LIMIT ' + limit
      );
      if (rows.length === 0) {
        res.writeHead(200, { 'Content-Type': 'application/json' });
        res.end(JSON.stringify({ ok: true, queued: 0, message: 'Nothing to queue' }));
        return;
      }
      let queued = 0;
      for (const row of rows) {
        queueForCategorisation(row.id, row.type || 'post', { title: row.title, content: row.content }, function(result) {
          const tagStr = Array.isArray(result.tags) ? result.tags.join(',') : (result.tags || '');
          db.execute(
            `UPDATE search_index
             SET category = ?, tags = ?, sentiment = ?, nsfw = ?,
                 controversial = ?, evergreen = ?, locale = ?
             WHERE id = ?`,
            [
              result.category, tagStr, result.sentiment, result.nsfw || 'none',
              result.controversial ? 1 : 0,
              result.evergreen !== false ? 1 : 0, result.locale || 'global',
              row.id,
            ]
          ).catch(function(e) { console.warn('[requeue] MySQL update failed:', e.message); });
          writeToGun(gun, db, row.id, {
            category: result.category, tags: tagStr, nsfw: result.nsfw || 'none',
            controversial: result.controversial,
            evergreen: result.evergreen, locale: result.locale,
          });
        });
        queued++;
      }
      console.info('[mod-categorise] Requeue:', queued, 'posts queued');
      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({ ok: true, queued, message: queued + ' posts queued' }));
    } catch (err) {
      console.error('[mod-categorise] requeue error:', err.message);
      res.writeHead(500, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({ error: err.message }));
    }
  });

  // POST /internal/categorise-write
  // Called by gun-relay's writeCategrisationResultLocal() after the AI worker runs.
  // Behind nginx every request arrives from 127.0.0.1, so the socket address alone
  // proves nothing: proxied requests (forwarding headers) are refused, and when
  // INTERNAL_SECRET is set the caller must present it.
  app.post('/internal/categorise-write', async (req, res) => {
    const ip = req.socket.remoteAddress || '';
    const proxied = !!(req.headers['x-forwarded-for'] || req.headers['x-real-ip'] || req.headers['forwarded']);
    if ((!ip.includes('127.0.0.1') && !ip.includes('::1')) || proxied) {
      res.writeHead(403); res.end('Forbidden'); return;
    }
    const secret = process.env.INTERNAL_SECRET;
    if (secret) {
      const got = String(req.headers['x-internal-secret'] || '');
      const a = Buffer.from(got), b = Buffer.from(secret);
      if (a.length !== b.length || !crypto.timingSafeEqual(a, b)) { res.writeHead(403); res.end('Forbidden'); return; }
    }
    const { id, category, tags, sentiment, nsfw, controversial, evergreen, locale } = req.body || {};
    if (typeof id !== 'string' || !/^[A-Za-z0-9_.:-]{1,200}$/.test(id)
      || typeof category !== 'string' || !/^[a-z0-9-]{1,40}$/.test(category)
      || (nsfw != null && !['none', 'sexual', 'violence', 'language', 'other-adult'].includes(String(nsfw)))) {
      res.writeHead(400); res.end('Invalid id, category or nsfw'); return;
    }
    try {
      const tagStr = Array.isArray(tags) ? tags.join(',') : (tags || '');
      if (db) {
        await db.execute(
          `UPDATE search_index
           SET category = ?, tags = ?, sentiment = ?, nsfw = ?,
               controversial = ?, evergreen = ?, locale = ?
           WHERE id = ?`,
          [
            category, tagStr, sentiment || null, nsfw || 'none',
            controversial ? 1 : 0,
            evergreen !== false ? 1 : 0, locale || 'global',
            id,
          ]
        ).catch(err => console.warn('[categorise-write] MySQL update failed:', err.message));
      }
      await writeToGun(gun, db, id, { category, tags: tagStr, nsfw: nsfw || 'none', controversial, evergreen, locale });
      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({ ok: true }));
    } catch (err) {
      res.writeHead(500, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({ error: err.message }));
    }
  });
}

// Write category data to every Gun soul where this post/poll lives.
// The client reads from gun.get('communities') and gun.get('posts') — no namespace.
async function writeToGun(gun, db, id, data) {
  try {
    const isPoll = id.startsWith('poll-');
    const bucket = isPoll ? 'polls' : 'posts';

    gun.get(bucket).get(id).put(data);

    if (db) {
      try {
        const [rows] = await db.execute(
          'SELECT community FROM search_index WHERE id = ? LIMIT 1', [id]
        );
        if (rows.length > 0 && rows[0].community) {
          gun.get('communities').get(rows[0].community).get(bucket).get(id).put(data);
        }
      } catch (dbErr) {
        console.warn('[categorise-write] DB community lookup failed:', dbErr.message);
      }
    }

    console.info(`[categorise-write] Gun written: ${id} → ${data.category || '?'} | nsfw: ${data.nsfw || 'none'}`);
  } catch (err) {
    console.warn('[categorise-write] Gun write failed:', err.message);
  }
}