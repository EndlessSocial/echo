/**
 * Drop-in FCM push for the Echo relay.
 *
 * The relay source (relay-server/relay-server-enhanced.js) is gitignored and
 * lives on the VPS, so this module is written to be copied there and wired in
 * with two lines — see docs/push-notifications.md.
 *
 *   const { attachPush } = require('./push-notifications');
 *   const push = attachPush(app, { tokenStorePath: './push-tokens.json' });
 *   // …wherever a chat frame is relayed:
 *   push.notifyChatMessage({ toUserId, fromUserId, senderName });
 *
 * Zero npm dependencies beyond @noble (already a relay dependency): the OAuth2
 * access token is minted by signing a JWT with node's built-in crypto.
 *
 * ── Authentication ────────────────────────────────────────────────────────
 * There is no session to trust here — Echo identities are keys, not
 * accounts, and the relay is explicitly untrusted. So registration is
 * self-authenticating: `userId` IS the x-only Schnorr public key, and the
 * client signs the (userId, deviceId, token, ts) tuple with the matching
 * private key. The relay verifies that signature against `userId` itself, so
 * nobody can bind their FCM token to someone else's identity (which would
 * leak who is messaging that user) or unregister someone else's device
 * (which would silence them). Timestamps must be fresh and each signature is
 * accepted once, so captured registrations cannot be replayed.
 *
 * Privacy note: message bodies are end-to-end encrypted and the relay cannot
 * read them, so the push carries only "who" and a generic body. The device
 * shows the real text once the app opens and decrypts locally.
 */

'use strict';

const crypto = require('crypto');
const fs     = require('fs');
const path   = require('path');

const { schnorr }             = require('@noble/curves/secp256k1.js');
const { sha256 }              = require('@noble/hashes/sha256');
const { bytesToHex, hexToBytes } = require('@noble/hashes/utils');

const { attachEmailFallback } = require('./email-notifications');

const FCM_SCOPE = 'https://www.googleapis.com/auth/firebase.messaging';
const TOKEN_URL = 'https://oauth2.googleapis.com/token';

/** How far a registration's timestamp may drift before it is rejected. */
const MAX_CLOCK_SKEW_MS = 5 * 60 * 1000;

const HEX64 = /^[0-9a-f]{64}$/;

const PLATFORMS = new Set(['android', 'ios', 'web']);
/** A person rarely has more devices than this; the least recently refreshed one makes room. */
const MAX_DEVICES_PER_USER = 10;
const MAX_DEVICES_TOTAL    = 50_000;
/** The app refreshes its registration regularly, so a record this old is a dead install. */
const DEVICE_TTL_MS = 90 * 24 * 60 * 60 * 1000;
const SAVE_DELAY_MS = 1000;
/** Pushes one recipient can receive per minute, and recipients being pushed to at once. */
const MAX_PUSHES_PER_MINUTE = 30;
const MAX_CONCURRENT_PUSHES = 50;
const MAX_SENDER_NAME_LEN   = 100;

/**
 * Client address for rate limiting. Behind a proxy on this host every socket is loopback, so
 * the X-Real-IP the proxy sets is used; from any other peer that header is just client input.
 */
function clientIp(req) {
  const peer = String(req.socket?.remoteAddress || '');
  if (peer === '::1' || /^(::ffff:)?127\./.test(peer)) {
    const real = req.headers?.['x-real-ip'];
    if (typeof real === 'string' && real.trim()) return real.trim();
  }
  return req.ip || peer || 'unknown';
}

function base64url(input) {
  return Buffer.from(input).toString('base64')
    .replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
}

/** Verify a Schnorr signature over sha256(data) — mirrors CryptoService.sign on the client. */
function verifyRawSchnorr(data, signatureHex, publicKeyHex) {
  try {
    const hash = bytesToHex(sha256(new TextEncoder().encode(data)));
    return schnorr.verify(hexToBytes(signatureHex), hexToBytes(hash), hexToBytes(publicKeyHex));
  } catch {
    return false;
  }
}

