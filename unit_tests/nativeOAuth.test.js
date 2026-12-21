import { describe, it, expect } from 'vitest';
import { createHash, randomBytes } from 'node:crypto';
import { parseNativeOAuthStart, issueNativeCode, redeemNativeCode } from '../relay-server/native-oauth.js';

const verifier = randomBytes(32).toString('base64url');
const challenge = createHash('sha256').update(verifier).digest('base64url');
const startUrl = (q) => new URL(`https://relay.test/auth/google/start?${q}`);
const REDIRECT = encodeURIComponent('com.interpoll.app://auth/callback');

describe('native OAuth start', () => {
  it('leaves the web flow alone', () => {
    expect(parseNativeOAuthStart(startUrl(''))).toBeNull();
  });
  it('accepts the app redirect with an S256 challenge', () => {
    expect(parseNativeOAuthStart(startUrl(`platform=native&redirect_uri=${REDIRECT}&code_challenge=${challenge}&code_challenge_method=S256`)))
      .toEqual({ native: true, nativeRedirect: 'com.interpoll.app://auth/callback', challenge });
  });
  it('rejects foreign redirects, missing challenges and plain PKCE', () => {
    expect(parseNativeOAuthStart(startUrl(`platform=native&redirect_uri=${encodeURIComponent('evil://x')}&code_challenge=${challenge}`))).toBe(false);
    expect(parseNativeOAuthStart(startUrl(`platform=native&redirect_uri=${REDIRECT}`))).toBe(false);
    expect(parseNativeOAuthStart(startUrl(`platform=native&redirect_uri=${REDIRECT}&code_challenge=${challenge}&code_challenge_method=plain`))).toBe(false);
  });
});

describe('native OAuth code exchange', () => {
  const session = { sessionId: 's'.repeat(43), jwt: 'a.b.c', user: { sub: 'u1' }, challenge };
  it('redeems once with the right verifier', () => {
    const code = issueNativeCode(session);
    expect(redeemNativeCode(code, verifier)?.user.sub).toBe('u1');
    expect(redeemNativeCode(code, verifier)).toBeNull();
  });
  it('burns the code on a wrong verifier', () => {
    const code = issueNativeCode(session);
    expect(redeemNativeCode(code, randomBytes(32).toString('base64url'))).toBeNull();
    expect(redeemNativeCode(code, verifier)).toBeNull();
  });
  it('expires codes', () => {
    const code = issueNativeCode(session, Date.now() - 10 * 60_000);
    expect(redeemNativeCode(code, verifier)).toBeNull();
  });
});
