/**
 * Resend email fallback for the Echo relay.
 *
 * Companion to `push-notifications.js`. FCM stays the primary channel; this
 * covers the cases FCM cannot: the web build (no native push), a device that
 * never registered a token, or a token FCM has dropped. `attachPush` wires
 * this in automatically when RESEND_API_KEY is set — see docs/push-notifications.md.
 *
 * ── Authentication ────────────────────────────────────────────────────────
 * Identical to the FCM registration path: `userId` IS the x-only Schnorr
 * public key and the client signs (userId, email, ts) with the matching
 * private key, so nobody can bind an address to an identity they do not own,
 * or unbind someone else's.
 *
 * ── Privacy ───────────────────────────────────────────────────────────────
 * This is the one place the relay learns something durable and real-world
 * about an identity. Two consequences worth stating plainly:
 *
 *   • The address sits in a plaintext JSON file keyed by public key, so a
 *     relay operator (or anyone who takes the box) can deanonymise every
 *     user who opted in. Registration is therefore strictly opt-in and the
 *     client never enrols an address on its own.
 *   • The mail itself leaks metadata to the mail provider and to the
 *     recipient's inbox: that a message arrived, and roughly when. It never
 *     carries the message text — chat is end-to-end encrypted and the relay
 *     cannot read it — nor the sender's display name, which would leak the
 *     social graph to Resend. The mail says only "you have a new message".
 *
 * An address is used only after its owner confirms it through a link mailed to
 * it. Cooldowns and daily caps are kept per address, not per identity, so many
 * identities naming one address share a single budget. Every mail carries an
 * unsubscribe link holding a random id (never the identity key); using it
 * unbinds the address everywhere and stops all further mail to it.
 */

'use strict';

const crypto = require('crypto');
const fs     = require('fs');
const path   = require('path');

const RESEND_ENDPOINT = 'https://api.resend.com/emails';

/** Don't mail the same person more than once per window, however many messages arrive. */
const DEFAULT_COOLDOWN_MS = 15 * 60 * 1000;

/** Deliberately permissive — we are not the authority on what a valid address looks like. */
const EMAIL_RE = /^[^\s@]+@[^\s@]+\.[^\s@]+$/;
const MAX_EMAIL_LEN = 254;

/** Hard ceilings per address, whatever the identities bound to it do. */
const DAY_MS = 24 * 60 * 60 * 1000;
const MAX_MAILS_PER_DAY         = 20;
const MAX_CONFIRM_MAILS_PER_DAY = 3;
const MAX_CONFIRM_MAILS_PER_HOUR_TOTAL = 100;
const MAX_USERS_PER_ADDRESS     = 5;
const MAX_USERS_TOTAL           = 50_000;
/** An unconfirmed address is forgotten after this long. */
const CONFIRM_TTL_MS = DAY_MS;

const ID_RE = /^[0-9a-f]{32}$/;
const newId = () => crypto.randomBytes(16).toString('hex');

/** Budget and opt-out key: spellings that reach the same mailbox count as one address. */
function normalise(email) {
  const clean = email.trim().toLowerCase();
  const at = clean.lastIndexOf('@');
  let local = clean.slice(0, at).replace(/\+.*$/, '');
  const domain = clean.slice(at + 1);
  if (domain === 'gmail.com' || domain === 'googlemail.com') local = local.replace(/\./g, '');
  return `${local}@${domain}`;
}

/**
 * Persisted store.
 *   users:     userId  -> { email, confirmed, confirmId, updatedAt }
 *   addresses: address -> { unsubscribeId, lastSentAt, sent: [ts], confirms: [ts], suppressed }
 */
class EmailStore {
  constructor(filePath) {
    this.filePath  = filePath;
    this.users     = new Map();
    this.addresses = new Map();
    this.load();
  }

  load() {
    // `mode` in save() only applies to new files, so tighten one that already exists.
    try { fs.chmodSync(this.filePath, 0o600); } catch { /* no file yet */ }
    try {
      const obj = JSON.parse(fs.readFileSync(this.filePath, 'utf8'));
      for (const [userId, rec] of Object.entries(obj.users || {})) this.users.set(userId, rec);
      for (const [address, rec] of Object.entries(obj.addresses || {})) this.addresses.set(address, rec);
    } catch { /* first run — no file yet */ }
  }