/** Remembers recently accepted signatures so a captured request cannot be replayed. */
class ReplayGuard {
  constructor(windowMs) {
    this.windowMs = windowMs;
    this.seen     = new Map(); // signature -> expiry
  }

  /** @returns {boolean} true if this signature is fresh (and records it) */
  accept(signature) {
    const now = Date.now();
    if (this.seen.size > 10_000) this.prune(now);
    if (this.seen.has(signature)) return false;
    this.seen.set(signature, now + this.windowMs * 2);
    return true;
  }

  prune(now) {
    for (const [sig, expiry] of this.seen) if (expiry <= now) this.seen.delete(sig);
  }
}

/** Coarse per-IP limiter — registration is rare, so the budget can be tight. */
class RateLimiter {
  constructor(max, windowMs) {
    this.max      = max;
    this.windowMs = windowMs;
    this.hits     = new Map(); // ip -> { count, resetAt }
  }

  allow(ip) {
    const now = Date.now();
    const rec = this.hits.get(ip);
    if (!rec || now >= rec.resetAt) {
      if (this.hits.size > 10_000) {
        for (const [key, value] of this.hits) if (now >= value.resetAt) this.hits.delete(key);
      }
      this.hits.set(ip, { count: 1, resetAt: now + this.windowMs });
      return true;
    }
    rec.count += 1;
    return rec.count <= this.max;
  }
}

/**
 * Persisted map: `${userId}:${deviceId}` -> { userId, token, platform, updatedAt }.
 * Keyed per identity so one user can neither take over nor squat another
 * user's deviceId.
 */
class TokenStore {
  constructor(filePath) {
    this.filePath = filePath;
    this.devices  = new Map();
    this.saveTimer = null;
    this.lastWriteAt = 0;
    this.load();
  }

  load() {
    // `mode` in flush() only applies to new files, so tighten one that already exists.
    try { fs.chmodSync(this.filePath, 0o600); } catch { /* no file yet */ }
    try {
      const raw = fs.readFileSync(this.filePath, 'utf8');
      const obj = JSON.parse(raw);
      for (const [key, rec] of Object.entries(obj)) {
        // Legacy files were keyed by bare deviceId.
        const prefix = `${rec && rec.userId}:`;
        this.devices.set(key.startsWith(prefix) ? key : prefix + key, rec);
      }
    } catch { /* first run — no file yet */ }
  }

  /** Writes at once, unless it just did: then the burst is coalesced into one later write. */
  save() {
    if (this.saveTimer) return;
    if (Date.now() - this.lastWriteAt >= SAVE_DELAY_MS) { this.flush(); return; }
    this.saveTimer = setTimeout(() => this.flush(), SAVE_DELAY_MS);
    this.saveTimer.unref?.();
  }

  flush() {
    clearTimeout(this.saveTimer);
    this.saveTimer = null;
    this.lastWriteAt = Date.now();
    try {
      fs.mkdirSync(path.dirname(this.filePath), { recursive: true });
      fs.writeFileSync(this.filePath, JSON.stringify(Object.fromEntries(this.devices)), { mode: 0o600 });
    } catch (err) {
      console.warn('[Push] Could not persist token store:', err.message);
    }
  }

  static key(userId, deviceId) { return `${userId}:${deviceId}`; }

  /** @returns {boolean} false when the store is full */
  register({ deviceId, userId, token, platform }) {
    const key  = TokenStore.key(userId, deviceId);
    const mine = [];
    for (const [k, rec] of this.devices) {
      if (rec.userId !== userId || k === key) continue;
      // One token is one install: a new deviceId for it replaces the old record.
      if (rec.token === token) this.devices.delete(k); else mine.push([k, rec.updatedAt || 0]);
    }
    mine.sort((a, b) => a[1] - b[1]);
    while (mine.length >= MAX_DEVICES_PER_USER) this.devices.delete(mine.shift()[0]);

    if (!this.devices.has(key) && this.devices.size >= MAX_DEVICES_TOTAL) {
      this.pruneExpired();
      if (this.devices.size >= MAX_DEVICES_TOTAL) return false;
    }
    this.devices.set(key, {
      userId, token, platform: PLATFORMS.has(platform) ? platform : 'android', updatedAt: Date.now(),
    });
    this.save();
    return true;
  }

