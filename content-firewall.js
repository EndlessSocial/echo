// Content firewall for the Gun relay — rejects bot-style creation of posts,
// comments and polls before Gun sees the write.
//
// Installed on each Gun WebSocket (see installContentFirewall). For every put
// that creates a content node it requires:
//   1. a valid proof-of-work stamp (shared-validation/contentPow.js) that is
//      fresh relative to the relay clock, and
//   2. the sender's IP to be under the per-IP creation rate limit.
// Writes to content the relay already holds (counters, peer re-syncs) pass, so
// legacy unstamped content keeps working. "Holds" means a durable record with
// createdAt — a bare metadata node cannot be used to smuggle content in.
//
// Author-owned fields of a held record (title, text, author, ...) change only with the
// author's signature; see shared-validation/authorship.js. The nodes around a record are
// guarded too: links may only point at their own child, option texts are fixed once
// written, and private-poll invite records must be signed.
//
// Reads that would list private data (DM rooms, invite codes) get no answer.
//
// Every put is also refused when it touches something on the moderation blocklist, or carries a
// write state far ahead of the relay clock (Gun would hold such a write in memory until then).
//
// Rejected puts are dropped and answered with a Gun error ack, so the client
// sees a failed write instead of a silent timeout.

import { verifyContentPow } from './shared-validation/contentPow.js';
import { checkContentCreation, checkContentUpdate, isCompleteRecord } from './shared-validation/authorship.js';
import { inviteClaimReplaces, readInviteClaim, readInviteManifest } from './shared-validation/pollInvites.js';

const CONTENT_SOUL = /^v\d+\/(?:communities\/[^/]+\/)?(posts|comments|polls)\/([^/]+)$/;
const KIND = { posts: 'post', comments: 'comment', polls: 'poll' };

const PLURAL = { post: 'posts', comment: 'comments', poll: 'polls' };
const COMMUNITY_SOUL = /^(v\d+)\/communities\/([^/]+)\//;

// Souls whose links Gun clients follow to reach content.
const CONTENT_TREE = /^v\d+(?:\/(?:communities|posts|polls|comments)(?:\/.*)?)?$/;
// Post and poll nodes live in exactly two places; anything deeper only imitates one.
const STRAY_CONTENT = /^v\d+\/(?!communities\/[^/]+\/(?:posts|polls)(?:\/|$))[^/]+\/(?:.*\/)?(?:posts|polls)\//;
const CONTENT_INDEX = /^v\d+\/(?:communities\/[^/]+\/)?(?:posts|polls|comments)$/;
const OPTION_SOUL = /^(v\d+\/(?:communities\/[^/]+\/)?polls\/[^/]+)\/options\/([^/]+)$/;
const INVITE_SOUL = /^(v\d+\/(?:communities\/[^/]+\/)?polls\/([^/]+))\/(?:inviteManifest|inviteClaims\/([^/]+))$/;

// Who talks to whom: older clients list every DM room under both users' public nodes.
const DM_INDEX = /^v\d+\/users\/[^/]+\/rooms(?:\/|$)/;
// Nodes whose keys or children give away DM pairs or invite codes when read whole.
const LISTING_PRIVATE = /^v\d+\/(?:chats|(?:communities\/[^/]+\/)?polls\/[^/]+\/inviteCodesByCode)$/;
const CODE_LIST = /^v\d+\/(?:communities\/[^/]+\/)?polls\/[^/]+\/inviteCodes(?:\/|$)/;

/** Nodes that public reads (Gun, /db/soul, /db/search) never return. */
export function isPrivateSoul(soul) {
  return typeof soul === 'string' && (DM_INDEX.test(soul) || CODE_LIST.test(soul));
}

/** Nodes that may be read one key at a time, but not listed. */
export function isUnlistableSoul(soul) {
  return typeof soul === 'string' && LISTING_PRIVATE.test(soul);
}

/** Should this Gun `get` be ignored? */
function privateRead(get) {
  const soul = get?.['#'];
  if (soul && typeof soul === 'object') return Object.values(soul).some((v) => PRIVATE_HINT.test(String(v)));
  if (isPrivateSoul(soul)) return true;
  return isUnlistableSoul(soul) && typeof get['.'] !== 'string';
}

