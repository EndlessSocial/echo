// persistence.js — Vote registry, poll policy, message cache (file-based)
import { URL } from 'url';
import { fs, crypto, VOTE_RESERVATION_SECRET, PENDING_VOTE_TTL_MS, MAX_PENDING_VOTE_RESERVATIONS } from './config.js';

export const DATA_DIR = new URL('./data', import.meta.url).pathname;
export const RECEIPT_LOG_FILE = `${DATA_DIR}/storage.txt`;
export const MESSAGE_CACHE_FILE = `${DATA_DIR}/message-cache.json`;

if (!fs.existsSync(DATA_DIR)) fs.mkdirSync(DATA_DIR, { recursive: true });

const VOTE_REGISTRY_FILE        = `${DATA_DIR}/vote-registry.json`;
const VOTE_REGISTRY_BACKUP_FILE = `${DATA_DIR}/vote-registry.backup.json`;
const VOTE_REGISTRY_TMP_FILE    = `${DATA_DIR}/vote-registry.tmp.json`;
const POLL_POLICY_FILE          = `${DATA_DIR}/poll-policy.json`;
const POLL_POLICY_BACKUP_FILE   = `${DATA_DIR}/poll-policy.backup.json`;
const POLL_POLICY_TMP_FILE      = `${DATA_DIR}/poll-policy.tmp.json`;
export const MAX_VOTE_REGISTRY  = 500_000;

export let voteRegistry = new Set();
export let voteRegistryOperational = true;
export const pendingVoteReservations = new Map();
export const pollPolicyRegistry = new Map();

// ─── Poll policy normalization ─────────────────────────────────────────────────
export function normalizePollPolicyRecord(record) {
  if (typeof record === 'boolean') {
    return { requireLogin: record, ownerPubkey: '', ownerProvider: '', ownerSub: '' };
  }
  if (!record || typeof record !== 'object' || Array.isArray(record)) return null;
  if (typeof record.requireLogin !== 'boolean') return null;
  return {
    requireLogin: record.requireLogin,
    ownerPubkey:  typeof record.ownerPubkey  === 'string' ? record.ownerPubkey  : '',
    ownerProvider: typeof record.ownerProvider === 'string' ? record.ownerProvider : '',
    ownerSub:     typeof record.ownerSub     === 'string' ? record.ownerSub     : '',
  };
}

// ─── Loaders ──────────────────────────────────────────────────────────────────
function loadVoteRegistryFromFile(filePath) {
  const data = JSON.parse(fs.readFileSync(filePath, 'utf8'));
  if (!Array.isArray(data)) throw new Error('vote registry is not an array');
  voteRegistry = new Set(data.filter(e => typeof e === 'string' && e.length > 0));
}

function loadPollPolicyFromFile(filePath) {
  const data = JSON.parse(fs.readFileSync(filePath, 'utf8'));
  if (!data || typeof data !== 'object' || Array.isArray(data)) throw new Error('poll policy registry is not an object');
  pollPolicyRegistry.clear();
  for (const [pollId, record] of Object.entries(data)) {
    const normalized = normalizePollPolicyRecord(record);
    if (typeof pollId === 'string' && pollId.length > 0 && normalized) {
      pollPolicyRegistry.set(pollId, normalized);
    }
  }
}

// Load on startup
try {
  if (fs.existsSync(VOTE_REGISTRY_FILE)) {
    loadVoteRegistryFromFile(VOTE_REGISTRY_FILE);
    console.log(`Loaded ${voteRegistry.size} vote records from disk`);
  } else if (fs.existsSync(VOTE_REGISTRY_BACKUP_FILE)) {
    loadVoteRegistryFromFile(VOTE_REGISTRY_BACKUP_FILE);
    console.log(`Recovered ${voteRegistry.size} vote records from backup`);
  }
} catch (err) {
  console.error('Failed to load primary vote registry, trying backup:', err.message);
  try {
    if (fs.existsSync(VOTE_REGISTRY_BACKUP_FILE)) {
      loadVoteRegistryFromFile(VOTE_REGISTRY_BACKUP_FILE);
      console.log(`Recovered ${voteRegistry.size} vote records from backup`);
    } else {
      voteRegistryOperational = false;
    }
  } catch (backupErr) {
    console.error('Failed to load backup vote registry:', backupErr.message);
    voteRegistryOperational = false;
  }
}

try {
  if (fs.existsSync(POLL_POLICY_FILE)) {
    loadPollPolicyFromFile(POLL_POLICY_FILE);
    console.log(`Loaded ${pollPolicyRegistry.size} poll policy entries from disk`);
  } else if (fs.existsSync(POLL_POLICY_BACKUP_FILE)) {
    loadPollPolicyFromFile(POLL_POLICY_BACKUP_FILE);
    console.log(`Recovered ${pollPolicyRegistry.size} poll policy entries from backup`);
  }
} catch (err) {
  console.error('Failed to load primary poll policy registry, trying backup:', err.message);
  try {
    if (fs.existsSync(POLL_POLICY_BACKUP_FILE)) {
      loadPollPolicyFromFile(POLL_POLICY_BACKUP_FILE);
      console.log(`Recovered ${pollPolicyRegistry.size} poll policy entries from backup`);
    }
  } catch (backupErr) {
    console.error('Failed to load backup poll policy registry:', backupErr.message);
  }
}

