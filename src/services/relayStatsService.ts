// src/services/relayStatsService.ts
// Read-only relay statistics (relay-server/stats-routes.js). All calls are
// best-effort: they resolve to null on any network/HTTP error.
import config from '../config';

export interface RelayOverview { spaces: number; posts: number; polls: number; topics: number }
export interface DailyCount { day: string; posts: number; polls: number }
export interface PollTrend {
  options: Array<{ id: string; text: string }>;
  points: Array<{ t: number; counts: number[] }>;
}

async function getJson<T>(path: string, timeoutMs = 6000): Promise<T | null> {
  const ctrl = new AbortController();
  const timer = setTimeout(() => ctrl.abort(), timeoutMs);
  try {
    const res = await fetch(`${config.relay.api}${path}`, { signal: ctrl.signal });
    if (!res.ok) return null;
    return (await res.json()) as T;
  } catch {
    return null;
  } finally {
    clearTimeout(timer);
  }
}

export class RelayStatsService {
  static overview(): Promise<RelayOverview | null> {
    return getJson<RelayOverview>('/api/stats/overview');
  }

  static async daily(days = 7): Promise<DailyCount[] | null> {
    const r = await getJson<{ days: DailyCount[] }>(`/api/stats/daily?days=${days}`);
    return Array.isArray(r?.days) ? r!.days : null;
  }

  static pollTrend(pollId: string, window: '24h' | '7d'): Promise<PollTrend | null> {
    return getJson<PollTrend>(`/api/poll-trend?id=${encodeURIComponent(pollId)}&window=${window}`);
  }
}