/** A link inside the content tree must point at the child it is named after. */
function badLink(soul, node) {
  if (!CONTENT_TREE.test(soul) || !node || typeof node !== 'object') return false;
  const index = CONTENT_INDEX.test(soul);
  // The community copy of an item shares the sub-nodes (comments) of the main one.
  const copy = /^(v\d+)\/communities\/[^/]+\/((?:posts|polls)\/[^/]+)$/.exec(soul);
  return Object.entries(node).some(([key, value]) => {
    if (key === '_' || value === null || value === undefined) return false;
    if (typeof value === 'object') return value['#'] !== `${soul}/${key}` && !(copy && value['#'] === `${copy[1]}/${copy[2]}/${key}`);
    return index; // an index holds links only
  });
}

const PRIVATE_HINT = /rooms|chats|inviteCodes/;
const DEFAULT_LIMITS = { perMinute: 6, perHour: 60 };
// Generous on purpose: device clocks that are hours off keep working.
const MAX_STATE_AHEAD_MS = 24 * 60 * 60 * 1000;

function stateTooFarAhead(node, t) {
  const states = node && typeof node === 'object' ? node._?.['>'] : null;
  if (!states || typeof states !== 'object') return false;
  return Object.values(states).some(s => Number(s) > t + MAX_STATE_AHEAD_MS);
}

/** Parse a content soul into { kind, id }, or null for anything else. */
export function classifySoul(soul) {
  const m = typeof soul === 'string' ? CONTENT_SOUL.exec(soul) : null;
  return m ? { kind: KIND[m[1]], id: m[2] } : null;
}

/**
 * @param {object} opts
 * @param {(soul: string) => Promise<object|null|undefined>} opts.loadRecord  the stored node for a soul,
 *   null when there is none, undefined when the store cannot answer (writes to it are then let through)
 * @param {(soul: string, node: object) => boolean} [opts.isBlocked]  moderation blocklist check
 * @param {'enforce'|'log'} [opts.mode]
 * @param {{perMinute:number, perHour:number}} [opts.limits]
 * @param {() => number} [opts.now]
 * @param {(msg: string) => void} [opts.log]
 */
