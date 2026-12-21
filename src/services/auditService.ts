import config from '../config';
import { IntegrityService } from '@/services/integrityService';

export type ReceiptKind = 'vote' | 'comment';

interface VoteAuthorizeResponse {
  allowed: boolean;
  reservationToken?: string;
  reason?: string;
  requireLogin?: boolean;
}

interface VoteConfirmResponse {
  ok: boolean;
  alreadyRecorded?: boolean;
  reason?: string;
}

export class AuditService {
  private static readonly CLOUD_USER_KEY = 'interpoll_cloud_user';
  private static readonly RETURN_URL_KEY = 'interpoll_auth_return_url';
  private static readonly NATIVE_SESSION_KEY = 'interpoll_native_session';
  private static readonly NATIVE_PKCE_KEY = 'interpoll_native_pkce_verifier';
  private static nativeFetchInstalled = false;

  private static isNative(): boolean {
    const Cap = (globalThis as { Capacitor?: { isNativePlatform?: () => boolean } }).Capacitor;
    return !!Cap?.isNativePlatform?.();
  }

  private static base64url(bytes: Uint8Array): string {
    let bin = '';
    for (const b of bytes) bin += String.fromCharCode(b);
    return btoa(bin).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
  }

  /**
   * Native only: attach the bearer session to requests bound for the auth API.
   * The app WebView's origin never receives the relay's cookies, so this header
   * is how the relay recognises a signed-in native user. Scoped to the trusted
   * API origin so the token is never sent anywhere else.
   */
  static installNativeSessionHeader(): void {
    if (this.nativeFetchInstalled || !this.isNative()) return;
    this.nativeFetchInstalled = true;
    const original = globalThis.fetch.bind(globalThis);
    globalThis.fetch = (input: RequestInfo | URL, init?: RequestInit) => {
      try {
        const token = localStorage.getItem(AuditService.NATIVE_SESSION_KEY);
        const url = typeof input === 'string' ? input : input instanceof URL ? input.href : input.url;
        const apiOrigin = new URL(AuditService.getTrustedApiBase()).origin;
        if (token && new URL(url, location.href).origin === apiOrigin) {
          const headers = new Headers(init?.headers || (input instanceof Request ? input.headers : undefined));
          if (!headers.has('Authorization')) headers.set('Authorization', `Session ${token}`);
          return original(input, { ...init, headers });
        }
      } catch { /* fall through to the untouched request */ }
      return original(input, init);
    };
  }

  private static getTrustedApiBase(): string {
    return config.auth.api;
  }

  static async logReceipt(type: ReceiptKind, payload: any): Promise<void> {
    try {
      const body = await IntegrityService.seal(
        { type, payload } as Record<string, unknown>,
        'broadcast',
      );
      await fetch(`${config.relay.api}/api/receipts`, {
        method: 'POST',
        headers: {
          'Content-Type': 'application/json',
        },
        body: JSON.stringify(body),
      });
    } catch (_error) {
      // Backend is optional; fail silently
    }
  }

