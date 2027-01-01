// Runs the relays' own validators over records signed by the Android app.
// First: bash android/gradlew -p echo-mobile :app:testDebugUnitTest
// Then:  node echo-mobile/tools/check-records.mjs
import assert from 'node:assert/strict';
import crypto from 'node:crypto';
import { readFileSync } from 'node:fs';
import { checkContentCreation, checkContentUpdate } from '../../shared-validation/authorship.js';
import { canonicalJSON } from '../../shared-validation/canonical.js';
import { verifyContentPow } from '../../shared-validation/contentPow.js';
import { verifyAction } from '../../shared-validation/engagement.js';
import { verifyContentHash } from '../../shared-validation/integrity.js';
import { verifyPoW } from '../../shared-validation/pow.js';
import { verifyRawSchnorr, verifySignature } from '../../shared-validation/signatures.js';

const records = JSON.parse(readFileSync(new URL('../app/build/records/records.json', import.meta.url), 'utf8'));
const sha = (text) => crypto.createHash('sha256').update(text).digest('hex');
const { post, poll, comment, edit, space, profile, like, view, authorize, voteEvent, block, blockVote } = records;
const key = post.authorId;
const signed = (text, signature) => assert.ok(verifyRawSchnorr(text, signature, key));
let checks = 0;
const check = (name, run) => { run(); checks++; console.log('ok  ' + name); };

for (const [kind, record] of Object.entries({ post, poll, comment })) {
  check(`${kind} signature and stamp`, () => {
    assert.equal(checkContentCreation(kind, record), null);
    const stamp = verifyContentPow({ ...record, kind });
    assert.ok(stamp === true || stamp?.ok === true || stamp?.valid === true, JSON.stringify(stamp));
  });
}
check('poll settings signature', () => signed(canonicalJSON({
  v: 2, id: poll.id, question: poll.question, description: poll.description, communityId: poll.communityId,
  createdAt: poll.createdAt, expiresAt: poll.expiresAt, allowMultipleChoices: poll.allowMultipleChoices,
  showResultsBeforeVoting: poll.showResultsBeforeVoting, requireLogin: poll.requireLogin,
  options: [...records.pollOptions].sort((a, b) => (a.id < b.id ? -1 : a.id > b.id ? 1 : 0)), voteTrustPolicy: null,
}), poll.bindingSignature));
check('comment edit and deletion', () => {
  assert.equal(checkContentUpdate('comment', comment, edit), null);
  assert.equal(checkContentUpdate('comment', { ...comment, ...edit }, records.delete), null);
  assert.equal(checkContentUpdate('comment', { ...comment, ...records.delete }, edit), 'author-signature-required');
});
check('space signature', () => signed(sha(JSON.stringify({
  name: space.name, displayName: space.displayName, description: space.description, creatorId: space.creatorId,
  timestamp: space.createdAt,
})), space.creatorSignature));
check('profile signature', () => {
  const { _sig, _pub, _hash, ...rest } = profile;
  assert.equal(sha(canonicalJSON(rest)), _hash);
  signed(canonicalJSON(rest), _sig);
});
const now = post.createdAt;
check('like and view', () => { assert.ok(verifyAction(like, { now })); assert.ok(verifyAction(view, { now })); });
check('sealed request', () => {
  assert.ok(verifyContentHash(authorize));
  assert.ok(verifySignature(authorize));
  assert.ok(verifyPoW(authorize));
});
check('vote event', () => {
  const e = voteEvent;
  const id = sha(JSON.stringify([0, e.pubkey, e.created_at, e.kind, e.tags, e.content]));
  assert.equal(id, e.id);
  const nonce = e.tags.find((tag) => tag[0] === 'pow')[1];
  assert.match(sha(`votepow:${e.pubkey}:${e.tags[0][1]}:${e.created_at}:${nonce}`), /^0000[0-3]/);
});
check('request and socket proofs', () => {
  const [, ts, signature] = records.authorization.replace('Signed ', '').split(':');
  signed(`interpoll/http/v1:chat-media:${ts}`, signature);
  signed(`interpoll/ws-register/v1:nonce:peer:${key}`, records.socketProof);
});
check('vote history block', () => {
  const { currentHash, ...b } = block;
  assert.equal(b.voteHash, sha(JSON.stringify(blockVote, Object.keys(blockVote).sort())));
  assert.equal(currentHash, sha(JSON.stringify({
    index: b.index, timestamp: b.timestamp, previousHash: b.previousHash, voteHash: b.voteHash, signature: b.signature,
    nonce: 0, pubkey: b.pubkey, actionType: b.actionType, actionLabel: b.actionLabel,
  })));
  signed(JSON.stringify({ index: b.index, voteHash: b.voteHash, previousHash: b.previousHash }), b.signature);
});
console.log(`${checks} checks passed`);