export function createContentFirewall(opts) {
  const {
    loadRecord,
    isBlocked = () => false,
    mode = 'enforce',
    limits = DEFAULT_LIMITS,
    now = () => Date.now(),
    log = (msg) => console.warn(msg),
    nearby = null, // optional createNearbyFirewall() — location records under <ns>/nearby
  } = opts;

  const recent = new Map(); // soul -> record accepted moments ago, before the store has it
  const creations = new Map(); // ip -> [{ t, key }]

  async function stored(soul) {
    let rec;
    try { rec = await loadRecord(soul); } catch { rec = undefined; }
    return rec || recent.get(soul) || rec;
  }

  function rememberRecord(soul, node) {
    if (recent.size >= 5_000) recent.delete(recent.keys().next().value);
    const { _, ...fields } = node;
    recent.set(soul, fields);
  }

  // Root and community copies of one item share an id: charge it once.
  function underRateLimit(ip, key) {
    const t = now();
    const list = (creations.get(ip) || []).filter(e => t - e.t < 3_600_000);
    if (list.some(e => e.key === key)) { creations.set(ip, list); return true; }
    const lastMinute = list.filter(e => t - e.t < 60_000).length;
    if (lastMinute >= limits.perMinute || list.length >= limits.perHour) {
      creations.set(ip, list);
      return false;
    }
    list.push({ t, key });
    creations.set(ip, list);
    return true;
  }

  const sweep = setInterval(() => {
    const t = now();
    for (const [ip, list] of creations) {
      const kept = list.filter(e => t - e.t < 3_600_000);
      if (kept.length) creations.set(ip, kept); else creations.delete(ip);
    }
  }, 300_000);
  if (sweep.unref) sweep.unref();

  /**
   * Check one soul/node pair from a put. Resolves to null (allowed) or an
   * error code.
   */
  async function checkNode(soul, node, ip) {
    if (isBlocked(soul, node)) return 'blocked';
    if (stateTooFarAhead(node, now())) return 'state-too-far-ahead';
    if (DM_INDEX.test(soul)) return 'private-index';
    if (STRAY_CONTENT.test(soul)) return 'bad-path';
    if (badLink(soul, node)) return 'foreign-link';
    if (!node || typeof node !== 'object') return null;

    const option = OPTION_SOUL.exec(soul);
    if (option) return checkOption(soul, node, option[1], option[2]);
    const invite = INVITE_SOUL.exec(soul);
    if (invite) return checkInvite(soul, node, invite[1], invite[2], invite[3]);

    const content = classifySoul(soul);
    if (!content) return null;

    const existing = await stored(soul);
    if (existing === undefined) return null;
    if (existing && existing.createdAt) return checkContentUpdate(content.kind, existing, node);

    // New here. Another copy of the same item (root and community paths share ids) sets the terms.
    const community = COMMUNITY_SOUL.exec(soul);
    const ns = soul.slice(0, soul.indexOf('/'));
    const plural = PLURAL[content.kind];
    let siblingSoul = null;
    if (community) siblingSoul = `${ns}/${plural}/${content.id}`;
    else if (typeof node.communityId === 'string' && node.communityId) siblingSoul = `${ns}/communities/${node.communityId}/${plural}/${content.id}`;
    const sibling = siblingSoul ? await stored(siblingSoul) : null;
    if (sibling && isCompleteRecord(content.kind, sibling)) {
      const clash = checkContentUpdate(content.kind, sibling, node);
      if (clash) return clash;
    }

    const stamped = verifyContentPow({
      kind: content.kind,
      id: content.id,
      createdAt: node.createdAt,
      authorId: typeof node.authorId === 'string' ? node.authorId : '',
      powNonce: node.powNonce,
    }, { fresh: true, now: now() });
    if (!stamped) return 'content-pow-required';

    if (node.id !== undefined && node.id !== content.id) return 'id-mismatch';
    if (community && typeof node.communityId === 'string' && node.communityId !== community[2]) return 'community-mismatch';
    const err = checkContentCreation(content.kind, node);
    if (err) return err;
    if (!underRateLimit(ip, `${content.kind}:${content.id}`)) return 'rate-limited';
    rememberRecord(soul, node);
    return null;
  }

  // An option's id and text are fixed once written, and a poll that has its options gets no more.
  async function checkOption(soul, node, pollSoul, key) {
    if (node.text === undefined && node.id === undefined) return null;
    const existing = await stored(soul);
    if (existing === undefined) return null;
    if (existing && (existing.id || existing.text)) {
      const clash = ['id', 'text'].some((f) => node[f] !== undefined && existing[f] && String(node[f]) !== String(existing[f]));
      return clash ? 'author-signature-required' : null;
    }
    const index = await stored(`${pollSoul}/options`);
    const keys = index ? Object.keys(index).filter((k) => k !== '_') : [];
    return keys.length >= 2 && !keys.includes(key) ? 'author-signature-required' : null;
  }

  // Invite records are signed: the list by the poll's author, each claim by the code's own key.
  async function checkInvite(soul, node, pollSoul, pollId, key) {
    const existing = await stored(soul);
    if (existing === undefined) return null;
    if (key) {
      const next = readInviteClaim(node, pollId, key);
      if (!next) return 'invite-signature-required';
      return inviteClaimReplaces(next, readInviteClaim(existing, pollId, key)) ? null : 'invite-already-used';
    }
    const poll = await stored(pollSoul);
    if (!readInviteManifest(node, pollId, poll?.authorPubkey)) return 'invite-signature-required';
    return existing?.json && existing.json !== node.json ? 'author-signature-required' : null;
  }

  /**
   * Filter one raw WebSocket frame.
   * @returns {Promise<{ raw: string|null, rejected: Array<{ id: string, err: string }> }>}
   *   raw is the frame to pass on (null when every message in it was dropped).
   *   A frame holding a put is passed on re-serialised, so Gun reads exactly
   *   what was checked here.
   */
  async function filterFrame(raw, ip) {
    const text = typeof raw === 'string' ? raw : raw?.toString?.();
    // Cheap skip for frames that cannot hold a put, whichever way the key is spelled in JSON.
    if (typeof text !== 'string' || (!text.includes('put') && !text.includes('\\u') && !PRIVATE_HINT.test(text))) return { raw, rejected: [] };
    let parsed;
    try { parsed = JSON.parse(text); } catch { return mode === 'enforce' ? { raw: null, rejected: [] } : { raw, rejected: [] }; }
    const list = Array.isArray(parsed) ? parsed : [parsed];

    const rejected = [];
    const kept = [];
    let hasPut = false;
    let dropped = false;
    for (const msg of list) {
      // Gun batches are arrays of message objects; nothing else in one is a message.
      if (mode === 'enforce' && (!msg || typeof msg !== 'object' || Array.isArray(msg))) { dropped = true; continue; }
      if (mode === 'enforce' && msg?.get && privateRead(msg.get)) { dropped = true; continue; }
      const put = msg && typeof msg === 'object' ? msg.put : null;
      if (!put || typeof put !== 'object') { kept.push(msg); continue; }
      hasPut = true;
      let err = null;
      try {
        for (const soul of Object.keys(put)) {
          err = await checkNode(soul, put[soul], ip);
          if (!err && nearby) err = await nearby.checkNode(soul, put[soul], ip);
          if (err) break;
        }
      } catch { err = 'invalid-put'; }
      if (!err) { kept.push(msg); continue; }
      const firstSoul = Object.keys(put).find(s => classifySoul(s) || /(^|\/)nearby(\/|$)/.test(s)) || Object.keys(put)[0] || '?';
      log(`[content-firewall] ${mode === 'enforce' ? 'rejected' : 'would reject'} ${firstSoul} from ${ip}: ${err}`);
      if (mode === 'enforce') rejected.push({ id: msg['#'], err });
      else kept.push(msg);
    }

    if (!hasPut && !dropped) return { raw, rejected };
    if (!kept.length) return { raw: null, rejected };
    return { raw: JSON.stringify(Array.isArray(parsed) ? kept : kept[0]), rejected };
  }

  return { filterFrame, checkNode, classifySoul };
}

