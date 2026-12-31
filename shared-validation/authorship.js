// Who may change a stored post, comment or poll — shared by the relays.
//
// Gun lets anyone write to any node. Content records carry their author's key and a Schnorr
// signature, so a relay that already holds a record can tell an author's edit from a stranger's
// rewrite. Counters (votes, comment counts) and categorisation fields stay open to everybody.
//
// Signature formats mirror the writers: src/services/postService.ts, commentService.ts and
// src/utils/pollSignature.ts.

import { sha256 } from '@noble/hashes/sha2.js';
import { bytesToHex } from '@noble/hashes/utils.js';
import { canonicalJSON } from './canonical.js';
import { verifyRawSchnorr } from './signatures.js';
import { commentEditPayload } from './commentEdit.js';

const HEX_KEY = /^[0-9a-f]{64}$/i;
const HEX_SIG = /^[0-9a-f]{128}$/i;
const CURRENT_CANON_VERSION = 2;

const COMMON = [
  'id', 'authorId', 'authorName', 'authorShowRealName', 'authorPubkey', 'contentSignature', 'canonVersion',
  'communityId', 'createdAt', 'powNonce', 'isEncrypted', 'encryptedContent', 'authTag', 'dataVersion',
];

/** Fields only the author decides. Anything not listed (tallies, category, links) stays open. */
const PROTECTED = {
  post: [...COMMON, 'title', 'content', 'imageIPFS', 'imageThumbnail', 'imageCids', 'videoCID', 'videoThumbnailCID',
    'videoDuration', 'videoSize', 'videoWidth', 'videoHeight', 'videoMimeType'],
  comment: [...COMMON, 'content', 'postId', 'parentId', 'edited', 'editedAt', 'deleted', 'editSignature'],
  poll: [...COMMON, 'question', 'description', 'expiresAt', 'allowMultipleChoices', 'showResultsBeforeVoting',
    'requireLogin', 'isPrivate', 'voteTrustPolicy', 'bindingSignature', 'resultsLockedUntil', 'timeLockMode', 'timeLockBlock'],
};

/**
 * Fields an author can change after publishing, with a new signature. Only comments can be edited: the
 * signature of a post carries no edit time, so accepting one would let anybody bring back an older text.
 */
const EDITABLE = {
  post: new Set(),
  comment: new Set(['content', 'contentSignature', 'canonVersion', 'edited', 'editedAt', 'deleted', 'isEncrypted',
    'encryptedContent', 'authTag', 'authorName', 'editSignature']),
  poll: new Set(),
};

const BODY = { post: ['title', 'content', 'encryptedContent'], comment: ['content', 'encryptedContent'], poll: ['question', 'encryptedContent'] };

const sha256Hex = (text) => bytesToHex(sha256(new TextEncoder().encode(text)));
const blank = (v) => v === undefined || v === null || v === '' || v === false || v === 0;
const scalar = (v) => (typeof v === 'object' && v !== null ? JSON.stringify(v) : String(v));
/** Gun, MySQL and the REST API spell "absent" differently; those spellings are not a change. */
const same = (a, b) => (blank(a) && blank(b)) || (!blank(a) && !blank(b) && scalar(a) === scalar(b));

function parsePolicy(raw) {
  if (!raw) return null;
  if (typeof raw !== 'string') return raw;
  try { return JSON.parse(raw); } catch { return null; }
}

/** True when `rec` carries a content signature that its own authorPubkey really made. */
export function contentSignatureValid(kind, rec) {
  if (!rec || !HEX_KEY.test(String(rec.authorPubkey || '')) || !HEX_SIG.test(String(rec.contentSignature || ''))) return false;
  const check = (payload) => verifyRawSchnorr(payload, rec.contentSignature, rec.authorPubkey);
  const current = Number(rec.canonVersion) === CURRENT_CANON_VERSION;
  if (kind === 'post') {
    const p = { authorId: rec.authorId ?? '', communityId: rec.communityId ?? '', content: rec.content ?? '', createdAt: rec.createdAt, title: rec.title ?? '' };
    return check(current ? canonicalJSON(p) : JSON.stringify(p, Object.keys(p).sort()));
  }
  if (kind === 'comment') {
    const c = { content: rec.content ?? '', postId: rec.postId, communityId: rec.communityId ?? '', timestamp: rec.createdAt };
    return check(sha256Hex(current ? canonicalJSON(c) : JSON.stringify(c)));
  }
  if (kind === 'poll') {
    const base = { question: rec.question, communityId: rec.communityId, timestamp: rec.createdAt };
    const policy = parsePolicy(rec.voteTrustPolicy);
    if (check(sha256Hex(JSON.stringify({ ...base, voteTrustPolicy: policy })))) return true;
    return !policy && check(sha256Hex(JSON.stringify(base)));
  }
  return false;
}

/** A record is complete once it has a creation time and a body; anything less can still be filled in. */
export function isCompleteRecord(kind, rec) {
  return !!rec && !blank(rec.createdAt) && BODY[kind].some((f) => !blank(rec[f]));
}

/**
 * May `incoming` (a Gun put for one content soul) be merged onto `stored`?
 * @returns {null | 'author-signature-required'}
 */
export function checkContentUpdate(kind, stored, incoming) {
  if (!isCompleteRecord(kind, stored)) return null;
  const changed = PROTECTED[kind].filter((f) => f in incoming && !same(stored[f], incoming[f]));
  if (changed.length === 0) return null;
  const denied = 'author-signature-required';
  if (!HEX_KEY.test(String(stored.authorPubkey || ''))) return denied; // unsigned legacy: nobody can prove authorship
  if (!changed.every((f) => EDITABLE[kind].has(f))) return denied;

  const merged = { ...stored, ...incoming };
  // Once an edit is signed, only a newer signed edit replaces it, whatever this write leaves out.
  if (stored.editSignature || merged.editSignature) {
    const newer = Number(merged.editedAt) > Number(stored.editedAt || 0);
    return newer && verifyRawSchnorr(commentEditPayload(merged), String(merged.editSignature), stored.authorPubkey) ? null : denied;
  }
  // Clients from before edit signatures: public records only, and the content signature itself must be new,
  // so `edited`/`deleted` flags cannot be flipped on someone else's comment.
  if (stored.deleted || merged.isEncrypted || !changed.includes('contentSignature')) return denied;
  if (changed.includes('authorName')) return denied;
  if (changed.includes('deleted') && merged.content !== '[deleted]') return denied;
  return contentSignatureValid(kind, merged) ? null : denied;
}

/**
 * Is a brand-new record honest about its author? A public record that names a public key as its author
 * must be signed, and any signature present must verify.
 * @returns {null | 'author-signature-required' | 'author-signature-invalid'}
 */
export function checkContentCreation(kind, rec) {
  // An author id that is a key names a person: only that key may sign for it.
  if (HEX_KEY.test(String(rec.authorId || '')) && !blank(rec.authorPubkey)
    && String(rec.authorId).toLowerCase() !== String(rec.authorPubkey).toLowerCase()) return 'author-signature-invalid';
  if (rec.isEncrypted) return null; // the signature covers the plaintext, which only members can read
  if (!blank(rec.contentSignature)) return contentSignatureValid(kind, rec) ? null : 'author-signature-invalid';
  return HEX_KEY.test(String(rec.authorId || '')) ? 'author-signature-required' : null;
}
