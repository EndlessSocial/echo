// Ambient types for the gitignored `shared-validation/` package, which is
// plain JS (shared with Node relay code). Frontend imports it by relative path,
// e.g. `import { canonicalJSON } from '../../shared-validation/canonical.js'`.
// The wildcard matches that specifier at any nesting depth.

declare module '*shared-validation/canonical.js' {
  /** Deterministic JSON: recursively sorts object keys, strips integrity meta fields. */
  export function canonicalJSON(obj: Record<string, unknown>): string;
  /** Stable stringify primitive used by canonicalJSON (undefined for `undefined`). */
  export function stableStringify(val: unknown): string | undefined;
  /** Integrity envelope fields stripped before canonicalization. */
  export const META_FIELDS: Set<string>;
}

declare module '*shared-validation/contentPow.js' {
  export const CONTENT_POW_VERSION: string;
  /** Minimum leading zero bits a relay accepts for a new content record. */
  export const CONTENT_POW_MIN_BITS: number;
  export const CONTENT_POW_MAX_AGE_MS: number;
  export const CONTENT_POW_FUTURE_SKEW_MS: number;
  export function sha256Words(str: string): Int32Array;
  export function sha256Hex(str: string): string;
  export function contentPowSeed(input: { kind: string; id: string; createdAt: number; authorId?: string }): string;
  export function contentPowWork(seed: string, nonce: number): number;
  export function verifyContentPow(
    rec: { kind: string; id: string; createdAt: number | string; authorId?: string; powNonce: unknown },
    opts?: { now?: number; fresh?: boolean; minBits?: number },
  ): boolean;
  export function solveContentPow(
    input: { kind: string; id: string; createdAt: number; authorId?: string },
    bits?: number,
    maxAttempts?: number,
  ): number;
}

declare module '*shared-validation/commentEdit.js' {
  /** The exact string an author signs when editing or deleting a comment. */
  export function commentEditPayload(c: {
    id: string; editedAt?: number; content?: string; deleted?: boolean; isEncrypted?: boolean;
    encryptedContent?: string; authTag?: string; contentSignature?: string;
  }): string;
}

declare module '*shared-validation/pollInvites.js' {
  export interface SignedRecord { json: string; sig: string }
  export interface InviteClaim {
    pollId: string; key: string; voter: string; state: 'reserved' | 'used' | 'free';
    reservedUntil: number; reservationId: string; at: number;
  }
  export const INVITE_CODE_LENGTH: number;
  export const MAX_INVITE_KEYS: number;
  export function normalizeInviteCode(raw: unknown): string;
  export function inviteKeyPair(pollId: string, code: string): { privateKey: string; publicKey: string };
  export function buildInviteManifest(pollId: string, codes: string[], authorPrivateKey: string): SignedRecord;
  export function readInviteManifest(record: unknown, pollId: string, authorPubkey: string | undefined): string[] | null;
  export function buildInviteClaim(input: {
    pollId: string; code: string; voter: string; state: InviteClaim['state'];
    reservedUntil?: number; reservationId?: string; at?: number;
  }): { key: string; record: SignedRecord };
  export function readInviteClaim(record: unknown, pollId: string, key: string): InviteClaim | null;
  export function codeOpensPoll(rows: Array<{ soul: string; data: string }>, base: string, pollId: string, authorPubkey: string | undefined, code: string): boolean;
  export function inviteClaimReplaces(next: InviteClaim | null, previous: InviteClaim | null): boolean;
}
