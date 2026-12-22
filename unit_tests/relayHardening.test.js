// Relay-side limits and validation: WS registration, message cache, sessions, signed HTTP requests.
import { describe, it, expect, vi, beforeEach, afterAll } from 'vitest';
import { EventEmitter } from 'node:events';
import crypto from 'node:crypto';

const { shared, dbState } = vi.hoisted(() => ({ shared: {}, dbState: { execute: null } }));

vi.mock('../relay-server/config.js', async () => {
  const { EventEmitter: Emitter } = await import('node:events');
  const { RateLimiter } = await import('../rate-limiter.js');
  const { BotDetector } = await import('../bot-detector.js');
  const { validateWsMessage } = await import('../ws-validators.js');
  const { sanitizeId, sanitizeLogString, sanitizeString } = await import('../gun-relay/security-utils.js');
  const { ErrorCodes, makeError } = await import('../shared-validation/errors.js');
  const wss = new Emitter();
  wss.clients = new Set();
  Object.assign(shared, {
    wss, clients: new Map(), rooms: new Map(), activeChatSessions: new Map(), sessions: new Map(),
    rateLimiter: new RateLimiter({ wsLimit: 40 }), botDetector: new BotDetector(),
  });
  return {
    ...shared,
    // No files: the relay's own data directory stays untouched.
    fs: { existsSync: () => false, mkdirSync() {}, writeFileSync() {}, renameSync() {}, copyFileSync() {}, appendFileSync() {} },
    crypto: (await import('node:crypto')).default,
    JWT_SECRET: 'test-secret', OAUTH_STATE_COOKIE: 'state', PORT: 0, TRUST_ISSUER_DOMAINS: new Set(),
    VOTE_RESERVATION_SECRET: 'x', PENDING_VOTE_TTL_MS: 1, MAX_PENDING_VOTE_RESERVATIONS: 1,
    spamScorer: { score: () => ({}), shouldFlag: () => false },
    powChallenge: { requiresPow: () => false, createChallenge: () => ({}) },
    replayProtector: { check: () => ({ fresh: true }) },
    ALLOWED_BROADCAST_TYPES: new Set(), POW_EXEMPT: new Set(['register', 'join-room', 'ping']),
    verifyContentHash: () => true, verifySignature: () => true, verifyHashcashPoW: () => true,
    validateWsMessage, sanitizeId, sanitizeLogString, sanitizeString, ErrorCodes, makeError,
  };
});
vi.mock('../relay-server/db.js', () => ({
  get db() { return dbState.execute ? { execute: dbState.execute } : null; },
  queryMySQL: vi.fn(async () => []),
}));
vi.mock('../relay-server/search.js', () => ({ indexContent: vi.fn(), writeCategrisationResult: vi.fn() }));
vi.mock('../relay-server/auto-categorise.js', () => ({ queueForCategorisation: vi.fn(), markAlreadyCategorised: vi.fn() }));

const { pingTimer } = await import('../relay-server/websocket.js');
const { cacheMessage, liveCachedMessages, purgeCachedContent, messageCache } = await import('../relay-server/persistence.js');
const { createJWT, verifyJWT, getSecureSession } = await import('../relay-server/auth.js');
const { claimSignedRequest } = await import('../relay-server/request-auth.js');

afterAll(() => { clearInterval(pingTimer); shared.rateLimiter.destroy(); shared.botDetector.destroy(); });

function connect(ip = '10.0.0.1') {
  const ws = new EventEmitter();
  ws.readyState = 1;
  ws.sent = [];
  ws.send = (m) => ws.sent.push(JSON.parse(m));
  ws.close = () => { ws.readyState = 3; ws.emit('close'); };
  shared.wss.emit('connection', ws, { headers: { 'x-real-ip': ip }, socket: {} });
  ws.say = async (msg) => { ws.emit('message', JSON.stringify(msg)); await new Promise(r => setTimeout(r, 2)); };
  ws.of = (type) => ws.sent.filter(m => m.type === type);
  return ws;
}

describe('WS registration', () => {
  beforeEach(() => { shared.clients.clear(); shared.rooms.clear(); shared.rateLimiter.peers.clear(); messageCache.length = 0; });

  it('keeps one live entry per socket when it registers under another peerId', async () => {
    const ws = connect();
    await ws.say({ type: 'register', peerId: 'one' });
    await ws.say({ type: 'join-room', roomId: 'default' });
    await ws.say({ type: 'register', peerId: 'two' });
    expect([...shared.clients.keys()]).toEqual(['two']);
    expect(shared.rooms.has('default')).toBe(false);
    ws.close();
    expect(shared.clients.size).toBe(0);
  });

  it('does not hand out a fresh message budget for a new peerId on the same socket', async () => {
    const ws = connect();
    for (let i = 0; i < 40; i++) await ws.say({ type: 'register', peerId: `p${i}` });
    expect(ws.of('error').some(e => e.code === 'RATE_LIMITED')).toBe(true);
    const other = connect('10.0.0.2');
    await other.say({ type: 'register', peerId: 'someone-else' });
    expect(other.of('registered')).toHaveLength(1);
  });

  it('sends the message cache once per socket', async () => {
    cacheMessage({ type: 'new-post', post: { id: 'post-1' } });
    const ws = connect();
    await ws.say({ type: 'register', peerId: 'one' });
    await ws.say({ type: 'register', peerId: 'one' });
    expect(ws.of('registered')).toHaveLength(2);
    expect(ws.of('new-post')).toHaveLength(1);
  });

  it('caps the rooms one socket can join', async () => {
    shared.rateLimiter.wsLimit = 1000;
    const ws = connect();
    await ws.say({ type: 'register', peerId: 'roomy' });
    for (let i = 0; i < 101; i++) ws.emit('message', JSON.stringify({ type: 'join-room', roomId: `r${i}` }));
    await new Promise(r => setTimeout(r, 20));
    expect(shared.rooms.size).toBe(100);
    expect(ws.of('error').map(e => e.code)).toEqual(['ROOM_LIMIT']);
    shared.rateLimiter.wsLimit = 40;
  });
});

