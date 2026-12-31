// Who may change stored content, and what public reads give away (scan findings F1, F5-F8, F11, F15, F16).
import { afterEach, describe, expect, it, vi } from 'vitest';
import { createContentFirewall } from '../content-firewall.js';
import { publicRows } from '../gun-relay/public-read.js';
import { solveContentPow } from '../shared-validation/contentPow.js';
import { canonicalJSON } from '../shared-validation/canonical.js';
import { commentEditPayload } from '../shared-validation/commentEdit.js';
import { generateKeyPair, signRawSchnorr } from '../shared-validation/signatures.js';
import { buildInviteClaim, buildInviteManifest, codeOpensPoll, inviteKeyPair, readInviteManifest } from '../shared-validation/pollInvites.js';
import { createHash } from 'node:crypto';

const { dbState } = vi.hoisted(() => ({ dbState: { rows: new Map(), indexed: new Set() } }));
vi.mock('../relay-server/db.js', () => ({
  db: {},
  queryMySQL: async (sql, params) => {
    if (sql.includes('search_index')) return dbState.indexed.has(params[0]) ? [{ 1: 1 }] : [];
    const row = dbState.rows.get(params[0]);
    return row ? [{ data: JSON.stringify(row) }] : [];
  },
}));
vi.mock('../relay-server/config.js', () => ({ sanitizeId: (v) => v, fs: {} }));
vi.mock('../relay-server/persistence.js', () => ({ pollPolicyRegistry: new Map() }));
vi.mock('../relay-server/auth.js', () => ({ getSecureSession: async () => null }));
vi.mock('../relay-server/auto-categorise.js', () => ({ queueForCategorisation: () => {} }));
vi.mock('../relay-server/video-ai.js', () => ({ queueVideoAnalysis: () => {} }));
const { fetchPollPolicyOwnerRecord, resolveVoteKeysForRequest } = await import('../relay-server/votes.js');
const { recordForIndexing } = await import('../relay-server/search.js');

const NOW = 1_790_000_000_000;
const author = generateKeyPair();
const stranger = generateKeyPair();
const sha = (s) => createHash('sha256').update(s).digest('hex');

function post(id, by = author, patch = {}) {
  const p = { id, communityId: 'c-1', authorId: by.publicKey, authorName: 'Ann', title: 'Hello', content: 'World', createdAt: NOW, canonVersion: 2, upvotes: 0, ...patch };
  p.powNonce = solveContentPow({ kind: 'post', id, createdAt: p.createdAt, authorId: p.authorId });
  return signPost(p, by);
}
function signPost(p, by) {
  const payload = canonicalJSON({ authorId: p.authorId, communityId: p.communityId, content: p.content, createdAt: p.createdAt, title: p.title });
  return { ...p, authorPubkey: by.publicKey, contentSignature: signRawSchnorr(payload, by.privateKey) };
}
function comment(patch = {}, by = author) {
  const c = { id: 'comment_1_a', postId: 'post-1', communityId: 'c-1', authorId: by.publicKey, authorName: 'Ann', content: 'first', createdAt: NOW, canonVersion: 2, ...patch };
  const payload = canonicalJSON({ content: c.content, postId: c.postId, communityId: c.communityId, timestamp: c.createdAt });
  return { ...c, authorPubkey: by.publicKey, contentSignature: signRawSchnorr(sha(payload), by.privateKey) };
}
function poll(patch = {}, by = author) {
  const p = { id: 'poll-1', communityId: 'c-1', authorId: by.publicKey, question: 'Tea?', createdAt: NOW, ...patch };
  const payload = JSON.stringify({ question: p.question, communityId: p.communityId, timestamp: p.createdAt, voteTrustPolicy: null });
  return { ...p, authorPubkey: by.publicKey, contentSignature: signRawSchnorr(sha(payload), by.privateKey) };
}

