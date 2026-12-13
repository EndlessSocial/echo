import { describe, it, expect, vi, beforeEach } from 'vitest';
import { schnorr } from '@noble/curves/secp256k1.js';
import { bytesToHex } from '@noble/hashes/utils.js';

// One fixed device key for the browser side.
const PRIV = bytesToHex(schnorr.utils.randomSecretKey());
const PUB = bytesToHex(schnorr.getPublicKey(Buffer.from(PRIV, 'hex')));

vi.mock('../src/services/keyService', () => ({
  KeyService: {
    getPublicKeyHex: vi.fn(async () => PUB),
    getPrivateKeyHex: vi.fn(async () => PRIV),
  },
}));

import { RequestAuthService } from '../src/services/requestAuthService';
// @ts-expect-error — plain JS relay module
import { verifyRegisterProof, verifySignedRequest, verifyPresenceProof, isFirstPartyRequest } from '../relay-server/request-auth.js';
// @ts-expect-error — plain JS shared module
import { ReplayProtector } from '../shared-validation/replay.js';

const reqWith = (authorization: string) => ({ headers: { authorization } });

describe('relay request auth interop (browser signer ↔ relay verifier)', () => {
  beforeEach(() => vi.clearAllMocks());

  it('a register proof from the browser verifies on the relay', async () => {
    const proof = await RequestAuthService.registerProof('ab'.repeat(16), 'peer-1', PUB);
    expect(proof).toMatch(/^[0-9a-f]{128}$/);
    expect(verifyRegisterProof('ab'.repeat(16), 'peer-1', PUB, proof)).toBe(true);
  });

  it('a register proof does not transfer to another nonce, peer or user', async () => {
    const proof = await RequestAuthService.registerProof('ab'.repeat(16), 'peer-1', PUB);
    expect(verifyRegisterProof('cd'.repeat(16), 'peer-1', PUB, proof)).toBe(false);
    expect(verifyRegisterProof('ab'.repeat(16), 'peer-2', PUB, proof)).toBe(false);
    const other = bytesToHex(schnorr.getPublicKey(schnorr.utils.randomSecretKey()));
    expect(verifyRegisterProof('ab'.repeat(16), 'peer-1', other, proof)).toBe(false);
  });

  it('refuses to sign for an account whose key this device does not hold', async () => {
    const other = bytesToHex(schnorr.getPublicKey(schnorr.utils.randomSecretKey()));
    expect(await RequestAuthService.registerProof('ab'.repeat(16), 'peer-1', other)).toBeNull();
    expect(await RequestAuthService.authorizationFor('chat-media', other)).toBe(`Bearer ${other}`);
  });

  it('a signed upload header verifies only for its purpose and within the time window', async () => {
    const header = await RequestAuthService.authorizationFor('upload-video');
    expect(header.startsWith(`Signed ${PUB}:`)).toBe(true);
    expect(verifySignedRequest(reqWith(header), 'upload-video')).toBe(PUB);
    expect(verifySignedRequest(reqWith(header), 'chat-media')).toBeNull();
    expect(verifySignedRequest(reqWith(header), 'upload-video', Date.now() + 10 * 60_000)).toBeNull();
    expect(verifySignedRequest(reqWith(`Bearer ${PUB}`), 'upload-video')).toBeNull();
  });
});

describe('presence and first-party session gating', () => {
  it('a browser presence proof verifies on the relay and only for its user', async () => {
    const p = await RequestAuthService.presenceProof(PUB);
    expect(p).not.toBeNull();
    expect(verifyPresenceProof(PUB, p!.ts, p!.sig)).toBe(true);
    expect(verifyPresenceProof(PUB, p!.ts + 1, p!.sig)).toBe(false);
    expect(verifyPresenceProof(PUB, p!.ts, p!.sig, p!.ts + 10 * 60_000)).toBe(false);
  });

  it('honours sessions only for exact first-party origins', () => {
    const r = (headers: Record<string, string>) => isFirstPartyRequest({ headers });
    expect(r({ origin: 'https://endless.social' })).toBe(true);
    expect(r({ origin: 'https://interpoll.endless.social' })).toBe(true);
    expect(r({ origin: 'https://games.endless.social' })).toBe(false);
    expect(r({ origin: 'https://endless.sbs' })).toBe(false);
    expect(r({ origin: 'https://evil.example' })).toBe(false);
    expect(r({ origin: 'http://localhost:5173' })).toBe(false);
    expect(r({})).toBe(true);
    expect(r({ 'sec-fetch-site': 'cross-site' })).toBe(false);
  });
});

describe('replay protection covers new-post', () => {
  it('rejects a byte-identical new-post frame sent twice', () => {
    const rp = new ReplayProtector();
    const frame = { type: 'new-post', _ts: Date.now(), _nonce: 'n-1' };
    expect(rp.check(frame).fresh).toBe(true);
    expect(rp.check(frame).fresh).toBe(false);
    expect(rp.check({ type: 'new-post', _ts: Date.now() - 90_000, _nonce: 'n-2' }).fresh).toBe(false);
    rp.destroy();
  });
});
