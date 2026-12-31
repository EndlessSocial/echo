// Private-poll invites, v2 — used by the browser and the relays.
//
// The Gun graph is public, so codes are never written to it. Each code is the seed of a key pair:
//   polls/<id>/inviteManifest      { json, sig }  the public keys of all codes, signed by the poll's author
//   polls/<id>/inviteClaims/<key>  { json, sig }  who used the code, signed with the code's own key
// Reading the graph therefore reveals neither a code nor a way to use or block one.
//
// Polls made before v2 hold plaintext codes under inviteCodes / inviteCodesByCode.
import { schnorr } from '@noble/curves/secp256k1.js';
import { sha256 } from '@noble/hashes/sha2.js';
import { bytesToHex, hexToBytes } from '@noble/hashes/utils.js';
import { canonicalJSON } from './canonical.js';

export const INVITE_CODE_LENGTH = 16;
export const MAX_INVITE_KEYS = 200;
const HEX_KEY = /^[0-9a-f]{64}$/;

const digest = (text) => sha256(new TextEncoder().encode(text));
export const normalizeInviteCode = (raw) => String(raw || '').trim().toUpperCase();

function sign(payload, privateKeyHex) {
  return bytesToHex(schnorr.sign(digest(payload), hexToBytes(privateKeyHex)));
}
function verify(payload, sig, pub) {
  try { return schnorr.verify(hexToBytes(sig), digest(payload), hexToBytes(pub)); } catch { return false; }
}

export function inviteKeyPair(pollId, code) {
  const privateKey = bytesToHex(digest(`interpoll/poll-invite/v2:${pollId}:${normalizeInviteCode(code)}`));
  return { privateKey, publicKey: bytesToHex(schnorr.getPublicKey(hexToBytes(privateKey))) };
}

export function buildInviteManifest(pollId, codes, authorPrivateKey) {
  const json = canonicalJSON({ v: 2, purpose: 'interpoll/poll-invite-manifest', pollId, keys: codes.map((c) => inviteKeyPair(pollId, c).publicKey).sort() });
  return { json, sig: sign(json, authorPrivateKey) };
}

/** The invite keys of a poll, or null when the manifest is missing or was not signed by the poll's author. */
export function readInviteManifest(record, pollId, authorPubkey) {
  if (typeof record?.json !== 'string' || record.json.length > 20_000 || typeof record.sig !== 'string') return null;
  if (!HEX_KEY.test(String(authorPubkey || ''))) return null;
  try {
    const m = JSON.parse(record.json);
    if (m?.v !== 2 || m.purpose !== 'interpoll/poll-invite-manifest' || m.pollId !== pollId) return null;
    if (!Array.isArray(m.keys) || m.keys.length > MAX_INVITE_KEYS || !m.keys.every((k) => HEX_KEY.test(k))) return null;
    return verify(record.json, record.sig, authorPubkey) ? m.keys : null;
  } catch { return null; }
}

/** state: 'reserved' (until reservedUntil), 'used' (final) or 'free'. */
export function buildInviteClaim({ pollId, code, voter, state, reservedUntil = 0, reservationId = '', at = Date.now() }) {
  const { privateKey, publicKey } = inviteKeyPair(pollId, code);
  const json = canonicalJSON({ v: 2, purpose: 'interpoll/poll-invite-claim', pollId, key: publicKey, voter, state, reservedUntil, reservationId, at });
  return { key: publicKey, record: { json, sig: sign(json, privateKey) } };
}

export function readInviteClaim(record, pollId, key) {
  if (typeof record?.json !== 'string' || record.json.length > 2_000 || typeof record.sig !== 'string') return null;
  try {
    const c = JSON.parse(record.json);
    if (c?.v !== 2 || c.purpose !== 'interpoll/poll-invite-claim' || c.pollId !== pollId || c.key !== key) return null;
    if (!['reserved', 'used', 'free'].includes(c.state) || !Number.isFinite(c.at) || !HEX_KEY.test(String(c.voter))) return null;
    return verify(record.json, record.sig, key) ? c : null;
  } catch { return null; }
}

/** A claim may be replaced only by a newer one, and never once the code is used. */
export function inviteClaimReplaces(next, previous) {
  if (!next) return false;
  if (!previous) return true;
  if (previous.state === 'used') return next.state === 'used' && next.voter === previous.voter;
  return next.at >= previous.at;
}

/**
 * Does `code` open a private poll, given the stored rows of its key list and of that code?
 * The author's signed list decides alone. A plaintext code row carries no signature, so it only counts for
 * polls without a list, made before there was one.
 * @param {Array<{ soul: string, data: string }>} rows
 */
export function codeOpensPoll(rows, base, pollId, authorPubkey, code) {
  const row = (soul) => rows.find((r) => r.soul === soul);
  const manifest = row(`${base}/inviteManifest`);
  if (manifest) {
    let keys = null;
    try { keys = readInviteManifest(JSON.parse(manifest.data), pollId, authorPubkey); } catch { /* unreadable */ }
    return !!keys && keys.includes(inviteKeyPair(pollId, code).publicKey);
  }
  return !!row(`${base}/inviteCodesByCode/${code}`);
}