function relay(records = {}) {
  const map = new Map(Object.entries(records));
  const fw = createContentFirewall({ loadRecord: async (s) => map.get(s) ?? null, now: () => NOW, log: () => {} });
  const send = (msg) => fw.filterFrame(JSON.stringify(msg), 'ip');
  return {
    /** The node as Gun gets to see it. */
    async passed(soul, node) {
      const out = await send({ '#': 'm', put: { [soul]: { _: { '#': soul, '>': {} }, ...node } } });
      const { _, ...fields } = out.raw ? JSON.parse(out.raw).put[soul] : {};
      return fields;
    },
    async put(soul, node) {
      const out = await send({ '#': 'm', put: { [soul]: { _: { '#': soul, '>': {} }, ...node } } });
      return out.rejected[0]?.err ?? null;
    },
    get: async (get) => (await send({ '#': 'g', get })).raw !== null,
  };
}

describe('rewriting stored content', () => {
  const soul = 'v5/communities/c-1/posts/post-1';
  const stored = post('post-1');

  it('refuses a stranger, whatever they do with the signature', async () => {
    const r = relay({ [soul]: stored });
    expect(await r.put(soul, { title: 'x' })).toBe('author-signature-required');
    expect(await r.put(soul, { title: 'x', content: 'y', contentSignature: '' })).toBe('author-signature-required');
    expect(await r.put(soul, { title: null })).toBe('author-signature-required');
    expect(await r.put(soul, { ...signPost({ ...stored, title: 'x' }, stranger) })).toBe('author-signature-required');
    expect(await r.put(soul, { imageIPFS: 'bafy' })).toBe('author-signature-required');
    // A fresh stamp for the same id is no way around it.
    expect(await r.put(soul, post('post-1', stranger, { title: 'x' }))).toBe('author-signature-required');
  });

  it('keeps counters and re-syncs working, and has no way to swap in another signed text', async () => {
    const r = relay({ [soul]: stored });
    expect(await r.put(soul, { upvotes: 3, score: 3, commentCount: 1, communityId: 'c-1' })).toBeNull();
    expect(await r.put(soul, { ...stored, imageIPFS: '', authorShowRealName: false, tags: 'a,b' })).toBeNull();
    const edit = signPost({ ...stored, title: 'Better' }, author);
    expect(await r.put(soul, { title: edit.title, contentSignature: edit.contentSignature })).toBe('author-signature-required');
  });

  it('freezes unsigned legacy content but lets it re-sync', async () => {
    const legacy = { id: 'post-1', title: 'Old', content: 'text', authorId: 'device-1', createdAt: 5 };
    const r = relay({ [soul]: legacy });
    expect(await r.put(soul, legacy)).toBeNull();
    expect(await r.put(soul, { downvotes: 1 })).toBeNull();
    expect(await r.put(soul, { title: 'New' })).toBe('author-signature-required');
    expect(await r.put(soul, { authorPubkey: stranger.publicKey })).toBe('author-signature-required');
  });

  it('holds the second copy of an item to the first', async () => {
    const root = 'v5/posts/post-1';
    const r = relay({ [root]: stored });
    expect(await r.put(soul, stored)).toBeNull();
    expect(await r.put('v5/communities/c-2/posts/post-1', post('post-1', stranger, { communityId: 'c-2' }))).toBe('author-signature-required');
    expect(await r.put('v5/communities/c-2/posts/post-1', stored)).toBe('community-mismatch');
  });

  it('checks new content before the store has it', async () => {
    const r = relay();
    expect(await r.put('v5/posts/post-2', post('post-2'))).toBeNull();
    expect(await r.put('v5/posts/post-2', { title: 'x' })).toBe('author-signature-required');
    const unsigned = { ...post('post-3'), contentSignature: '', authorPubkey: '' };
    expect(await r.put('v5/posts/post-3', unsigned)).toBe('author-signature-required');
    expect(await r.put('v5/posts/post-4', { ...post('post-4'), title: 'swapped' })).toBe('author-signature-invalid');
  });

  it('drops bad entries but lets the rest of a node through', async () => {
    const link = (t) => ({ '#': t });
    const r = relay({ 'v5/polls/poll-1': poll() });
    // Main index entries may lead to the item's own community copy; '#' and '>' are old storage junk.
    const good = { 'poll-1': link('v5/communities/c-1/polls/poll-1'), 'poll-2': link('v5/polls/poll-2') };
    expect(await r.passed('v5/polls', { ...good, '#': 'v5/x', '>': link('v5/polls/poll-1/_/>'), options: link('v5/x') })).toEqual(good);
    expect(await r.put('v5/polls', { 'poll-1': link('v5/communities/c-evil/polls/poll-1') })).toBe('foreign-link');
    expect(await r.put('v5/polls', { 'poll-1': link('v5/communities/c-1/polls/poll-9') })).toBe('foreign-link');
    expect(await r.put('v5/polls/poll-1', { options: link('v5/communities/c-evil/polls/poll-1/options') })).toBe('foreign-link');
    expect(await r.put('v5/polls/poll-1', { options: link('v5/communities/c-1/polls/poll-1/options') })).toBeNull();
  });

  it('leaves out a node with only bad links, not the message around it', async () => {
    const fw = createContentFirewall({ loadRecord: async (k) => (k === soul ? stored : null), now: () => NOW, log: () => {} });
    const junk = `${soul}/_`;
    const out = await fw.filterFrame(JSON.stringify({ '#': 'm', put: { [junk]: { '>': { '#': 'v5/x' } }, [soul]: { upvotes: 2 } } }), 'ip');
    expect(out.rejected).toEqual([]);
    expect(JSON.parse(out.raw).put).toEqual({ [soul]: { upvotes: 2 } });
    const bad = await fw.filterFrame(JSON.stringify({ '#': 'm', put: { [junk]: { '>': { '#': 'v5/x' } }, [soul]: { title: 'x' } } }), 'ip');
    expect(bad.raw).toBeNull();
  });

  it('refuses other spellings of a path, which MySQL would treat as the same row', async () => {
    const r = relay({ [soul]: stored });
    for (const s of ['v5/Posts/post-1', 'V5/posts/post-1', 'v5/p\u00f6sts/post-1', 'v5/p\u00f8sts/post-1', 'v5/posts\u200b/post-1', 'v5/posts/post-1 ',
      '\uff565/posts/post-1', 'v5/communities\uff0fc-1/posts/post-1', 'v5/polls/poll-1/Options/0', 'v5/communities/c-1/polls/x/polls/poll-1/options/0']) {
      expect([s, await r.put(s, { title: 'x', text: 'x', id: 'x' })]).toEqual([s, 'bad-path']);
    }
    expect(await r.put('v5/communities/c-caf\u00e9', { name: 'Caf\u00e9' })).toBeNull();
    expect(await r.put('usernames/Posts', { pubkey: 'x' })).toBeNull();
    expect(await r.put('videos/x', { a: 1 })).toBeNull();
  });

  it('ties an author id that is a key to the key that signs', async () => {
    const forged = signPost({ ...post('post-5', stranger), authorId: author.publicKey }, stranger);
    forged.powNonce = solveContentPow({ kind: 'post', id: 'post-5', createdAt: NOW, authorId: author.publicKey });
    expect(await relay().put('v5/posts/post-5', forged)).toBe('author-signature-invalid');
    expect(await relay().put('v5/posts/post-5', { ...forged, isEncrypted: true })).toBe('author-signature-invalid');
  });

  it('refuses links that lead elsewhere and look-alike paths', async () => {
    const r = relay();
    expect(await r.put('v5/posts', { 'post-1': { '#': 'v5/posts/post-1' } })).toBeNull();
    expect(await r.put('v5/posts', { 'post-1': null })).toBeNull();
    expect(await r.put('v5/posts', { 'post-1': { '#': 'v5/users/evil' } })).toBe('foreign-link');
    expect(await r.put('v5', { posts: { '#': 'v5/users/evil' } })).toBe('foreign-link');
    // The community copy shares the main copy's comments, and nobody else's.
    const copy = 'v5/communities/c-1/posts/post-1';
    const held = relay({ [copy]: post('post-1') });
    expect(await held.put(copy, { comments: { '#': 'v5/posts/post-1/comments' } })).toBeNull();
    expect(await held.put(copy, { comments: { '#': 'v5/posts/post-2/comments' } })).toBe('foreign-link');
    expect(await r.put('v5/a/polls/poll-1', { question: 'x' })).toBe('bad-path');
    expect(await r.put('v5/communities/a/b/posts/post-1', { title: 'x' })).toBe('bad-path');
    expect(await r.put('v5/posts/post-1/comments/comment_1', { commentId: 'comment_1' })).toBeNull();
  });
});