  pruneExpired(now = Date.now()) {
    for (const [key, rec] of this.devices) {
      if (now - (rec.updatedAt || 0) > DEVICE_TTL_MS) this.devices.delete(key);
    }
  }

  /** Only the identity that registered a device may remove it. */
  unregister(deviceId, userId) {
    const key = TokenStore.key(userId, deviceId);
    if (!this.devices.has(key)) return false;
    this.devices.delete(key);
    this.flush(); // an opt-out must not be lost to a crash
    return true;
  }

  /** Drop a token FCM told us is dead. */
  removeToken(token) {
    let changed = false;
    for (const [key, rec] of this.devices) {
      if (rec.token === token) { this.devices.delete(key); changed = true; }
    }
    if (changed) this.save();
  }

  tokensFor(userId) {
    const out = new Set();
    for (const rec of this.devices.values()) if (rec.userId === userId) out.add(rec.token);
    return [...out].slice(0, MAX_DEVICES_PER_USER);
  }
}

class FcmSender {
  /** @param {object} serviceAccount parsed service-account JSON */
  constructor(serviceAccount) {
    this.sa          = serviceAccount;
    this.accessToken = '';
    this.expiresAt   = 0;
  }

  async getAccessToken() {
    if (this.accessToken && Date.now() < this.expiresAt - 60_000) return this.accessToken;

    const now    = Math.floor(Date.now() / 1000);
    const header = base64url(JSON.stringify({ alg: 'RS256', typ: 'JWT' }));
    const claims = base64url(JSON.stringify({
      iss:   this.sa.client_email,
      scope: FCM_SCOPE,
      aud:   TOKEN_URL,
      iat:   now,
      exp:   now + 3600,
    }));
    const signer = crypto.createSign('RSA-SHA256');
    signer.update(`${header}.${claims}`);
    const signature = signer.sign(this.sa.private_key).toString('base64')
      .replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
    const assertion = `${header}.${claims}.${signature}`;

    const res = await fetch(TOKEN_URL, {
      method:  'POST',
      headers: { 'Content-Type': 'application/x-www-form-urlencoded' },
      body:    new URLSearchParams({
        grant_type: 'urn:ietf:params:oauth:grant-type:jwt-bearer',
        assertion,
      }),
    });
    if (!res.ok) throw new Error(`FCM token exchange failed: ${res.status} ${await res.text()}`);

    const json      = await res.json();
    this.accessToken = json.access_token;
    this.expiresAt   = Date.now() + (json.expires_in || 3600) * 1000;
    return this.accessToken;
  }

  /** @returns {Promise<'ok'|'stale'|'error'>} */
  async send(token, { title, body, data }) {
    const accessToken = await this.getAccessToken();
    const res = await fetch(
      `https://fcm.googleapis.com/v1/projects/${this.sa.project_id}/messages:send`,
      {
        method:  'POST',
        headers: {
          Authorization:  `Bearer ${accessToken}`,
          'Content-Type': 'application/json',
        },
        body: JSON.stringify({
          message: {
            token,
            notification: { title, body },
            data,
            android: {
              priority: 'HIGH',
              notification: { channel_id: 'interpoll-chat', tag: data.fromUserId },
            },
          },
        }),
      },
    );
    if (res.ok) return 'ok';
    // 404 UNREGISTERED / 403 on the token means it is dead.
    if (res.status === 404 || res.status === 403) return 'stale';
    const detail = await res.text();
    // A 400 that names the token means it never was, or no longer is, a valid one.
    if (res.status === 400 && /UNREGISTERED|"field":\s*"message\.token"|not a valid FCM registration token/.test(detail)) return 'stale';
    console.warn('[Push] FCM send failed:', res.status, detail.slice(0, 500));
    return 'error';
  }
}

