import { CryptoService } from '../services/cryptoService';
import type { Poll } from '../types/poll';

import { canonicalJSON } from '../../shared-validation/canonical.js';

export type PollSignatureStatus = 'verified' | 'legacy-verified' | 'unsigned' | 'invalid' | 'encrypted';

/** v2 payload: binds options and voting rules, not only the question. Options are
 *  sorted by id so Gun's unordered map yields the same bytes on every peer. */
export function pollBindingPayload(poll: Pick<Poll, 'id' | 'question' | 'description' | 'communityId' | 'createdAt' | 'expiresAt' | 'allowMultipleChoices' | 'showResultsBeforeVoting' | 'requireLogin' | 'options' | 'voteTrustPolicy'>): string {
  return canonicalJSON({
    v: 2,
    id: poll.id,
    question: poll.question,
    description: poll.description || '',
    communityId: poll.communityId,
    createdAt: poll.createdAt,
    expiresAt: poll.expiresAt,
    allowMultipleChoices: !!poll.allowMultipleChoices,
    showResultsBeforeVoting: !!poll.showResultsBeforeVoting,
    requireLogin: !!poll.requireLogin,
    options: [...poll.options].map(o => ({ id: o.id, text: o.text })).sort((a, b) => (a.id < b.id ? -1 : a.id > b.id ? 1 : 0)),
    voteTrustPolicy: poll.voteTrustPolicy || null,
  });
}

/** Verify only the fields actually signed by historical poll writers.
 * This does not authenticate options, result counters, author display names or a whole poll.
 * A canonical, fully bound replacement requires a separately versioned protocol migration.
 */
export function verifyPollSignature(poll: Poll): PollSignatureStatus {
  if (!poll.authorPubkey && !poll.contentSignature) return 'unsigned';
  if (!poll.authorPubkey || !poll.contentSignature) return 'invalid';
  if (poll.isEncrypted) return 'encrypted';
  // A v2 binding signature, when present, must verify. A peer can still strip it
  // and fall back to the legacy result, so the UI should treat only 'verified' as
  // proof that options and rules are the author's.
  if (poll.bindingSignature) {
    return CryptoService.verify(pollBindingPayload(poll), poll.bindingSignature, poll.authorPubkey) ? 'verified' : 'invalid';
  }
  const payload = {
    question: poll.question, communityId: poll.communityId, timestamp: poll.createdAt,
    voteTrustPolicy: poll.voteTrustPolicy || null,
  };
  if (CryptoService.verify(CryptoService.hash(JSON.stringify(payload)), poll.contentSignature, poll.authorPubkey)) {
    return 'legacy-verified';
  }
  // Pre-policy signatures did not carry the policy field. They may only verify with no policy.
  if (!poll.voteTrustPolicy) {
    const older = { question: poll.question, communityId: poll.communityId, timestamp: poll.createdAt };
    if (CryptoService.verify(CryptoService.hash(JSON.stringify(older)), poll.contentSignature, poll.authorPubkey)) return 'legacy-verified';
  }
  return 'invalid';
}