describe('comments', () => {
  const soul = 'v5/comments/comment_1_a';
  const edited = (patch, by = author) => {
    const c = comment({ edited: true, editedAt: NOW + 1, ...patch }, by);
    return { ...c, editSignature: signRawSchnorr(commentEditPayload(c), by.privateKey) };
  };

  it('takes edits and deletions from the author only', async () => {
    const r = relay({ [soul]: comment() });
    expect(await r.put(soul, edited({ content: 'second' }))).toBeNull();
    expect(await r.put(soul, edited({ content: '[deleted]', deleted: true }))).toBeNull();
    expect(await r.put(soul, comment({ content: 'second', edited: true, editedAt: NOW + 1 }))).toBeNull(); // older client
    expect(await r.put(soul, { deleted: true })).toBe('author-signature-required');
    expect(await r.put(soul, { ...edited({ content: 'x' }, stranger), authorId: author.publicKey })).toBe('author-signature-required');
    expect(await r.put(soul, { upvotes: 2 })).toBeNull();
  });

  it('does not let an older signed version come back', async () => {
    const r = relay({ [soul]: edited({ content: 'second' }) });
    expect(await r.put(soul, { ...comment(), edited: true, editedAt: NOW + 9 })).toBe('author-signature-required');
    expect(await r.put(soul, { ...comment(), editSignature: '', edited: false, editedAt: 0 })).toBe('author-signature-required');
    const gone = relay({ [soul]: comment({ content: '[deleted]', deleted: true }) });
    expect(await gone.put(soul, { ...comment(), deleted: false })).toBe('author-signature-required');
  });

  it('accepts signed edits of encrypted comments, which it cannot read', async () => {
    const enc = { ...comment(), content: '🔒', isEncrypted: true, encryptedContent: 'aaa', authTag: 't' };
    const r = relay({ [soul]: enc });
    const next = { ...enc, encryptedContent: 'bbb', edited: true, editedAt: NOW + 1 };
    expect(await r.put(soul, next)).toBe('author-signature-required');
    expect(await r.put(soul, { ...next, editSignature: signRawSchnorr(commentEditPayload(next), author.privateKey) })).toBeNull();
  });
});

