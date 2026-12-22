// Limits on the push module: device caps, address confirmation, opt-out, client address.
import { describe, it, expect, beforeEach, afterAll, afterEach, vi } from 'vitest';
import { createRequire } from 'node:module';
import { fileURLToPath } from 'node:url';
import path from 'node:path';
import fs from 'node:fs';
import os from 'node:os';

// CommonJS modules inside a `type: module` package: load them through .cjs copies.
const require = createRequire(import.meta.url);
const dir = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..', 'relay-push');
const copies = ['push-notifications', 'email-notifications'].map((name) => {
  const copy = path.join(dir, `.limits-${name}.${process.pid}.cjs`);
  fs.copyFileSync(path.join(dir, `${name}.js`), copy);
  return copy;
});
const { attachPush, TokenStore, clientIp } = require(copies[0]);
const { attachEmailFallback, EmailStore } = require(copies[1]);

const tmp = fs.mkdtempSync(path.join(os.tmpdir(), 'push-limits-'));
let n = 0;
const tmpFile = () => path.join(tmp, `store-${n++}.json`);
afterAll(() => { copies.forEach(c => fs.rmSync(c, { force: true })); fs.rmSync(tmp, { recursive: true, force: true }); });
afterEach(() => vi.unstubAllGlobals());

describe('TokenStore', () => {
  it('keeps the ten most recent devices, one record per token, and a known platform', () => {
    const store = new TokenStore(tmpFile());
    for (let i = 0; i < 15; i++) store.register({ userId: 'u', deviceId: `d${i}`, token: `t${i}`, platform: 'x'.repeat(5000) });
    expect(store.tokensFor('u')).toHaveLength(10);
    expect(store.tokensFor('u')).toContain('t14');
    expect([...store.devices.values()].every(d => d.platform === 'android')).toBe(true);
    store.register({ userId: 'u', deviceId: 'again', token: 't14' });
    expect(store.tokensFor('u').filter(t => t === 't14')).toHaveLength(1);
    store.register({ userId: 'v', deviceId: 'd0', token: 'tv' });
    expect(store.tokensFor('v')).toEqual(['tv']);
    store.flush();
    expect(new TokenStore(store.filePath).tokensFor('v')).toEqual(['tv']);
  });

  it('writes a private file and tightens an existing one', () => {
    const file = tmpFile();
    fs.writeFileSync(file, '{}', { mode: 0o644 });
    new TokenStore(file);
    expect(fs.statSync(file).mode & 0o777).toBe(0o600);
  });
});

describe('push module', () => {
  it('uses X-Real-IP only from a proxy on this host', () => {
    const req = (remoteAddress) => ({ ip: remoteAddress, socket: { remoteAddress }, headers: { 'x-real-ip': '5.5.5.5' } });
    expect(clientIp(req('127.0.0.1'))).toBe('5.5.5.5');
    expect(clientIp(req('::ffff:127.0.0.1'))).toBe('5.5.5.5');
    expect(clientIp(req('8.8.8.8'))).toBe('8.8.8.8');
  });

  it('attaches without FCM or email configured', () => {
    const app = { post() {}, get() {} };
    expect(attachPush(app, { tokenStorePath: tmpFile(), serviceAccountPath: '/nonexistent.json', email: false }).email).toBeNull();
  });
});

describe('email fallback', () => {
  let routes; let mails; let email; let file;
  const call = (method, route, { body, query } = {}) => {
    const res = {
      statusCode: 200, payload: null,
      status(c) { this.statusCode = c; return this; }, type() { return this; },
      json(o) { this.payload = o; return this; }, send(t) { this.payload = t; return this; },
    };
    routes.get(`${method} ${route}`)({ body, query }, res);
    return res;
  };
  const register = (userId, address) => call('post', '/api/push/email/register', { body: { userId, email: address } });
  const tokenIn = (mail, action) => new RegExp(`/${action}\\?token=([0-9a-f]+)`).exec(mail.text)[1];
  const settle = () => new Promise(r => setTimeout(r, 5));

  beforeEach(() => {
    routes = new Map(); mails = []; file = tmpFile();
    vi.stubGlobal('fetch', vi.fn(async (_url, init) => { mails.push(JSON.parse(init.body)); return { ok: true }; }));
    const app = { post: (r, ...h) => routes.set(`post ${r}`, h.at(-1)), get: (r, ...h) => routes.set(`get ${r}`, h.at(-1)) };
    email = attachEmailFallback(app, {
      apiKey: 'k', relayUrl: 'https://relay.test', appUrl: 'https://app.test', storePath: file,
      authenticate: (req) => ({ ok: true, body: req.body }),
    });
  });

  it('mails nothing but a confirmation until the address owner confirms', async () => {
    expect(register('user-key', 'a@example.com').payload).toEqual({ ok: true, pending: true });
    await settle();
    expect(mails).toHaveLength(1);
    expect(await email.notifyChatMessage({ toUserId: 'user-key' })).toBe(false);

    const token = tokenIn(mails[0], 'confirm');
    call('get', '/api/push/email/confirm', { query: { token } }); // opening the link is not enough
    expect(await email.notifyChatMessage({ toUserId: 'user-key' })).toBe(false);
    expect(call('post', '/api/push/email/confirm', { query: { token } }).statusCode).toBe(200);
    expect(await email.notifyChatMessage({ toUserId: 'user-key' })).toBe(true);
    expect(JSON.stringify(mails)).not.toContain('user-key');
    expect(register('user-key', 'a@example.com').payload).toEqual({ ok: true, pending: false });
  });

  it('shares one budget between identities and spellings of the same mailbox', async () => {
    register('k1', 'victim@gmail.com'); register('k2', 'v.ictim+1@gmail.com'); register('k3', 'VICTIM@gmail.com');
    await settle();
    expect(mails).toHaveLength(1);
    for (const id of ['k1', 'k2', 'k3']) email.store.users.get(id).confirmed = true;
    const sent = [];
    for (const toUserId of ['k1', 'k2', 'k3']) sent.push(await email.notifyChatMessage({ toUserId }));
    expect(sent).toEqual([true, false, false]);
  });

  it('keeps the cooldown when an identity switches address and back', async () => {
    const store = email.store;
    const confirmed = (address) => { store.register('k', address); store.users.get('k').confirmed = true; };
    confirmed('a@example.com');
    expect(store.claimSendSlot('k', 60_000)).toBe(true);
    confirmed('b@example.com'); confirmed('a@example.com');
    expect(store.claimSendSlot('k', 60_000)).toBe(false);
  });

  it('unsubscribing by button or one-click POST stops all mail to the address for good', async () => {
    register('k1', 'a@example.com'); register('k2', 'a@example.com');
    await settle();
    const token = tokenIn(mails[0], 'unsubscribe');
    call('get', '/api/push/email/unsubscribe', { query: { token } });
    expect(email.store.users.size).toBe(2);
    expect(call('post', '/api/push/email/unsubscribe', { query: { token } }).statusCode).toBe(200);
    expect(email.store.users.size).toBe(0);
    expect(register('k3', 'a@example.com').statusCode).toBe(409);
    expect(new EmailStore(file).register('k4', 'a@example.com')).toBe('suppressed');
    expect(call('post', '/api/push/email/unsubscribe', { query: { token: 'nope' } }).statusCode).toBe(403);
  });
});