describe('message cache', () => {
  beforeEach(() => { messageCache.length = 0; });

  it('drops expired entries and never stores oversized ones', () => {
    cacheMessage({ type: 'new-post', post: { id: 'fresh' } });
    messageCache.unshift({ type: 'new-post', post: { id: 'no-time' } }, { type: 'new-post', post: { id: 'old' }, _cachedAt: Date.now() - 8 * 86_400_000 });
    expect(liveCachedMessages().map(m => m.post.id)).toEqual(['fresh']);
    cacheMessage({ type: 'new-post', post: { id: 'huge', blob: 'x'.repeat(70_000) } });
    expect(messageCache).toHaveLength(1);
    cacheMessage({ type: 'new-event', data: { content: JSON.stringify({ id: 'post-removed' }) } });
    purgeCachedContent('post-removed');
    expect(messageCache.map(m => m.post?.id)).toEqual(['fresh']);
  });
});

describe('sessions', () => {
  beforeEach(() => { shared.sessions.clear(); dbState.execute = null; });
  const withSession = (sid, jwt) => ({ headers: { authorization: `Session ${sid}.${jwt}` } });
  const sid = 'a'.repeat(43);

  it('rejects a token without an expiry', () => {
    const enc = (o) => Buffer.from(JSON.stringify(o)).toString('base64url');
    const sign = (claims) => {
      const body = `${enc({ alg: 'HS256' })}.${enc(claims)}`;
      return `${body}.${crypto.createHmac('sha256', 'test-secret').update(body).digest('base64url')}`;
    };
    expect(verifyJWT(sign({ sub: 'u', exp: Date.now() + 1000 }))?.sub).toBe('u');
    expect(verifyJWT(sign({ sub: 'u' }))).toBeNull();
    expect(verifyJWT(sign({ sub: 'u', exp: 'never' }))).toBeNull();
    expect(verifyJWT(sign({ sub: 'u', exp: Date.now() - 1 }))).toBeNull();
  });

  it('restores a session from its row after a restart', async () => {
    const jwt = createJWT({ sub: 'user-1', email: 'a@example.com', name: 'A', provider: 'google' });
    dbState.execute = vi.fn(async (sql) => (sql.startsWith('SELECT') ? [[{ user_id: 'user-1', created_at: 1, expires_at: Date.now() + 60_000 }]] : [{}]));
    expect(await getSecureSession(withSession(sid, jwt))).toMatchObject({ sub: 'user-1', name: 'A' });
    expect(shared.sessions.has(sid)).toBe(true);
  });

  it('does not restore a missing row or one that belongs to another user', async () => {
    const jwt = createJWT({ sub: 'user-1', provider: 'google' });
    dbState.execute = vi.fn(async () => [[]]);
    expect(await getSecureSession(withSession(sid, jwt))).toBeNull();
    dbState.execute = vi.fn(async () => [[{ user_id: 'user-2', created_at: 1, expires_at: Date.now() + 60_000 }]]);
    expect(await getSecureSession(withSession(sid, jwt))).toBeNull();
    // A token without a provider cannot carry a stable voter identity.
    dbState.execute = vi.fn(async () => [[{ user_id: 'user-1', created_at: 1, expires_at: Date.now() + 60_000 }]]);
    expect(await getSecureSession(withSession(sid, createJWT({ sub: 'user-1' })))).toBeNull();
    expect(shared.sessions.size).toBe(0);
  });
});

describe('signed HTTP requests', () => {
  it('accepts each signature once, whatever its letter case', () => {
    const req = (sig) => ({ headers: { authorization: `Signed ${'a'.repeat(64)}:1:${sig}` } });
    expect(claimSignedRequest(req('ab'.repeat(64)))).toBe(true);
    expect(claimSignedRequest(req('AB'.repeat(64)))).toBe(false);
    expect(claimSignedRequest(req('cd'.repeat(64)))).toBe(true);
    expect(claimSignedRequest(req('ab'.repeat(64)), Date.now() + 12 * 60_000)).toBe(true);
  });
});