describe('polls', () => {
  const soul = 'v5/polls/poll-1';
  const options = { '0': { '#': `${soul}/options/0` }, '1': { '#': `${soul}/options/1` } };
  const held = { [soul]: poll({ isPrivate: true }), [`${soul}/options`]: options, [`${soul}/options/0`]: { id: 'o0', text: 'Yes', votes: 1 } };

  it('fixes question and options, not the counts', async () => {
    const r = relay(held);
    expect(await r.put(soul, { question: 'Coffee?' })).toBe('author-signature-required');
    expect(await r.put(soul, { isPrivate: false })).toBe('author-signature-required');
    expect(await r.put(soul, { totalVotes: 9, isExpired: false })).toBeNull();
    expect(await r.put(`${soul}/options/0`, { id: 'o0', text: 'Yes', votes: 2 })).toBeNull();
    expect(await r.put(`${soul}/options/0`, { text: 'No' })).toBe('author-signature-required');
    expect(await r.put(`${soul}/options/7`, { id: 'o7', text: 'Spam' })).toBe('author-signature-required');
    expect(await relay().put(`${soul}/options/0`, { id: 'o0', text: 'Yes' })).toBeNull();
    expect(await r.put(`${soul}/options`, { 7: { '#': `${soul}/options/7` } })).toBe('foreign-link');
    expect(await r.put(`${soul}/options`, { 1: null })).toBe('foreign-link');
    expect(await r.put(`${soul}/options`, options)).toBeNull();
    expect(await relay().put(`${soul}/options`, options)).toBeNull();
  });

  it('accepts invite records only from the poll author and the code holder', async () => {
    const code = 'ABCDEFGH12345678';
    const manifest = buildInviteManifest('poll-1', [code], author.privateKey);
    expect(manifest.json).not.toContain(code);
    expect(readInviteManifest(manifest, 'poll-1', author.publicKey)).toEqual([inviteKeyPair('poll-1', code).publicKey]);
    expect(readInviteManifest(manifest, 'poll-2', author.publicKey)).toBeNull();

    const r = relay(held);
    expect(await r.put(`${soul}/inviteManifest`, manifest)).toBeNull();
    expect(await r.put(`${soul}/inviteManifest`, buildInviteManifest('poll-1', [code], stranger.privateKey))).toBe('invite-signature-required');

    const claim = (state, voter, at) => buildInviteClaim({ pollId: 'poll-1', code, voter, state, at });
    const used = claim('used', author.publicKey, 5);
    const claimSoul = `${soul}/inviteClaims/${used.key}`;
    expect(await r.put(claimSoul, used.record)).toBeNull();
    expect(await r.put(claimSoul, { json: used.record.json, sig: '00'.repeat(64) })).toBe('invite-signature-required');
    expect(await relay({ [claimSoul]: used.record }).put(claimSoul, claim('used', stranger.publicKey, 9).record)).toBe('invite-already-used');
  });
});