// ─── Savers ───────────────────────────────────────────────────────────────────
let _voteRegistrySaving = false;
export function saveVoteRegistry() {
  if (_voteRegistrySaving) return;
  _voteRegistrySaving = true;
  const data = JSON.stringify([...voteRegistry]);
  fs.writeFile(VOTE_REGISTRY_TMP_FILE, data, (err) => {
    _voteRegistrySaving = false;
    if (err) {
      voteRegistryOperational = false;
      console.error('Failed to save vote registry:', err.message);
      return;
    }
    try {
      fs.renameSync(VOTE_REGISTRY_TMP_FILE, VOTE_REGISTRY_FILE);
      fs.writeFileSync(VOTE_REGISTRY_BACKUP_FILE, data);
      voteRegistryOperational = true;
    } catch (writeErr) {
      voteRegistryOperational = false;
      console.error('Failed to finalize vote registry save:', writeErr.message);
    }
  });
}

export function saveVoteRegistrySync() {
  try {
    const data = JSON.stringify([...voteRegistry]);
    fs.writeFileSync(VOTE_REGISTRY_TMP_FILE, data);
    fs.renameSync(VOTE_REGISTRY_TMP_FILE, VOTE_REGISTRY_FILE);
    fs.writeFileSync(VOTE_REGISTRY_BACKUP_FILE, data);
    voteRegistryOperational = true;
  } catch (err) {
    voteRegistryOperational = false;
    console.error('Failed to save vote registry:', err.message);
    throw err;
  }
}

let _pollPolicySaving = false;
export function savePollPolicyRegistry() {
  if (_pollPolicySaving) return;
  _pollPolicySaving = true;
  const data = JSON.stringify(Object.fromEntries(pollPolicyRegistry));
  fs.writeFile(POLL_POLICY_TMP_FILE, data, (err) => {
    _pollPolicySaving = false;
    if (err) { console.error('Failed to save poll policy registry:', err.message); return; }
    try {
      fs.renameSync(POLL_POLICY_TMP_FILE, POLL_POLICY_FILE);
      fs.writeFileSync(POLL_POLICY_BACKUP_FILE, data);
    } catch (writeErr) {
      console.error('Failed to finalize poll policy registry save:', writeErr.message);
    }
  });
}

export function savePollPolicyRegistrySync() {
  try {
    const data = JSON.stringify(Object.fromEntries(pollPolicyRegistry));
    fs.writeFileSync(POLL_POLICY_TMP_FILE, data);
    fs.renameSync(POLL_POLICY_TMP_FILE, POLL_POLICY_FILE);
    fs.writeFileSync(POLL_POLICY_BACKUP_FILE, data);
  } catch (err) {
    console.error('Failed to save poll policy registry:', err.message);
    throw err;
  }
}

// ─── Message cache ────────────────────────────────────────────────────────────
const MAX_CACHED_MESSAGES = 500;
const CACHEABLE_MESSAGE_TYPES = new Set(['new-poll', 'new-event', 'new-post']);
// The cache only bridges the gap until a new client has loaded the feed over HTTP, so old and
// oversized entries are left to the feed.
const MESSAGE_CACHE_TTL_MS = Number(process.env.MESSAGE_CACHE_TTL_MS) || 7 * 24 * 60 * 60 * 1000;
const MAX_CACHED_MESSAGE_CHARS = 65_536;
export let messageCache = [];
try {
  if (fs.existsSync(MESSAGE_CACHE_FILE)) {
    const raw = JSON.parse(fs.readFileSync(MESSAGE_CACHE_FILE, 'utf8'));
    messageCache = raw.filter(m => {
      const t = typeof m?.type === 'string' ? m.type : '';
      return CACHEABLE_MESSAGE_TYPES.has(t) && !m._flagged && !m.data?._flagged
        && Number(m._cachedAt) > Date.now() - MESSAGE_CACHE_TTL_MS;
    });
  }
} catch { messageCache = []; }

export function cacheMessage(msg) {
  if (!msg?.type || msg._flagged || msg.data?._flagged) return;
  const t = typeof msg.type === 'string' ? msg.type : '';
  if (!CACHEABLE_MESSAGE_TYPES.has(t)) return;
  if (JSON.stringify(msg).length > MAX_CACHED_MESSAGE_CHARS) return;
  messageCache.push({ ...msg, _cachedAt: Date.now() });
  while (messageCache.length > MAX_CACHED_MESSAGES) messageCache.shift();
}

/** Cached messages still within their TTL. Entries are in time order, so expired ones lead. */
export function liveCachedMessages(now = Date.now()) {
  while (messageCache.length && !(messageCache[0]._cachedAt > now - MESSAGE_CACHE_TTL_MS)) messageCache.shift();
  return messageCache;
}

