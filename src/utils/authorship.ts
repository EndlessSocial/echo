/**
 * Was this record changed by someone other than its author?
 *
 * Anyone can write to any node in the Gun graph, so a peer can rewrite another
 * person's post, poll or comment. Records carry the author's Schnorr
 * signature, but nothing used to check it on read. A record is "forged" when:
 *  - it carries a signature that does not verify over its signed fields, or
 *  - it carries a key that isn't its author's (authorId is the public key, so
 *    re-signing forged content with your own key while keeping the author's
 *    id and name is caught too).
 *
 *  - it names a signing key but its signature is gone: writers always set both.
 *
 * Records with neither key nor signature are NOT flagged: legacy records predate
 * signing, and older relays strip both fields from their REST API, so "unsigned"
 * can't be told apart from "stripped" here. Up-to-date relays refuse such rewrites
 * (see shared-validation/authorship.js).
 * Encrypted records are checked after decryption (their envelope has no author).
 * Measured on production (Dec 2026): 24/24 signed posts and 2/2 signed polls
 * verify and are key-bound, so this hides nothing legitimate today.
 */
import { PostService } from '../services/postService';
import { verifyCommentSignature } from '../services/commentService';
import { verifyPollSignature, pollBindingPayload } from './pollSignature';
import { CommunityService } from '../services/communityService';

const HEX_KEY = /^[0-9a-f]{64}$/i;
const cache = new Map<string, boolean>();
const MAX_CACHE = 2000;

function keyNotAuthors(r: { authorId?: string; authorPubkey?: string }): boolean {
  return !!r.authorPubkey && HEX_KEY.test(r.authorId || '')
    && r.authorPubkey.toLowerCase() !== (r.authorId || '').toLowerCase();
}

function memo(key: string, compute: () => boolean): boolean {
  const hit = cache.get(key);
  if (hit !== undefined) return hit;
  const value = compute();
  if (cache.size >= MAX_CACHE) cache.clear();
  cache.set(key, value);
  return value;
}

type Signed = { id?: string; authorId?: string; authorPubkey?: string; contentSignature?: string; canonVersion?: unknown; createdAt?: number };

function signatureStripped(r: (Signed & { isEncrypted?: boolean }) | null | undefined): boolean {
  return !!r?.authorPubkey && !r.contentSignature && !r.isEncrypted;
}

export function isForgedPost(post: Signed & { title?: string; content?: string; communityId?: string } | null | undefined): boolean {
  if (!post?.contentSignature) return signatureStripped(post);
  if (keyNotAuthors(post)) return true;
  return memo(`post\u0000${post.id}\u0000${post.contentSignature}\u0000${post.authorPubkey}\u0000${post.authorId}\u0000${post.communityId}\u0000${post.createdAt}\u0000${post.canonVersion}\u0000${post.title}\u0000${post.content}`,
    () => PostService.verifyPostSignature(post as any) === 'unverified');
}

export function isForgedPoll(poll: Signed & { question?: string; communityId?: string; isEncrypted?: boolean; voteTrustPolicy?: unknown; bindingSignature?: string } | null | undefined): boolean {
  if (!poll?.contentSignature || poll.isEncrypted) return signatureStripped(poll);
  if (keyNotAuthors(poll)) return true;
  // With a v2 binding signature the options and rules are signed too, so the key covers them.
  const bound = poll.bindingSignature ? `\u0000${poll.bindingSignature}\u0000${pollBindingPayload(poll as any)}` : '';
  return memo(`poll\u0000${poll.id}\u0000${poll.contentSignature}\u0000${poll.authorPubkey}\u0000${poll.communityId}\u0000${poll.createdAt}\u0000${poll.question}\u0000${JSON.stringify(poll.voteTrustPolicy ?? null)}${bound}`,
    () => verifyPollSignature(poll as any) === 'invalid');
}

export function isForgedComment(comment: Signed & { content?: string; postId?: string } | null | undefined): boolean {
  if (!comment?.contentSignature) return signatureStripped(comment);
  if (keyNotAuthors(comment)) return true;
  return memo(`comment\u0000${comment.id}\u0000${comment.contentSignature}\u0000${comment.authorPubkey}\u0000${JSON.stringify(comment)}`,
    () => verifyCommentSignature(comment as any) === 'unverified');
}

/**
 * Communities sign name, displayName, description, creatorId and createdAt.
 * Encrypted (private) communities are skipped: their signature covers the real
 * metadata, while the public node shows a placeholder (measured on production:
 * the one community that failed verification was exactly such a case).
 */
export function isForgedCommunity(c: { id?: string; name?: string; displayName?: string; description?: string; creatorId?: string; creatorPubkey?: string; creatorSignature?: string; createdAt?: number; isEncrypted?: boolean } | null | undefined): boolean {
  if (!c?.creatorSignature || c.isEncrypted) return false;
  if (c.creatorPubkey && HEX_KEY.test(c.creatorId || '') && c.creatorPubkey.toLowerCase() !== (c.creatorId || '').toLowerCase()) return true;
  return memo(`community\u0000${c.id}\u0000${c.creatorSignature}\u0000${c.creatorPubkey}\u0000${c.creatorId}\u0000${c.createdAt}\u0000${c.name}\u0000${c.displayName}\u0000${c.description}`,
    () => CommunityService.verifyCommunitySignature(c as any) === 'unverified');
}
