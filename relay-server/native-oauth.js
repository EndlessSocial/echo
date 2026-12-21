// native-oauth.js — OAuth for the Capacitor app: PKCE-bound one-time codes.
//
// The app's WebView origin never receives the relay's cookies, so the OAuth
// callback redirects to the app scheme with a short-lived single-use code. Only
// the holder of the PKCE verifier (generated inside the app) can redeem it, so
// another app that registers the same custom scheme gets nothing usable.
import { createHash, randomBytes, timingSafeEqual } from 'node:crypto';

export const NATIVE_OAUTH_REDIRECTS = new Set(['com.interpoll.app://auth/callback']);
const CODE_TTL_MS = 2 * 60_000;
const CODES_MAX = 1000;
/** code → { sessionId, jwt, user, challenge, expiresAt } */
const codes = new Map();

/** null = web flow; false = malformed native request; object = native params. */
export function parseNativeOAuthStart(url) {
  if (url.searchParams.get('platform') !== 'native') return null;
  const redirect = url.searchParams.get('redirect_uri') || '';
  const challenge = url.searchParams.get('code_challenge') || '';
  if (!NATIVE_OAUTH_REDIRECTS.has(redirect)) return false;
  if ((url.searchParams.get('code_challenge_method') || 'S256') !== 'S256') return false;
  if (!/^[A-Za-z0-9_-]{43}$/.test(challenge)) return false;
  return { native: true, nativeRedirect: redirect, challenge };
}

export function issueNativeCode({ sessionId, jwt, user, challenge }, now = Date.now()) {
  for (const [c, e] of codes) if (e.expiresAt < now) codes.delete(c);
  if (codes.size >= CODES_MAX) codes.delete(codes.keys().next().value);
  const code = randomBytes(32).toString('base64url');
  codes.set(code, { sessionId, jwt, user, challenge, expiresAt: now + CODE_TTL_MS });
  return code;
}

/** Single use: the code is consumed even when the verifier is wrong. */
export function redeemNativeCode(code, verifier, now = Date.now()) {
  if (typeof code !== 'string' || !code) return null;
  const entry = codes.get(code);
  codes.delete(code);
  if (!entry || entry.expiresAt < now) return null;
  if (typeof verifier !== 'string' || !/^[A-Za-z0-9_-]{43,128}$/.test(verifier)) return null;
  const a = Buffer.from(createHash('sha256').update(verifier).digest('base64url'));
  const b = Buffer.from(String(entry.challenge));
  if (a.length !== b.length || !timingSafeEqual(a, b)) return null;
  return entry;
}