describe('plaintext invite codes from before signed lists', () => {
  const base = 'v5/polls/poll-1', code = 'ABCD1234';
  const legacy = { soul: `${base}/inviteCodesByCode/${code}`, data: '{}' };

  it('cannot be added, only used', async () => {
    expect(await relay().put(legacy.soul, { code, used: false })).toBe('invite-signature-required');
    expect(await relay().put(`${base}/inviteCodes/0`, { code })).toBe('invite-signature-required');
    expect(await relay({ [legacy.soul]: { code, used: false } }).put(legacy.soul, { code, used: true })).toBeNull();
  });

  it('never open a poll that has a signed list', () => {
    const manifest = (key) => ({ soul: `${base}/inviteManifest`, data: JSON.stringify(buildInviteManifest('poll-1', ['ZZZZZZZZ99999999'], key)) });
    const opens = (rows, c) => codeOpensPoll(rows, base, 'poll-1', author.publicKey, c);
    expect(opens([legacy], code)).toBe(true);
    expect(opens([legacy, manifest(author.privateKey)], code)).toBe(false);
    expect(opens([manifest(author.privateKey)], 'ZZZZZZZZ99999999')).toBe(true);
    expect(opens([manifest(stranger.privateKey)], 'ZZZZZZZZ99999999')).toBe(false);
    expect(opens([], code)).toBe(false);
  });

  it('and DM rooms are not listed through their children', async () => {
    const room = { soul: 'v5/chats/a:b', data: {} };
    const none = async () => new Map();
    for (const row of [legacy, room]) {
      expect(await publicRows([row], row.soul.slice(0, row.soul.lastIndexOf('/') + 1), none)).toEqual([]);
      expect(await publicRows([row], row.soul, none)).toEqual([row]);
    }
  });
});

