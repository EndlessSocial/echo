import { KeyService } from './keyService';
import { CryptoService } from './cryptoService';

const HEX64 = /^[0-9a-f]{64}$/i;

/**
 * Proofs that this device holds the Schnorr key behind an account id, for the relay.
 * Message formats must match relay-server/request-auth.js exactly.
 */
export class RequestAuthService {
  /** Signs the relay WS register frame. Null when there is no nonce or we don't hold `userId`'s key. */
  static async registerProof(nonce: string, peerId: string, userId: string): Promise<string | null> {
    if (!nonce || !HEX64.test(userId)) return null;
    const privateKey = await this.privateKeyFor(userId);
    if (!privateKey) return null;
    return CryptoService.sign(`interpoll/ws-register/v1:${nonce}:${peerId}:${userId}`, privateKey);
  }

  /** Signs a presence claim for the Gun relay. Null when we don't hold `userId`'s key. */
  static async presenceProof(userId: string): Promise<{ ts: number; sig: string } | null> {
    if (!HEX64.test(userId)) return null;
    const privateKey = await this.privateKeyFor(userId);
    if (!privateKey) return null;
    const ts = Date.now();
    return { ts, sig: CryptoService.sign(`interpoll/presence/v1:${ts}:${userId}`, privateKey) };
  }

  /**
   * Authorization header for an upload endpoint. Signed with our key when `account` is ours
   * (or omitted); otherwise the legacy `Bearer <account>` claim.
   */
  static async authorizationFor(purpose: string, account?: string): Promise<string> {
    try {
      const pub = account ?? await KeyService.getPublicKeyHex();
      const privateKey = await this.privateKeyFor(pub);
      if (privateKey) {
        const ts = Date.now();
        const sig = CryptoService.sign(`interpoll/http/v1:${purpose}:${ts}`, privateKey);
        return `Signed ${pub}:${ts}:${sig}`;
      }
      return `Bearer ${pub}`;
    } catch {
      return account ? `Bearer ${account}` : '';
    }
  }

  private static async privateKeyFor(account: string): Promise<string | null> {
    try {
      const pub = await KeyService.getPublicKeyHex();
      if (pub.toLowerCase() !== account.toLowerCase()) return null;
      return await KeyService.getPrivateKeyHex();
    } catch {
      return null;
    }
  }
}
