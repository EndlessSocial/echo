// crypto-utils.js — Pure crypto utilities with no internal dependencies.
// Safe to import from any module including gun-relay-enhanced.js.
import { createHash } from 'crypto';

// ─── Nostr event ID ───────────────────────────────────────────────────────────
// Implements NIP-01: sha256 of the canonical JSON serialisation.
export function deriveNostrEventId({ pubkey, createdAt, kind, tags, content }) {
  const serialised = JSON.stringify([0, pubkey, createdAt, kind, tags, content]);
  return createHash('sha256').update(serialised).digest('hex');
}

// ─── Dark community rendezvous soul derivation ────────────────────────────────
export const EPOCH_MS = 6 * 60 * 60 * 1000; // 6 hours
const EPOCH_SALT = 'interpoll-space';

export function currentEpoch() {
  return Math.floor(Date.now() / EPOCH_MS);
}

export function deriveSpaceSoul(seed, epoch) {
  return createHash('sha256')
    .update(`${EPOCH_SALT}:${seed}:${epoch}`)
    .digest('hex')
    .slice(0, 32);
}