  /**
   * Ask backend if this device is allowed to vote on a poll.
   * For decentralized resilience, soft backend failures fall back to local/Gun voting
   * unless auth is explicitly required or backend explicitly reports an already-voted denial.
   */
  static async authorizeVote(
    pollId: string,
    deviceId: string,
    requireLogin = false,
  ): Promise<{ allowed: boolean; reservationToken: string | null; reason: string | null; requiresAuth: boolean }> {
    const controller = new AbortController();
    const timer = setTimeout(() => controller.abort(), 3000);
    try {
      const body = await IntegrityService.seal(
        { pollId, deviceId, requireLogin } as Record<string, unknown>,
        'vote-authorize',
      );
      const res = await fetch(`${this.getTrustedApiBase()}/api/vote-authorize`, {
        method: 'POST',
        headers: {
          'Content-Type': 'application/json',
        },
        body: JSON.stringify(body),
        signal: controller.signal,
      });

      if (!res.ok) {
        let backendReason: string | null = null;
        try {
          const parsed = await res.json() as VoteAuthorizeResponse;
          backendReason = typeof parsed?.reason === 'string' ? parsed.reason : null;
        } catch {
          backendReason = null;
        }
        const normalizedReason = backendReason?.toLowerCase() || '';
        const alreadyVotedDenied = normalizedReason.includes('already');
        const backendUnavailable = res.status === 409 || res.status >= 500;
        if (res.status === 401) {
          return {
            allowed: false,
            reservationToken: null,
            reason: 'authentication required',
            requiresAuth: true,
          };
        }
        if (!alreadyVotedDenied && backendUnavailable) {
          return {
            allowed: true,
            reservationToken: null,
            reason: 'relay authorization unavailable; continuing decentralized vote',
            requiresAuth: false,
          };
        }
        return {
          allowed: false,
          reservationToken: null,
          reason: backendReason || 'authorization failed',
          requiresAuth: false,
        };
      }

      const data = (await res.json()) as VoteAuthorizeResponse;
      if (data.allowed === true && typeof data.reservationToken === 'string' && data.reservationToken.length > 0) {
        return { allowed: true, reservationToken: data.reservationToken, reason: null, requiresAuth: false };
      }

      const reason = typeof data.reason === 'string' ? data.reason : 'authorization denied';
      return {
        allowed: false,
        reservationToken: null,
        reason,
        requiresAuth: data.requireLogin === true && reason === 'authentication required',
      };
    } catch (_error) {
      return {
        allowed: true,
        reservationToken: null,
        reason: 'relay authorization unavailable; continuing decentralized vote',
        requiresAuth: false,
      };
    } finally {
      clearTimeout(timer);
    }
  }

  static async confirmVote(
    pollId: string,
    deviceId: string,
    reservationToken: string,
    requireLogin = false,
  ): Promise<boolean> {
    const controller = new AbortController();
    const timer = setTimeout(() => controller.abort(), 3000);
    try {
      const body = await IntegrityService.seal(
        { pollId, deviceId, reservationToken, requireLogin } as Record<string, unknown>,
        'vote-confirm',
      );
      const res = await fetch(`${this.getTrustedApiBase()}/api/vote-confirm`, {
        method: 'POST',
        headers: {
          'Content-Type': 'application/json',
        },
        signal: controller.signal,
        body: JSON.stringify(body),
      });

      if (!res.ok) {
        return false;
      }

      const data = (await res.json()) as VoteConfirmResponse;
      return data.ok === true;
    } catch (_error) {
      return false;
    } finally {
      clearTimeout(timer);
    }
  }

