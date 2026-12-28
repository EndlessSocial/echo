// src/services/referralService.ts
// Creator-program referral tracking (frontend-only, pre-payments).
//
// Flow: an invite link carries ?ref=<inviterUserId>. captureFromUrl() stashes
// it in localStorage on first load; if the new user agrees,
// recordPending() writes a SIGNED record
// referrals/<inviter>/<newUserId> = { at, sig } into Gun. countFor() counts only records that
//   - are keyed by a valid pubkey-hex user id (user ids ARE Schnorr pubkeys),
//   - carry a valid signature by that user over (inviter, user, at), and
//   - belong to a user with a published profile in Gun.
// So nobody can credit an inviter on someone else's behalf, or replay a record
// under another inviter. Sybil accounts (one person minting many keys) are not
// prevented client-side: anything paid must still be verified server-side.
import { GunService } from './gunService';
import { CryptoService } from './cryptoService';
import { KeyService } from './keyService';

const REF_KEY = 'echo:referral:ref';
const DONE_KEY = 'echo:referral:recorded';
const PUBKEY_RE = /^[0-9a-f]{64}$/i;

function message(inviter: string, user: string, at: number): string {
  return `echo-referral:v1:${inviter.toLowerCase()}:${user.toLowerCase()}:${at}`;
}

export class ReferralService {
  static captureFromUrl(): void {
    try {
      const ref = new URLSearchParams(window.location.search).get('ref');
      if (!ref || !PUBKEY_RE.test(ref)) return;
      if (localStorage.getItem(DONE_KEY)) return; // already attributed once
      // Only brand-new visitors count as invited, not existing users opening a shared link.
      if (localStorage.getItem('interpoll_onboarding_complete') === 'true') return;
      if (!localStorage.getItem(REF_KEY)) localStorage.setItem(REF_KEY, ref.toLowerCase());
    } catch { /* storage unavailable */ }
  }

  /** An invite link was used and the visitor hasn't answered the consent prompt. */
  static hasPending(): boolean {
    try { return Boolean(localStorage.getItem(REF_KEY)) && !localStorage.getItem(DONE_KEY); }
    catch { return false; }
  }

  static decline(): void {
    try {
      localStorage.setItem(DONE_KEY, 'declined');
      localStorage.removeItem(REF_KEY);
    } catch { /* storage unavailable */ }
  }

  /** Publishes the signed record. Call only after the user has agreed. */
  static async recordPending(userId: string | undefined | null): Promise<void> {
    try {
      const ref = localStorage.getItem(REF_KEY);
      if (!ref || !userId || localStorage.getItem(DONE_KEY)) return;
      if (!PUBKEY_RE.test(ref) || !PUBKEY_RE.test(userId) || ref === userId.toLowerCase()) {
        localStorage.removeItem(REF_KEY);
        return;
      }
      const pub = (await KeyService.getPublicKeyHex()).toLowerCase();
      if (pub !== userId.toLowerCase()) return; // only ever sign for our own identity
      const at = Date.now();
      const sig = CryptoService.sign(message(ref, pub, at), await KeyService.getPrivateKeyHex());
      GunService.getGun().get('referrals').get(ref).get(pub).put({ at, sig });
      localStorage.setItem(DONE_KEY, ref);
      localStorage.removeItem(REF_KEY);
    } catch (e) {
      console.warn('[Referral] record failed:', e);
    }
  }

  /** Number of distinct, verified users who joined via `userId`'s invite link. */
  static async countFor(userId: string, waitMs = 2500): Promise<number> {
    if (!PUBKEY_RE.test(userId)) return 0;
    const inviter = userId.toLowerCase();
    const candidates = await new Promise<string[]>((resolve) => {
      const ok = new Set<string>();
      let node: any;
      try {
        node = GunService.getGun().get('referrals').get(inviter);
        node.map().once((v: any, k: string) => {
          if (!v || typeof k !== 'string' || !PUBKEY_RE.test(k) || k.toLowerCase() === inviter) return;
          if (typeof v.at !== 'number' || typeof v.sig !== 'string' || !/^[0-9a-f]{128}$/i.test(v.sig)) return;
          if (v.at > Date.now() + 5 * 60_000) return;
          if (CryptoService.verify(message(inviter, k, v.at), v.sig, k)) ok.add(k.toLowerCase());
        });
      } catch { resolve([]); return; }
      setTimeout(() => { try { node?.off?.(); } catch { /* noop */ } resolve([...ok]); }, waitMs);
    });
    if (candidates.length === 0) return 0;
    // Require a published profile so bare throwaway keys don't count.
    const { UserService } = await import('./userService');
    const real = await Promise.all(candidates.slice(0, 200).map(async (id) => {
      try { const p = await UserService.getUser(id); return Boolean(p && p.publicKey); } catch { return false; }
    }));
    return real.filter(Boolean).length;
  }
}