/**
 * Client IP behind nginx, mirroring security-utils' rate limiter. nginx sets
 * X-Real-IP from $remote_addr, so it cannot be spoofed by the client. Headers
 * like CF-Connecting-IP are deliberately ignored: the relay is not behind
 * Cloudflare, so a client could set them to dodge the rate limit.
 */
export function clientIpFromRequest(req) {
  const h = req?.headers || {};
  return h['x-real-ip']
    || String(h['x-forwarded-for'] || '').split(',')[0].trim()
    || req?.socket?.remoteAddress
    || 'unknown';
}

/**
 * Wrap a ws connection so every 'message' event passes through the firewall
 * before any listener (including Gun's) sees it. Frames are processed in
 * order per socket; rejected puts get a Gun error ack.
 */
export function installContentFirewall(ws, req, firewall) {
  const ip = clientIpFromRequest(req);
  const emit = ws.emit.bind(ws);
  let queue = Promise.resolve();

  ws.emit = function (event, ...args) {
    if (event !== 'message') return emit(event, ...args);
    queue = queue
      .then(() => firewall.filterFrame(args[0], ip))
      .then(({ raw, rejected }) => {
        for (const r of rejected) {
          if (!r.id || ws.readyState !== 1) continue;
          try {
            ws.send(JSON.stringify({ '@': r.id, err: r.err, '#': Math.random().toString(36).slice(2, 11) }));
          } catch { /* socket closed */ }
        }
        if (raw !== null) emit('message', raw, ...args.slice(1));
      })
      .catch((err) => { console.error('[content-firewall] frame failed:', err?.message || err); }); // never wedge the socket
    return true;
  };
}
