import { describe, it, expect, beforeEach, vi } from 'vitest';

vi.mock('../src/services/gunService', () => ({ GunService: { getGun: vi.fn() } }));
vi.mock('../src/services/keyService', () => ({ KeyService: {} }));

import { ReferralService } from '../src/services/referralService';

const store = new Map<string, string>();
const INVITER = 'a'.repeat(64);

describe('referral consent', () => {
  beforeEach(() => {
    store.clear();
    vi.stubGlobal('localStorage', {
      getItem: (k: string) => store.get(k) ?? null,
      setItem: (k: string, v: string) => void store.set(k, v),
      removeItem: (k: string) => void store.delete(k),
    });
    vi.stubGlobal('window', { location: { search: `?ref=${INVITER}` } });
  });

  it('waits for an answer, and a no is remembered', () => {
    ReferralService.captureFromUrl();
    expect(ReferralService.hasPending()).toBe(true);
    ReferralService.decline();
    ReferralService.captureFromUrl();
    expect(ReferralService.hasPending()).toBe(false);
  });

  it('ignores existing users who open a shared link', () => {
    store.set('interpoll_onboarding_complete', 'true');
    ReferralService.captureFromUrl();
    expect(ReferralService.hasPending()).toBe(false);
  });
});