  static async registerPollPolicy(pollId: string, requireLogin: boolean): Promise<boolean> {
    const controller = new AbortController();
    const timer = setTimeout(() => controller.abort(), 2500);
    try {
      const body = await IntegrityService.seal(
        { pollId, requireLogin } as Record<string, unknown>,
        'poll-policy',
      );
      const res = await fetch(`${this.getTrustedApiBase()}/api/poll-policy`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(body),
        signal: controller.signal,
      });
      return res.ok;
    } catch {
      return false;
    } finally {
      clearTimeout(timer);
    }
  }

  static async getCloudUser(): Promise<Record<string, unknown> | null> {
    try {
      const res = await fetch(`${this.getTrustedApiBase()}/api/me`, {
        method: 'GET',
      });
      if (!res.ok) {
        this.clearCachedCloudUser();
        return null;
      }
      const body = (await res.json()) as { user?: Record<string, unknown> | null };
      const user = body?.user ?? null;
      if (user) {
        localStorage.setItem(this.CLOUD_USER_KEY, JSON.stringify(user));
      } else {
        this.clearCachedCloudUser();
        this.clearNativeSession(); // relay no longer recognises the bearer
      }
      return user;
    } catch {
      this.clearCachedCloudUser();
      return null;
    }
  }

  static getCachedCloudUser(): Record<string, unknown> | null {
    try {
      const raw = localStorage.getItem(this.CLOUD_USER_KEY);
      if (!raw) return null;
      const parsed = JSON.parse(raw);
      return parsed && typeof parsed === 'object' ? parsed as Record<string, unknown> : null;
    } catch {
      return null;
    }
  }

  static saveReturnUrl(url: string): void {
    const safe = typeof url === 'string' && url.startsWith('/') ? url : '/home';
    localStorage.setItem(this.RETURN_URL_KEY, safe);
  }

  static consumeReturnUrl(): string {
    try {
      const raw = localStorage.getItem(this.RETURN_URL_KEY);
      localStorage.removeItem(this.RETURN_URL_KEY);
      if (raw && raw.startsWith('/')) {
        return raw;
      }
      return '/home';
    } catch {
      return '/home';
    }
  }

  static startOAuthLogin(provider: 'google' | 'microsoft' = 'google'): void {
    const startUrl = `${this.getTrustedApiBase()}/auth/${provider}/start`;

    // In the native shell a full-page redirect can't come back: the OAuth
    // callback lands on the web origin, a different origin than the app's
    // https://localhost WebView, so the cookie session is unusable there.
    // Instead open the system browser; the relay (platform=native) redirects to
    // com.interpoll.app://auth/callback?code=…, which completeNativeOAuth()
    // exchanges for a bearer session.
    const Cap = (globalThis as { Capacitor?: { isNativePlatform?: () => boolean } }).Capacitor;
    if (Cap?.isNativePlatform?.()) {
      // PKCE: only this app instance, holding the verifier, can redeem the code
      // that the relay hands to the custom scheme.
      const verifier = this.base64url(crypto.getRandomValues(new Uint8Array(32)));
      try { localStorage.setItem(this.NATIVE_PKCE_KEY, verifier); } catch { /* ignore */ }
      void crypto.subtle.digest('SHA-256', new TextEncoder().encode(verifier)).then((digest) => {
        const challenge = this.base64url(new Uint8Array(digest));
        const nativeUrl = `${startUrl}?platform=native&redirect_uri=${encodeURIComponent('com.interpoll.app://auth/callback')}`
          + `&code_challenge=${challenge}&code_challenge_method=S256`;
        return import('@capacitor/browser')
          .then(({ Browser }) => Browser.open({ url: nativeUrl }))
          .catch(() => { window.location.href = nativeUrl; });
      });
      return;
    }

    window.location.href = startUrl;
  }

  /**
   * Complete OAuth sign-in on native from the one-time code delivered via deep
   * link (`com.interpoll.app://auth/callback?code=…`). Exchanges it, with the
   * PKCE verifier saved at start, for a bearer session that
   * installNativeSessionHeader() attaches to API requests.
   */
  static async completeNativeOAuth(code: string): Promise<boolean> {
    if (!code) return false;
    let verifier = '';
    try {
      verifier = localStorage.getItem(this.NATIVE_PKCE_KEY) || '';
      localStorage.removeItem(this.NATIVE_PKCE_KEY);
    } catch { /* storage unavailable */ }
    if (!verifier) return false;
    try {
      const res = await fetch(`${this.getTrustedApiBase()}/auth/native/exchange`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ code, verifier }),
      });
      if (!res.ok) return false;
      const body = await res.json() as { token?: string; user?: Record<string, unknown> };
      if (!body.token) return false;
      localStorage.setItem(this.NATIVE_SESSION_KEY, body.token);
      this.installNativeSessionHeader();
      if (body.user) localStorage.setItem(this.CLOUD_USER_KEY, JSON.stringify(body.user));
      return true;
    } catch {
      return false;
    }
  }

  /** Forget the native bearer session (sign-out on the app). */
  static clearNativeSession(): void {
    try { localStorage.removeItem(this.NATIVE_SESSION_KEY); } catch { /* ignore */ }
  }

  private static clearCachedCloudUser(): void {
    localStorage.removeItem(this.CLOUD_USER_KEY);
  }
}