/** Canonical strings the client signs. Keep in sync with src/native/pushNotifications.ts. */
function registerMessage({ userId, deviceId, token, ts }) {
  return `interpoll-push-register-1:${userId}:${deviceId}:${token}:${ts}`;
}
function unregisterMessage({ userId, deviceId, ts }) {
  return `interpoll-push-unregister-1:${userId}:${deviceId}:${ts}`;
}

/**
 * @param {import('express').Express} app
 * @param {{
 *   serviceAccountPath?: string, tokenStorePath?: string,
 *   isUserOnline?: (userId: string) => boolean,
 *   email?: object | false,
 * }} opts
 */
function attachPush(app, opts = {}) {
  const serviceAccountPath = opts.serviceAccountPath
    || process.env.FCM_SERVICE_ACCOUNT
    || './fcm-service-account.json';
  const tokenStorePath = opts.tokenStorePath
    || process.env.PUSH_TOKEN_STORE
    || './push-tokens.json';

  const store   = new TokenStore(tokenStorePath);
  const replay  = new ReplayGuard(MAX_CLOCK_SKEW_MS);
  const limiter = new RateLimiter(20, 60_000);
  const pushBudget = new RateLimiter(MAX_PUSHES_PER_MINUTE, 60_000);
  let activePushes = 0;

  // Debounced writes must still reach the disk when the relay stops.
  process.once('exit', () => { if (store.saveTimer) store.flush(); });

  let sender = null;
  try {
    const sa = JSON.parse(fs.readFileSync(serviceAccountPath, 'utf8'));
    sender = new FcmSender(sa);
    console.log(`[Push] FCM enabled for project ${sa.project_id}`);
  } catch {
    console.log('[Push] No FCM service account — registration works, sending is disabled');
  }

  /**
   * Shared validation for both endpoints: shape, freshness, signature, replay.
   * @returns {{ ok: true, body: object } | { ok: false, status: number, error: string }}
   */
  function authenticate(req, buildMessage, extraFields) {
    const body = req.body || {};
    const { userId, deviceId, ts, sig } = body;

    if (typeof userId !== 'string' || !HEX64.test(userId)) {
      return { ok: false, status: 400, error: 'userId must be a 64-char hex public key' };
    }
    if (typeof deviceId !== 'string' || !deviceId || deviceId.length > 128) {
      return { ok: false, status: 400, error: 'deviceId is required' };
    }
    if (typeof sig !== 'string' || !/^[0-9a-f]{128}$/.test(sig)) {
      return { ok: false, status: 400, error: 'sig must be a 128-char hex Schnorr signature' };
    }
    if (typeof ts !== 'number' || !Number.isFinite(ts)) {
      return { ok: false, status: 400, error: 'ts is required' };
    }
    for (const [field, maxLen] of Object.entries(extraFields || {})) {
      const value = body[field];
      if (typeof value !== 'string' || !value || value.length > maxLen) {
        return { ok: false, status: 400, error: `${field} is required` };
      }
    }
    if (Math.abs(Date.now() - ts) > MAX_CLOCK_SKEW_MS) {
      return { ok: false, status: 401, error: 'stale request' };
    }

    // The identity IS the public key, so this both authenticates the caller and
    // proves they own the userId they are claiming.
    if (!verifyRawSchnorr(buildMessage(body), sig, userId)) {
      return { ok: false, status: 403, error: 'invalid signature' };
    }
    if (!replay.accept(sig)) {
      return { ok: false, status: 409, error: 'replayed request' };
    }
    return { ok: true, body };
  }

  function guard(req, res) {
    if (!limiter.allow(clientIp(req))) {
      res.status(429).json({ error: 'too many registrations' });
      return false;
    }
    return true;
  }

  app.post('/api/push/register', express_json(), (req, res) => {
    if (!guard(req, res)) return;

    const auth = authenticate(req, registerMessage, { token: 4096 });
    if (!auth.ok) return res.status(auth.status).json({ error: auth.error });

    const { userId, token, deviceId, platform } = auth.body;
    if (!store.register({ userId, token, deviceId, platform })) {
      return res.status(503).json({ error: 'registration is full, try again later' });
    }
    res.json({ ok: true });
  });

  app.post('/api/push/unregister', express_json(), (req, res) => {
    if (!guard(req, res)) return;

    const auth = authenticate(req, unregisterMessage, {});
    if (!auth.ok) return res.status(auth.status).json({ error: auth.error });

    const { userId, deviceId } = auth.body;
    // Succeeds silently for an unknown device — the caller has already proved
    // who they are, and there is nothing to leak either way.
    store.unregister(deviceId, userId);
    res.json({ ok: true });
  });

  // Email fallback for the reach FCM does not have: the web build, a device
  // that never registered, or a token FCM has since dropped. Silently absent
  // unless RESEND_API_KEY is set. Pass `email: false` to opt out entirely.
  let email = null;
  if (opts.email !== false) {
    try {
      email = attachEmailFallback(app, {
        ...(opts.email || {}),
        json: express_json,
        guard,
        authenticate,
      });
    } catch (err) {
      console.warn('[Email] Fallback not attached:', err.message);
    }
  }

  /**
   * Fire a push for one incoming chat message.
   * Call this from the relay's chat-forwarding path. Pass `force: true` to
   * push even when the recipient has a live socket (useful while testing).
   */
  async function notifyChatMessage({ toUserId, fromUserId, senderName, force = false }) {
    if (!toUserId || !fromUserId) return;
    if (!force && typeof opts.isUserOnline === 'function' && opts.isUserOnline(toUserId)) return;

    const tokens = sender ? store.tokensFor(toUserId) : [];
    if (!tokens.length) {
      // Nothing to push to — this is exactly what the email fallback is for.
      if (email) await email.notifyChatMessage({ toUserId });
      return;
    }

    // Notifications for one conversation replace each other on the device, so skipping some of a
    // burst loses nothing the user would have seen.
    if (activePushes >= MAX_CONCURRENT_PUSHES || !pushBudget.allow(toUserId)) return;

    const name = String(senderName || '').slice(0, MAX_SENDER_NAME_LEN);
    const payload = {
      title: name || 'New message',
      body:  'Sent you a message',
      data:  {
        fromUserId,
        senderName: name,
        path: `/chat/${encodeURIComponent(fromUserId)}`,
      },
    };

    let delivered = false;
    activePushes += 1;
    try {
      for (const token of tokens) {
        try {
          const result = await sender.send(token, payload);
          if (result === 'ok') delivered = true;
          if (result === 'stale') store.removeToken(token);
        } catch (err) {
          console.warn('[Push] send error:', err.message);
        }
      }
    } finally {
      activePushes -= 1;
    }

    // Every token was dead or errored, so the user was not actually reached.
    if (!delivered && email) await email.notifyChatMessage({ toUserId });
  }

  return { notifyChatMessage, store, email };
}

/**
 * Local JSON body parser so this module works whether or not the host relay
 * already applied `express.json()` globally.
 */
function express_json() {
  return function parseJson(req, res, next) {
    if (req.body !== undefined) return next();
    let raw = '';
    let tooBig = false;
    req.on('data', (chunk) => {
      raw += chunk;
      if (raw.length > 64 * 1024) { tooBig = true; req.destroy(); }
    });
    req.on('end', () => {
      if (tooBig) return;
      try { req.body = raw ? JSON.parse(raw) : {}; } catch { req.body = {}; }
      next();
    });
  };
}

module.exports = {
  attachPush, TokenStore, FcmSender, clientIp,
  registerMessage, unregisterMessage, verifyRawSchnorr,
};
