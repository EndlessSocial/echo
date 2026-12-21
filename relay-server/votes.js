// votes.js — Vote policy, authorization, commit, and sealed request validation
import { sanitizeId, parseBodyWithLimit, sendError, validateHttpRequest, verifyContentHash, verifySignature, verifyHashcashPoW, ErrorCodes, makeError, replayProtector } from './config.js';
import {
  voteRegistry, voteRegistryOperational, pollPolicyRegistry,
  commitVoteSlot, reserveVoteSlot, saveVoteRegistrySync, MAX_VOTE_REGISTRY,
  RECEIPT_LOG_FILE, normalizePollPolicyRecord,
} from './persistence.js';
import { db, queryMySQL } from './db.js';
import { getSecureSession } from './auth.js';
import { fs } from './config.js';

// ─── Sealed request validation ────────────────────────────────────────────────
export function validateSealedRequest(endpoint, data, schemaEndpoint = null) {
  if (!data || typeof data !== 'object' || Array.isArray(data)) {
    return { ok: false, status: 400, payload: makeError(ErrorCodes.SCHEMA_INVALID, 'invalid request payload') };
  }
  if (schemaEndpoint) {
    const validation = validateHttpRequest(schemaEndpoint, data);
    if (!validation.valid) return { ok: false, status: 400, payload: makeError(ErrorCodes.SCHEMA_INVALID, validation.errors) };
  }
  if (!verifyContentHash(data)) return { ok: false, status: 400, payload: makeError(ErrorCodes.HASH_INVALID, 'Content hash verification failed') };
  if (!verifySignature(data)) return { ok: false, status: 401, payload: makeError(ErrorCodes.SIGNATURE_INVALID, 'Signature verification failed') };
  if (!verifyHashcashPoW({ ...data, type: endpoint })) return { ok: false, status: 400, payload: makeError(ErrorCodes.POW_INVALID, 'Proof-of-work verification failed') };
  const replay = replayProtector.check({ ...data, type: endpoint });
  if (!replay.fresh) return { ok: false, status: 409, payload: makeError(ErrorCodes.REPLAY_DETECTED, replay.reason) };
  return { ok: true };
}

export function validateSealedVoteRequest(endpoint, data) {
  return validateSealedRequest(endpoint, data, endpoint);
}

// ─── Policy resolution ────────────────────────────────────────────────────────
export function resolveRequireLoginPolicy(pollId) {
  if (!pollId || !pollPolicyRegistry.has(pollId)) return null;
  const record = pollPolicyRegistry.get(pollId);
  const normalized = normalizePollPolicyRecord(record);
  return normalized ? normalized.requireLogin : null;
}

export async function resolveVoteKeysForRequest(req, pollId, deviceId, voterPubkey, requireLogin) {
  if (requireLogin) {
    const user    = await getSecureSession(req);
    const userSub = sanitizeId(String(user?.sub || ''), 128);
    if (!userSub) return { ok: false, status: 401, reason: 'authentication required for this poll' };
    const provider = sanitizeId(String(user?.provider || 'oauth'), 32) || 'oauth';
    return { ok: true, identityKey: `${pollId}:oauth:${provider}:${userSub}`, legacyKey: null };
  }
  const pub = String(voterPubkey || '').trim();
  const identityKey = pub ? `${pollId}:${pub}` : `${pollId}:${deviceId}`;
  const legacyKey   = deviceId && identityKey !== `${pollId}:${deviceId}` ? `${pollId}:${deviceId}` : null;
  return { ok: true, identityKey, legacyKey };
}

// ─── Poll policy owner lookup (DB) ───────────────────────────────────────────
export async function fetchPollPolicyOwnerRecord(pollId) {
  if (!db || !pollId) return null;
  const escaped = pollId.replace(/[%_\\]/g, '\\$&');
  const rows = await queryMySQL(
    `SELECT data FROM gun_nodes WHERE soul LIKE ? ESCAPE ? OR soul LIKE ? ESCAPE ? OR soul = ? OR soul = ? LIMIT 10`,
    [`v2/communities/%/polls/${escaped}`, '\\', `communities/%/polls/${escaped}`, '\\', `v2/polls/${pollId}`, `polls/${pollId}`]
  );
  for (const row of rows || []) {
    try {
      const d = JSON.parse(row.data);
      if (!d?.id || String(d.id) !== pollId) continue;
      const authorPubkey = sanitizeId(String(d.authorPubkey || ''), 130);
      if (authorPubkey) return { authorPubkey, authorId: sanitizeId(String(d.authorId || ''), 128) };
    } catch {}
  }
  return null;
}

