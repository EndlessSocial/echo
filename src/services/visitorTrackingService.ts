import config from '../config';

/**
 * Anonymous visitor funnel. A random id in localStorage ('echo:vid', shared with
 * the landing page's /api/visit.js tracker) tags a handful of entry events so the
 * mod panel can compare landing bounces with sign-ups and logins. No IP, no
 * fingerprint, no identity: the relay dedupes per visitor/event/day.
 */
export type VisitEvent = 'app_open' | 'onboarding_start' | 'account_created' | 'login';

const VID_KEY = 'echo:vid';

export class VisitorTrackingService {
  static visitorId(): string | null {
    try {
      let vid = localStorage.getItem(VID_KEY);
      if (!vid) {
        vid = crypto.randomUUID();
        localStorage.setItem(VID_KEY, vid);
      }
      return vid;
    } catch { return null; }
  }

  static track(event: VisitEvent): void {
    const vid = VisitorTrackingService.visitorId();
    if (!vid) return;
    const body = JSON.stringify({ vid, event, path: location.pathname, referrer: document.referrer || '' });
    const url = `${config.relay.api}/api/visit`;
    try {
      if (navigator.sendBeacon?.(url, new Blob([body], { type: 'text/plain' }))) return;
      void fetch(url, { method: 'POST', body, keepalive: true }).catch(() => {});
    } catch { /* best effort */ }
  }
}