  save() {
    try {
      fs.mkdirSync(path.dirname(this.filePath), { recursive: true });
      fs.writeFileSync(
        this.filePath,
        JSON.stringify({ users: Object.fromEntries(this.users), addresses: Object.fromEntries(this.addresses) }, null, 2),
        { mode: 0o600 },
      );
    } catch (err) {
      console.warn('[Email] Could not persist address store:', err.message);
    }
  }

  /** Forget unconfirmed bindings past their time and addresses nobody uses any more. */
  prune(now = Date.now()) {
    const used = new Set();
    for (const [userId, rec] of this.users) {
      if (!rec.confirmed && now - (rec.updatedAt || 0) > CONFIRM_TTL_MS) this.users.delete(userId);
      else used.add(normalise(rec.email));
    }
    for (const [address, rec] of this.addresses) {
      const last = Math.max(rec.lastSentAt || 0, ...(rec.sent || []), ...(rec.confirms || []));
      if (!used.has(address) && !rec.suppressed && now - last > DAY_MS) this.addresses.delete(address);
    }
  }

  address(email) {
    const key = normalise(email);
    let rec = this.addresses.get(key);
    if (!rec) {
      rec = { unsubscribeId: newId(), lastSentAt: 0, sent: [], confirms: [], suppressed: false };
      this.addresses.set(key, rec);
    }
    return rec;
  }

  /**
   * Bind an address to an identity, pending confirmation.
   * @returns {'confirmed'|'pending'|'suppressed'|'full'}
   */
  register(userId, email, now = Date.now()) {
    this.prune(now);
    const key  = normalise(email);
    const prev = this.users.get(userId);
    if (this.addresses.get(key)?.suppressed) return 'suppressed';
    if (prev && normalise(prev.email) === key) return prev.confirmed ? 'confirmed' : 'pending';
    if (!prev && this.users.size >= MAX_USERS_TOTAL) return 'full';

    const sharing = [...this.users].filter(([id, rec]) => id !== userId && normalise(rec.email) === key);
    if (sharing.length >= MAX_USERS_PER_ADDRESS) {
      const oldest = sharing.filter(([, rec]) => !rec.confirmed).sort((x, y) => x[1].updatedAt - y[1].updatedAt)[0];
      if (!oldest) return 'full';
      this.users.delete(oldest[0]);
    }
    this.address(email);
    this.users.set(userId, { email: email.trim(), confirmed: false, confirmId: newId(), updatedAt: now });
    this.save();
    return 'pending';
  }

  unregister(userId) {
    if (!this.users.delete(userId)) return false;
    this.save();
    return true;
  }

  /** The confirmed address for an identity, or ''. */
  emailFor(userId) {
    const rec = this.users.get(userId);
    return rec && rec.confirmed === true ? rec.email : '';
  }

  findConfirm(confirmId, now = Date.now()) {
    if (typeof confirmId !== 'string' || !ID_RE.test(confirmId)) return '';
    for (const [userId, rec] of this.users) {
      if (rec.confirmId === confirmId && now - (rec.updatedAt || 0) <= CONFIRM_TTL_MS) return userId;
    }
    return '';
  }

  /** @returns {boolean} true if the id matched a pending binding, which is now active */
  confirm(confirmId, now = Date.now()) {
    const rec = this.users.get(this.findConfirm(confirmId, now));
    if (!rec) return false;
    rec.confirmed = true;
    delete rec.confirmId;
    this.save();
    return true;
  }

  /** @returns {string} the confirm id to mail now, or '' when the address has had enough of them */
  claimConfirmSlot(userId, cooldownMs, now = Date.now()) {
    const rec = this.users.get(userId);
    if (!rec || rec.confirmed || !rec.confirmId) return '';
    const addr   = this.address(rec.email);
    const recent = (addr.confirms || []).filter((t) => now - t < DAY_MS);
    if (addr.suppressed || recent.length >= MAX_CONFIRM_MAILS_PER_DAY) return '';
    if (recent.length && now - recent[recent.length - 1] < cooldownMs) return '';
    addr.confirms = [...recent, now];
    this.save();
    return rec.confirmId;
  }

