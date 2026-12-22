// auth.js — JWT, secure sessions, OAuth helpers, bot detection
import crypto from 'crypto';
import https from 'https';
import { JWT_SECRET, OAUTH_STATE_COOKIE, sessions, PORT, TRUST_ISSUER_DOMAINS, sanitizeString } from './config.js';
import { db } from './db.js';
import { isFirstPartyRequest } from './request-auth.js';

// ─── Cookie utilities ─────────────────────────────────────────────────────────
export function appendSetCookie(res, cookie) {
  const existing = res.getHeader('Set-Cookie');
  if (!existing) { res.setHeader('Set-Cookie', [cookie]); return; }
  if (Array.isArray(existing)) { res.setHeader('Set-Cookie', [...existing, cookie]); return; }
  res.setHeader('Set-Cookie', [existing, cookie]);
}

export function getCookie(req, name) {
  const cookie = req.headers['cookie'] || '';
  const found = cookie.split(';').find(c => c.trim().startsWith(`${name}=`));
  return found ? found.split('=')[1] : null;
}

export function setOauthStateCookie(res, nonce) {
  appendSetCookie(res, `${OAUTH_STATE_COOKIE}=${nonce}; HttpOnly; Path=/; SameSite=Lax; Secure; Max-Age=600`);
}

export function clearOauthStateCookie(res) {
  appendSetCookie(res, `${OAUTH_STATE_COOKIE}=; HttpOnly; Path=/; SameSite=Lax; Secure; Max-Age=0`);
}

// ─── JWT ──────────────────────────────────────────────────────────────────────
export function generateSecureToken(bytes = 32) { return crypto.randomBytes(bytes).toString('base64url'); }

export function createJWT(payload, expiresIn = '7d') {
  const header = { alg: 'HS256', typ: 'JWT' };
  const exp    = Date.now() + (expiresIn === '7d' ? 7 * 24 * 60 * 60 * 1000 : 60 * 60 * 1000);
  const claims = { ...payload, exp, iat: Date.now() };
  const enc    = (o) => Buffer.from(JSON.stringify(o)).toString('base64url');
  const sig    = crypto.createHmac('sha256', JWT_SECRET).update(`${enc(header)}.${enc(claims)}`).digest('base64url');
  return `${enc(header)}.${enc(claims)}.${sig}`;
}

export function verifyJWT(token) {
  try {
    const [header, payload, signature] = token.split('.');
    const valid    = crypto.createHmac('sha256', JWT_SECRET).update(`${header}.${payload}`).digest('base64url');
    const validBuf = Buffer.from(valid, 'utf8');
    const sigBuf   = Buffer.from(signature, 'utf8');
    if (validBuf.length !== sigBuf.length || !crypto.timingSafeEqual(validBuf, sigBuf)) return null;
    const claims = JSON.parse(Buffer.from(payload, 'base64url').toString());
    if (!(Number.isFinite(claims.exp) && claims.exp > Date.now())) return null;
    return claims;
  } catch { return null; }
}

// ─── Sessions ─────────────────────────────────────────────────────────────────
/** Create a server-side session without touching cookies (shared by web + native). */
export async function createSession(req, user) {
  const sessionId  = generateSecureToken(32);
  const expiresAt  = Date.now() + (7 * 24 * 60 * 60 * 1000);
  const sessionData = { user, ip: req.socket.remoteAddress, userAgent: req.headers['user-agent'], createdAt: Date.now(), expiresAt };
  sessions.set(sessionId, sessionData);
  if (db) {
    await db.execute(
      `INSERT INTO sessions (session_id, user_id, ip_address, user_agent, created_at, expires_at, last_activity) VALUES (?, ?, ?, ?, ?, ?, ?)`,
      [sessionId, user.sub, sessionData.ip, sessionData.userAgent, Date.now(), expiresAt, Date.now()]
    );
  }
  // The profile travels in the token so a session can be restored after a relay restart.
  const jwt = createJWT({ sub: user.sub, email: user.email, name: user.name, picture: user.picture, provider: user.provider });
  return { sessionId, jwt };
}

export async function setSecureSession(res, req, user) {
  const { sessionId, jwt } = await createSession(req, user);
  appendSetCookie(res, `sessionId=${sessionId}; HttpOnly; Path=/; SameSite=Lax; Secure; Max-Age=604800`);
  appendSetCookie(res, `jwt=${jwt}; HttpOnly; Path=/; SameSite=Lax; Secure; Max-Age=604800`);
  return { sessionId, jwt };
}

/** Native-app bearer: `Authorization: Session <sessionId>.<jwt>`. A header is never
 *  attached by the browser on its own, so unlike the cookie it needs no origin gate. */
function getBearerSessionParts(req) {
  const h = String(req.headers['authorization'] || '');
  const m = /^Session ([A-Za-z0-9_-]{20,64})\.([A-Za-z0-9_\-.]+)$/.exec(h);
  return m ? { sid: m[1], jwt: m[2] } : null;
}

/** Reload a session the process no longer holds (restart, deploy) from its database row. */
async function restoreSession(sid, claims) {
  if (!db) return null;
  try {
    const [rows] = await db.execute(
      `SELECT user_id, created_at, expires_at FROM sessions WHERE session_id = ? AND expires_at > ?`, [sid, Date.now()]
    );
    const row = rows?.[0];
    // MySQL compares ids case-insensitively, but the token decides whose session this is.
    // The provider is part of a voter's identity: tokens from before it was included need a new login.
    if (!row || !claims.sub || !claims.provider || row.user_id !== claims.sub) return null;
    const user = {
      provider: claims.provider, sub: claims.sub, email: claims.email,
      name: claims.name || claims.email, picture: claims.picture || null,
    };
    const sessionData = { user, createdAt: Number(row.created_at), expiresAt: Number(row.expires_at) };
    sessions.set(sid, sessionData);
    return sessionData;
  } catch (err) {
    console.warn('[session] restore failed:', err.message);
    return null;
  }
}