describe('private reads', () => {
  it('never lists DM rooms or invite codes over Gun', async () => {
    const r = relay();
    const room = `${author.publicKey}:${stranger.publicKey}`;
    expect(await r.put(`v5/users/${author.publicKey}/rooms/${room}`, { roomId: room })).toBe('private-index');
    expect(await r.get({ '#': `v5/users/${author.publicKey}/rooms` })).toBe(false);
    expect(await r.get({ '#': { '*': 'v5/users/' }, '.': 'rooms' })).toBe(true);
    expect(await r.get({ '#': 'v5/chats' })).toBe(false);
    expect(await r.get({ '#': 'v5/chats', '.': { '*': 'a' } })).toBe(false);
    expect(await r.get({ '#': 'v5/chats', '.': room })).toBe(true);
    expect(await r.get({ '#': `v5/chats/${room}` })).toBe(true);
    expect(await r.get({ '#': 'v5/polls/poll-1/inviteCodes' })).toBe(false);
    expect(await r.get({ '#': 'v5/polls/poll-1/inviteCodesByCode' })).toBe(false);
    expect(await r.get({ '#': 'v5/polls/poll-1/inviteCodesByCode', '.': 'ABCD1234' })).toBe(true);
    expect(await r.get({ '#': 'v5/posts' })).toBe(true);
  });

  it('keeps dark communities, rendezvous rows and private polls out of /db reads', async () => {
    const store = {
      'v5/communities/c-dark': { id: 'c-dark', darkMode: true },
      'v5/communities/c-dark/posts/post-1': { id: 'post-1', title: 'hidden' },
      'v5/communities/c-1': { id: 'c-1' },
      'v5/posts/post-1': { id: 'post-1', title: 'hidden', communityId: 'c-dark' },
      'v5/posts/post-2': { id: 'post-2', title: 'open', communityId: 'c-1' },
      'v5/polls/poll-1': { id: 'poll-1', question: 'secret?', isPrivate: true, communityId: 'c-1' },
      'v5/polls/poll-1/options/0': { id: 'o', text: 'secret' },
      'v5/polls/poll-1/inviteCodes/0': { code: 'ABCD1234' },
      'v5/users/u/rooms/a:b': { roomId: 'a:b' },
      'interpoll-rendezvous:v5/communities/c-dark/community': { rendezvousSeed: 's' },
    };
    const loadMany = async (souls) => new Map(souls.filter(s => store[s]).map(s => [s, store[s]]));
    const read = async (prefix) => (await publicRows(
      Object.entries(store).filter(([s]) => s.startsWith(prefix)).map(([soul, data]) => ({ soul, data })), prefix, loadMany));
    expect((await read('v5/')).map(r => r.soul)).toEqual(['v5/communities/c-1', 'v5/posts/post-2', 'v5/polls/poll-1']);
    expect((await read('v5/polls/poll-1'))[0].data).not.toHaveProperty('question');
    expect(await read('interpoll-rendezvous')).toEqual([]);
    expect((await read('v5/communities/c-dark')).map(r => r.soul)).toHaveLength(2);
    expect(await read('v5/communities/c-da')).toEqual([]);
  });
});

describe('relay-server', () => {
  afterEach(() => { dbState.rows.clear(); dbState.indexed.clear(); });

  it('takes a poll\'s owner only from a signed record in the active namespace', async () => {
    dbState.rows.set('polls/poll-1', poll({}, stranger));
    dbState.rows.set('v2/polls/poll-1', poll({}, stranger));
    expect(await fetchPollPolicyOwnerRecord('poll-1')).toBeNull();
    dbState.rows.set('v5/polls/poll-1', poll());
    expect((await fetchPollPolicyOwnerRecord('poll-1')).authorPubkey).toBe(author.publicKey);
    dbState.rows.set('v5/polls/poll-1', { ...poll(), authorPubkey: stranger.publicKey });
    expect(await fetchPollPolicyOwnerRecord('poll-1')).toBeNull();
  });

  it('never lets a device id stand for a voter', async () => {
    const a = await resolveVoteKeysForRequest({}, 'poll-1', 'victim-device', stranger.publicKey, false);
    const b = await resolveVoteKeysForRequest({}, 'poll-1', 'victim-device', author.publicKey, false);
    expect(a.identityKey).not.toBe(b.identityKey);
    expect(JSON.stringify(a)).not.toContain('victim-device');
    expect((await resolveVoteKeysForRequest({}, 'poll-1', 'd', '', false)).ok).toBe(false);
  });

  it('indexes the stored record, not the announced one', async () => {
    dbState.rows.set('v5/posts/post-1', post('post-1'));
    expect((await recordForIndexing('post', { id: 'post-1', title: 'defaced' }, { retryMs: [0] })).title).toBe('Hello');
    const fresh = post('post-9');
    expect((await recordForIndexing('post', fresh, { retryMs: [0] })).title).toBe('Hello');
    expect(await recordForIndexing('post', { ...fresh, title: 'defaced' }, { retryMs: [0] })).toBeNull();
    dbState.indexed.add('post-9');
    expect(await recordForIndexing('post', fresh, { retryMs: [0] })).toBeNull();
  });
});