  /** @returns {boolean} true if a mail may go out now (and records the send). */
  claimSendSlot(userId, cooldownMs, now = Date.now()) {
    const email = this.emailFor(userId);
    if (!email) return false;
    const addr   = this.address(email);
    const recent = (addr.sent || []).filter((t) => now - t < DAY_MS);
    if (addr.suppressed || recent.length >= MAX_MAILS_PER_DAY) return false;
    if (addr.lastSentAt && now - addr.lastSentAt < cooldownMs) return false;
    addr.lastSentAt = now;
    addr.sent = [...recent, now];
    this.save();
    return true;
  }

  unsubscribeId(email) { return this.address(email).unsubscribeId; }

  findUnsubscribe(id) {
    if (typeof id !== 'string' || !ID_RE.test(id)) return '';
    for (const [address, rec] of this.addresses) if (rec.unsubscribeId === id) return address;
    return '';
  }

  /** Unbind an address from every identity and never mail it again. */
  suppress(email) {
    const key = normalise(email);
    this.address(key).suppressed = true;
    for (const [userId, rec] of this.users) if (normalise(rec.email) === key) this.users.delete(userId);
    this.save();
  }
}

class ResendSender {
  constructor({ apiKey, from }) {
    this.apiKey = apiKey;
    this.from   = from;
  }

  /** @returns {Promise<'ok'|'stale'|'error'>} */
  async send({ to, subject, text, html, headers }) {
    let res;
    try {
      res = await fetch(RESEND_ENDPOINT, {
        method:  'POST',
        headers: {
          Authorization:  `Bearer ${this.apiKey}`,
          'Content-Type': 'application/json',
        },
        body: JSON.stringify({ from: this.from, to: [to], subject, text, html, headers }),
      });
    } catch (err) {
      console.warn('[Email] Resend request failed:', err.message);
      return 'error';
    }
    if (res.ok) return 'ok';
    // 422 is Resend's "this address is not deliverable / is suppressed".
    if (res.status === 422) return 'stale';
    console.warn('[Email] Resend send failed:', res.status, await res.text().catch(() => ''));
    return 'error';
  }
}

/** Canonical strings the client signs. Keep in sync with src/native/emailNotifications.ts. */
function emailRegisterMessage({ userId, email, ts }) {
  return `interpoll-email-register-1:${userId}:${email}:${ts}`;
}
function emailUnregisterMessage({ userId, ts }) {
  return `interpoll-email-unregister-1:${userId}:${ts}`;
}