export async function getSecureSession(req) {
  // Cookies from third-party pages are ignored (CSRF): those requests are served anonymously.
  // Covers sessions issued before the SameSite=Lax switch, which browsers still send cross-site.
  const bearer = getBearerSessionParts(req);
  if (!bearer && !isFirstPartyRequest(req)) return null;
  const sid  = bearer ? bearer.sid : getCookie(req, 'sessionId');
  const jwt  = bearer ? bearer.jwt : getCookie(req, 'jwt');
  if (!sid || !jwt) return null;
  const claims = verifyJWT(jwt);
  if (!claims) return null;
  const sessionData = sessions.get(sid) || await restoreSession(sid, claims);
  if (!sessionData) return null;
  if (sessionData.expiresAt <= Date.now()) {
    sessions.delete(sid);
    if (db) await db.execute(`DELETE FROM sessions WHERE session_id = ?`, [sid]);
    return null;
  }
  if (claims.sub !== sessionData.user?.sub) return null;
  if (db) await db.execute(`UPDATE sessions SET last_activity = ? WHERE session_id = ?`, [Date.now(), sid]);
  return sessionData.user;
}

// ─── Identity tier resolution ─────────────────────────────────────────────────
function parseIdentityIssuer(identityUsername) {
  const clean = sanitizeString(identityUsername || '', 120).trim();
  const at = clean.lastIndexOf('@');
  if (at <= 0 || at >= clean.length - 1) return '';
  return clean.slice(at + 1).toLowerCase();
}

function getEmailIssuer(user) {
  const email = sanitizeString(user?.email || '', 200).trim().toLowerCase();
  const at = email.lastIndexOf('@');
  if (at <= 0 || at >= email.length - 1) return '';
  return email.slice(at + 1);
}

export function resolveWsIdentityTier(sessionUser, identityUsername) {
  const claimedIssuer = parseIdentityIssuer(identityUsername);
  if (!claimedIssuer || !TRUST_ISSUER_DOMAINS.has(claimedIssuer)) return 'unverified';
  const emailIssuer = getEmailIssuer(sessionUser);
  if (!emailIssuer) return 'unverified';
  return emailIssuer === claimedIssuer ? 'trusted-issuer' : 'unverified';
}

// ─── OAuth HTTP helpers ───────────────────────────────────────────────────────
export function postForm(urlString, data) {
  return new Promise((resolve, reject) => {
    const url  = new URL(urlString);
    const body = new URLSearchParams(data).toString();
    const req  = https.request({
      method: 'POST', hostname: url.hostname, path: url.pathname + url.search,
      headers: { 'Content-Type': 'application/x-www-form-urlencoded', 'Content-Length': Buffer.byteLength(body) },
    }, (res) => {
      let chunks = '';
      res.on('data', d => chunks += d.toString());
      res.on('end', () => { try { resolve(JSON.parse(chunks || '{}')); } catch (e) { reject(e); } });
    });
    req.on('error', reject); req.write(body); req.end();
  });
}

export function getJson(urlString, headers = {}) {
  return new Promise((resolve, reject) => {
    const url = new URL(urlString);
    const req = https.request({ method: 'GET', hostname: url.hostname, path: url.pathname + url.search, headers }, (res) => {
      let chunks = '';
      res.on('data', d => chunks += d.toString());
      res.on('end', () => { try { resolve(JSON.parse(chunks || '{}')); } catch (e) { reject(e); } });
    });
    req.on('error', reject); req.end();
  });
}

// ─── HTTP rate-limit context ───────────────────────────────────────────────────
export function getHttpRateLimitContext(req, url, clientIp) {
  if (req.method !== 'GET') {
    if (url.pathname === '/api/signal-bundle') return { bucketId: `${clientIp}:signal-bundle-post`, limit: 20 };
    return { bucketId: `${clientIp}:default-http`, limit: undefined };
  }
  if (url.pathname.startsWith('/api/signal-bundle/')) return { bucketId: `${clientIp}:signal-bundle`, limit: 600 };
  // Liveness probes are cheap and every open tab polls them — never let them
  // consume the shared read budget or trip a cooldown that stalls real sync.
  if (url.pathname === '/api/health' || url.pathname === '/health') {
    return { bucketId: `${clientIp}:health`, limit: 600 };
  }
  // Feed warm-up reads. These fire in bursts on load and on every feed refresh,
  // so they get their own generous bucket rather than the default one.
  const isWarmupRead =
    url.pathname === '/api/communities' || url.pathname === '/api/posts' || url.pathname === '/api/polls' ||
    url.pathname === '/api/vote-tally' || url.pathname === '/api/comment-counts' ||
    url.pathname === '/api/trending-categories' ||
    url.pathname.startsWith('/api/post/') || url.pathname.startsWith('/api/poll/');
  return {
    bucketId: `${clientIp}:${isWarmupRead ? 'feed-read' : 'default-http'}`,
    limit: isWarmupRead ? 180 : undefined,
  };
}

// ─── Bot UA detection ─────────────────────────────────────────────────────────
const BOT_UA = /googlebot|bingbot|yandex|baiduspider|facebookexternalhit|twitterbot|linkedinbot|whatsapp|telegrambot|discordbot|slackbot|applebot|rogerbot|embedly|quora|pinterest|vkshare|w3c_validator/i;
export function isBot(req) { return BOT_UA.test(req.headers['user-agent'] || ''); }