/** Drop everything naming a removed post or poll, so new clients are not sent it again. */
export function purgeCachedContent(contentId) {
  if (typeof contentId !== 'string' || contentId.length < 8) return;
  for (let i = messageCache.length - 1; i >= 0; i--) {
    if (JSON.stringify(messageCache[i]).includes(contentId)) messageCache.splice(i, 1);
  }
}

export function saveMessageCache() {
  try { fs.writeFileSync(MESSAGE_CACHE_FILE, JSON.stringify(messageCache)); }
  catch (err) { console.error('Failed to save message cache:', err.message); }
}

// ─── Vote reservation helpers ──────────────────────────────────────────────────
export function cleanupPendingVoteReservations(now = Date.now()) {
  for (const [key, r] of pendingVoteReservations) {
    if (r.expiresAt <= now) pendingVoteReservations.delete(key);
  }
}

export function hasPendingVoteReservation(key, now = Date.now()) {
  const r = pendingVoteReservations.get(key);
  if (!r) return false;
  if (r.expiresAt <= now) { pendingVoteReservations.delete(key); return false; }
  return true;
}

function signReservationToken(key, reservationId, expiresAt) {
  return crypto.createHmac('sha256', VOTE_RESERVATION_SECRET)
    .update(`${key}:${reservationId}:${expiresAt}`).digest('base64url');
}

function issueReservationToken(key, reservationId, expiresAt) {
  return `${reservationId}.${expiresAt}.${signReservationToken(key, reservationId, expiresAt)}`;
}

function parseReservationToken(token) {
  if (typeof token !== 'string') return null;
  const parts = token.split('.');
  if (parts.length !== 3) return null;
  const [reservationId, expiresAtRaw, signature] = parts;
  const expiresAt = Number.parseInt(expiresAtRaw, 10);
  if (!reservationId || !Number.isFinite(expiresAt) || !signature) return null;
  return { reservationId, expiresAt, signature };
}

function isValidReservationToken(token, key, now = Date.now()) {
  const parsed = parseReservationToken(token);
  if (!parsed) return { valid: false, reason: 'invalid reservation token', parsed: null };
  if (parsed.expiresAt <= now) return { valid: false, reason: 'vote authorization expired', parsed };
  const expectedSignature = signReservationToken(key, parsed.reservationId, parsed.expiresAt);
  if (expectedSignature.length !== parsed.signature.length) return { valid: false, reason: 'invalid reservation token', parsed };
  const expectedBuffer = Buffer.from(expectedSignature);
  const signatureBuffer = Buffer.from(parsed.signature);
  if (!crypto.timingSafeEqual(expectedBuffer, signatureBuffer)) return { valid: false, reason: 'invalid reservation token', parsed };
  return { valid: true, reason: null, parsed };
}

export function reserveVoteSlot(key, deviceId, now = Date.now()) {
  if (!voteRegistryOperational) return { ok: false, reason: 'vote registry unavailable' };
  cleanupPendingVoteReservations(now);
  if (voteRegistry.has(key) || hasPendingVoteReservation(key, now)) return { ok: false, reason: 'already voted or vote pending' };
  if (pendingVoteReservations.size >= MAX_PENDING_VOTE_RESERVATIONS) return { ok: false, reason: 'vote authorization busy, please retry' };
  const expiresAt = now + PENDING_VOTE_TTL_MS;
  const reservationId = crypto.randomBytes(12).toString('hex');
  pendingVoteReservations.set(key, { expiresAt, reservationId, deviceId });
  return { ok: true, reservationToken: issueReservationToken(key, reservationId, expiresAt) };
}

export function commitVoteSlot(key, reservationToken, deviceId, now = Date.now()) {
  if (!voteRegistryOperational) return { ok: false, reason: 'vote registry unavailable' };
  cleanupPendingVoteReservations(now);
  const tokenValidation = isValidReservationToken(reservationToken, key, now);
  if (!tokenValidation.valid) return { ok: false, reason: tokenValidation.reason };
  const pending = pendingVoteReservations.get(key);
  if (!pending || pending.expiresAt <= now) {
    pendingVoteReservations.delete(key);
    return { ok: false, reason: 'vote not authorized or authorization expired' };
  }
  if (pending.reservationId !== tokenValidation.parsed.reservationId) return { ok: false, reason: 'vote not authorized for this reservation' };
  if (pending.deviceId !== deviceId) return { ok: false, reason: 'vote not authorized for this device' };
  if (voteRegistry.has(key)) { pendingVoteReservations.delete(key); return { ok: true, alreadyRecorded: true }; }
  pendingVoteReservations.delete(key);
  if (voteRegistry.size >= MAX_VOTE_REGISTRY) return { ok: false, reason: 'vote registry full' };
  voteRegistry.add(key);
  try {
    saveVoteRegistrySync();
  } catch {
    voteRegistry.delete(key);
    return { ok: false, reason: 'vote registry persistence failed' };
  }
  return { ok: true, alreadyRecorded: false };
}