// ─── Vote commit handler (shared by /api/vote-record and /api/vote-confirm) ──
export function handleVoteCommit(req, res, routePath, validationEndpoint = 'vote-record') {
  parseBodyWithLimit(req, res, 4096).then(async (data) => {
    if (!data) return;
    try {
      const sealedValidation = validateSealedVoteRequest(validationEndpoint, data);
      if (!sealedValidation.ok) {
        res.writeHead(sealedValidation.status, { 'Content-Type': 'application/json' });
        res.end(JSON.stringify({ ok: false, reason: sealedValidation.payload.error?.message || 'invalid vote record request' }));
        return;
      }
      const pollId           = sanitizeId(String(data.pollId || ''), 128);
      const deviceId         = sanitizeId(String(data.deviceId || ''), 128);
      const reservationToken = String(data.reservationToken || '').trim();
      if (!pollId || !deviceId || !reservationToken) {
        res.writeHead(400, { 'Content-Type': 'application/json' });
        res.end(JSON.stringify({ ok: false, reason: 'missing or invalid pollId, deviceId, or reservationToken' }));
        return;
      }
      const voterPubkey  = String(data._pub || '');
      const requireLogin = resolveRequireLoginPolicy(pollId);
      if (requireLogin == null) {
        res.writeHead(409, { 'Content-Type': 'application/json' });
        res.end(JSON.stringify({ ok: false, reason: 'poll vote policy unavailable' }));
        return;
      }
      const keyResult = await resolveVoteKeysForRequest(req, pollId, deviceId, voterPubkey, requireLogin);
      if (!keyResult.ok) {
        res.writeHead(keyResult.status, { 'Content-Type': 'application/json' });
        res.end(JSON.stringify({ ok: false, reason: keyResult.reason }));
        return;
      }
      const { identityKey, legacyKey } = keyResult;
      if (voteRegistry.has(identityKey) || (legacyKey && voteRegistry.has(legacyKey))) {
        res.writeHead(200, { 'Content-Type': 'application/json' });
        res.end(JSON.stringify({ ok: true, alreadyRecorded: true }));
        return;
      }
      const commitResult = commitVoteSlot(identityKey, reservationToken, deviceId);
      if (!commitResult.ok) {
        res.writeHead(409, { 'Content-Type': 'application/json' });
        res.end(JSON.stringify({ ok: false, reason: commitResult.reason }));
        return;
      }
      if (legacyKey && voteRegistry.size < MAX_VOTE_REGISTRY) {
        voteRegistry.add(legacyKey);
        saveVoteRegistrySync();
      }
      // Chain cross-check
      if (db) {
        try {
          const [rows] = await db.execute(
            `SELECT COUNT(*) as count FROM chain_blocks WHERE poll_id = ? AND device_id = ? AND action_type = 'vote' LIMIT 1`,
            [pollId, deviceId]
          );
          if (rows[0].count > 0) {
            voteRegistry.add(identityKey);
            saveVoteRegistrySync();
            res.writeHead(200, { 'Content-Type': 'application/json' });
            res.end(JSON.stringify({ ok: true, alreadyRecorded: true }));
            return;
          }
        } catch (err) {
          console.warn('[chain-dedup] MySQL cross-check failed:', err.message);
        }
      }
      fs.appendFile(RECEIPT_LOG_FILE, JSON.stringify({ type: routePath.slice('/api/'.length), pollId, deviceId, timestamp: Date.now() }) + '\n', () => {});
      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({ ok: true, alreadyRecorded: commitResult.alreadyRecorded }));
    } catch (err) {
      sendError(res, 500, 'Vote record failed', err, routePath);
    }
  });
}