function escapeHtml(value) {
  return String(value).replace(/[&<>"']/g, (ch) => (
    { '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[ch]
  ));
}

function buildMail({ appUrl, unsubscribeUrl }) {
  const open = `${appUrl.replace(/\/+$/, '')}/chat`;
  const text = [
    'You have a new message waiting on Echo.',
    '',
    `Open it: ${open}`,
    '',
    'The message itself is end-to-end encrypted — it can only be read in the app,',
    'and this relay never sees its contents or who sent it.',
    '',
    `Stop these emails: ${unsubscribeUrl}`,
  ].join('\n');

  const html = [
    '<div style="font-family:system-ui,sans-serif;font-size:15px;line-height:1.6;color:#111">',
    '<p>You have a new message waiting on Echo.</p>',
    `<p><a href="${escapeHtml(open)}" style="display:inline-block;padding:10px 18px;`,
    'background:#4f46e5;color:#fff;border-radius:6px;text-decoration:none">Open Echo</a></p>',
    '<p style="color:#555;font-size:13px">The message itself is end-to-end encrypted — it can ',
    'only be read in the app, and this relay never sees its contents or who sent it.</p>',
    `<p style="color:#888;font-size:12px"><a href="${escapeHtml(unsubscribeUrl)}">`,
    'Stop these emails</a></p>',
    '</div>',
  ].join('');

  return { text, html };
}

function buildConfirmMail({ confirmUrl, unsubscribeUrl }) {
  const text = [
    'Someone asked to receive Echo message notifications at this address.',
    '',
    `If that was you, confirm it here (valid for 24 hours): ${confirmUrl}`,
    '',
    'If not, ignore this mail and nothing more will be sent.',
    `Never mail this address again: ${unsubscribeUrl}`,
  ].join('\n');

  const html = [
    '<div style="font-family:system-ui,sans-serif;font-size:15px;line-height:1.6;color:#111">',
    '<p>Someone asked to receive Echo message notifications at this address.</p>',
    `<p><a href="${escapeHtml(confirmUrl)}" style="display:inline-block;padding:10px 18px;`,
    'background:#4f46e5;color:#fff;border-radius:6px;text-decoration:none">Confirm this address</a></p>',
    '<p style="color:#555;font-size:13px">The link is valid for 24 hours. If this was not you, ',
    'ignore this mail and nothing more will be sent.</p>',
    `<p style="color:#888;font-size:12px"><a href="${escapeHtml(unsubscribeUrl)}">`,
    'Never mail this address again</a></p>',
    '</div>',
  ].join('');

  return { text, html };
}

/** One-button page. Link scanners open links but do not press buttons, so only POST acts. */
function buttonPage(question, label) {
  return '<!doctype html><meta charset="utf-8"><meta name="viewport" content="width=device-width">'
    + `<title>Echo</title><p>${escapeHtml(question)}</p>`
    + `<form method="post"><button type="submit">${escapeHtml(label)}</button></form>`;
}

/**
 * Build the email fallback. Returns `null` when unconfigured, so callers can
 * treat "no Resend key" as simply "no fallback" rather than a failure.
 *
 * @param {import('express').Express} app
 * @param {{
 *   apiKey?: string, from?: string, appUrl?: string, storePath?: string,
 *   cooldownMs?: number, json?: () => Function, guard?: (req, res) => boolean,
 *   authenticate?: (req, buildMessage, extraFields) => object,
 * }} opts
 */
function attachEmailFallback(app, opts = {}) {
  const apiKey = opts.apiKey || process.env.RESEND_API_KEY || '';
  if (!apiKey) {
    console.log('[Email] No RESEND_API_KEY — email fallback disabled');
    return null;
  }

  const from   = opts.from   || process.env.RESEND_FROM   || 'Echo <notifications@endless.sbs>';
  const appUrl = opts.appUrl || process.env.APP_PUBLIC_URL || process.env.FRONTEND_ORIGIN
    || 'https://endless.social';
  // The open-the-app link points at the frontend; the unsubscribe link has to
  // point at this relay, which is a different origin in every real deployment.
  const relayUrl = opts.relayUrl || process.env.SERVER_ORIGIN || appUrl;
  const storePath = opts.storePath || process.env.EMAIL_STORE || './push-emails.json';
  const cooldownMs = Number(opts.cooldownMs || process.env.EMAIL_COOLDOWN_MS || DEFAULT_COOLDOWN_MS);

  const store  = new EmailStore(storePath);
  const sender = new ResendSender({ apiKey, from });
  const json   = opts.json || (() => (req, _res, next) => next());
  const guard  = opts.guard || (() => true);
  const authenticate = opts.authenticate;

  if (typeof authenticate !== 'function') {
    throw new Error('attachEmailFallback requires the relay authenticate() helper');
  }

  console.log(`[Email] Resend fallback enabled, from ${from}`);

  app.post('/api/push/email/register', json(), (req, res) => {
    if (!guard(req, res)) return;

    const auth = authenticate(req, emailRegisterMessage, { email: MAX_EMAIL_LEN });
    if (!auth.ok) return res.status(auth.status).json({ error: auth.error });

    const email = String(auth.body.email).trim();
    if (!EMAIL_RE.test(email)) {
      return res.status(400).json({ error: 'email is not a valid address' });
    }
    const { userId } = auth.body;
    const state = store.register(userId, email);
    if (state === 'suppressed') return res.status(409).json({ error: 'this address has opted out of Echo mail' });
    if (state === 'full')       return res.status(409).json({ error: 'this address cannot be added right now' });
    if (state === 'pending')    void sendConfirmation(userId, email);
    res.json({ ok: true, pending: state === 'pending' });
  });

  app.post('/api/push/email/unregister', json(), (req, res) => {
    if (!guard(req, res)) return;

    const auth = authenticate(req, emailUnregisterMessage, {});
    if (!auth.ok) return res.status(auth.status).json({ error: auth.error });

    // Silent success for an unknown user — the caller already proved who they
    // are, and there is nothing to leak either way.
    store.unregister(auth.body.userId);
    res.json({ ok: true });
  });

  const link = (action, token) =>
    `${relayUrl.replace(/\/+$/, '')}/api/push/email/${action}?token=${encodeURIComponent(token)}`;

  let confirmHour = { startedAt: 0, count: 0 };
  async function sendConfirmation(userId, email) {
    const now = Date.now();
    if (now - confirmHour.startedAt >= 60 * 60 * 1000) confirmHour = { startedAt: now, count: 0 };
    if (confirmHour.count >= MAX_CONFIRM_MAILS_PER_HOUR_TOTAL) return;
    const confirmId = store.claimConfirmSlot(userId, cooldownMs);
    if (!confirmId) return;
    confirmHour.count += 1;
    const mail = buildConfirmMail({
      confirmUrl:     link('confirm', confirmId),
      unsubscribeUrl: link('unsubscribe', store.unsubscribeId(email)),
    });
    await sender.send({ to: email, subject: 'Confirm your address for Echo notifications', ...mail });
  }

  // The ids in these links are the authority: the person reading the mail may not be an Echo
  // user at all, so no identity key is needed.
  const tokenOf = (req) => (req.query && req.query.token) || '';

  app.get('/api/push/email/confirm', (req, res) => {
    if (!store.findConfirm(tokenOf(req))) return res.status(403).type('text/plain').send('This link is not valid any more.');
    res.type('text/html').send(buttonPage('Receive Echo message notifications at this address?', 'Confirm'));
  });
  app.post('/api/push/email/confirm', (req, res) => {
    if (!store.confirm(tokenOf(req))) return res.status(403).type('text/plain').send('This link is not valid any more.');
    res.type('text/plain').send('Done — this address will receive Echo notifications.');
  });

  app.get('/api/push/email/unsubscribe', (req, res) => {
    if (!store.findUnsubscribe(tokenOf(req))) return res.status(403).type('text/plain').send('Invalid unsubscribe link.');
    res.type('text/html').send(buttonPage('Stop all Echo mail to this address?', 'Unsubscribe'));
  });
  // Also the target of the mail client's own one-click unsubscribe button (RFC 8058).
  app.post('/api/push/email/unsubscribe', (req, res) => {
    const address = store.findUnsubscribe(tokenOf(req));
    if (!address) return res.status(403).type('text/plain').send('Invalid unsubscribe link.');
    store.suppress(address);
    res.type('text/plain').send('Done — this address will no longer receive Echo emails.');
  });

  /**
   * Mail one recipient about an incoming chat message.
   * @returns {Promise<boolean>} whether a mail actually went out.
   */
  async function notifyChatMessage({ toUserId }) {
    const to = store.emailFor(toUserId);
    if (!to) return false;
    // Claimed before sending so two concurrent messages cannot both slip through.
    if (!store.claimSendSlot(toUserId, cooldownMs)) return false;

    const unsubscribeUrl = link('unsubscribe', store.unsubscribeId(to));
    const { text, html } = buildMail({ appUrl, unsubscribeUrl });

    const result = await sender.send({
      to,
      subject: 'You have a new message on Echo',
      text,
      html,
      headers: {
        'List-Unsubscribe': `<${unsubscribeUrl}>`,
        'List-Unsubscribe-Post': 'List-Unsubscribe=One-Click',
      },
    });
    if (result === 'stale') store.unregister(toUserId);
    return result === 'ok';
  }

  return { notifyChatMessage, store };
}

module.exports = {
  attachEmailFallback, EmailStore, ResendSender,
  emailRegisterMessage, emailUnregisterMessage,
};
