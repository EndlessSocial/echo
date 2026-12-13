// request-auth.js — proof that a client controls the Schnorr key (64-hex userId) it names.
//
// Two shapes, both verified with verifyRawSchnorr (sha256(data) then BIP-340, the same
// scheme as CryptoService.sign in the browser):
//   • WS register:  sig over `interpoll/ws-register/v1:<nonce>:<peerId>:<userId>`, where
//     <nonce> is the per-connection value the relay sent in its `welcome` frame. A captured
//     proof is useless on any other connection.
//   • HTTP:         `Authorization: Signed <pub>:<ts>:<sig>`, sig over
//     `interpoll/http/v1:<purpose>:<ts>`, ts within ±5 min of the relay clock.
import crypto from 'crypto';
import { verifyRawSchnorr } from '../shared-validation/signatures.js';

const HEX64  = /^[0-9a-f]{64}$/i;
const HEX128 = /^[0-9a-f]{128}$/i;
export const SIGNED_REQUEST_MAX_SKEW_MS = 5 * 60_000;

// compat: unsigned legacy uploads still work, but on a tight per-IP budget.
// enforce: unsigned uploads are rejected. Flip once no shipped client lacks signing.
export const UPLOAD_AUTH_MODE = process.env.UPLOAD_AUTH_MODE === 'enforce' ? 'enforce' : 'compat';

export function newRegisterNonce() {
  return crypto.randomBytes(16).toString('hex');
}

export function registerProofMessage(nonce, peerId, userId) {
  return `interpoll/ws-register/v1:${nonce}:${peerId}:${userId}`;
}

export function verifyRegisterProof(nonce, peerId, userId, sig) {
  if (!nonce || typeof userId !== 'string' || !HEX64.test(userId)) return false;
  if (typeof sig !== 'string' || !HEX128.test(sig)) return false;
  return verifyRawSchnorr(registerProofMessage(nonce, peerId, userId), sig, userId);
}

export function httpAuthMessage(purpose, ts) {
  return `interpoll/http/v1:${purpose}:${ts}`;
}

/** Returns the verified public key (as sent) for a `Signed` Authorization header, else null. */
export function verifySignedRequest(req, purpose, now = Date.now()) {
  const header = String(req.headers.authorization || '');
  if (!header.startsWith('Signed ')) return null;
  const [pub = '', tsStr = '', sig = ''] = header.slice(7).trim().split(':');
  const ts = Number(tsStr);
  if (!HEX64.test(pub) || !HEX128.test(sig) || !Number.isSafeInteger(ts)) return null;
  if (Math.abs(now - ts) > SIGNED_REQUEST_MAX_SKEW_MS) return null;
  return verifyRawSchnorr(httpAuthMessage(purpose, ts), sig, pub) ? pub : null;
}

/** Legacy `Authorization: Bearer <id>` value, or '' if absent. Unauthenticated: a claim only. */
export function legacyBearer(req) {
  const header = String(req.headers.authorization || '');
  return header.startsWith('Bearer ') ? header.slice(7).trim() : '';
}

export function timingSafeEqualStr(a, b) {
  const ab = Buffer.from(String(a ?? ''), 'utf8');
  const bb = Buffer.from(String(b ?? ''), 'utf8');
  if (ab.length !== bb.length) return false;
  return crypto.timingSafeEqual(ab, bb);
}
