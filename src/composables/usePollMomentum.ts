// Real tally history for a poll, built from what this device has observed.
//
// Votes on the wire carry no timestamps (option.voters is a set of ids), so the
// only honest time series is the one we watch happen: every time the live tally
// changes we store a snapshot in localStorage. The poll's creation (all zeros)
// is a true first point. Nothing here is synthesised.
import { computed, onScopeDispose, ref, watch, type Ref } from 'vue';
import type { Poll } from '../types/poll';

export interface TallySnapshot { t: number; c: Record<string, number> }

const MAX_SNAPSHOTS = 240;
const key = (id: string) => `ip_poll_hist_v1_${id}`;

function load(id: string): TallySnapshot[] {
  try {
    const raw = JSON.parse(localStorage.getItem(key(id)) || '[]');
    return Array.isArray(raw) ? raw.filter(s => s && typeof s.t === 'number' && s.c) : [];
  } catch { return []; }
}

function total(s: TallySnapshot): number {
  return Object.values(s.c).reduce((a, b) => a + b, 0);
}

export function usePollMomentum(poll: Ref<Poll | null>) {
  const snapshots = ref<TallySnapshot[]>([]);
  const now = ref(Date.now());
  const tick = setInterval(() => { now.value = Date.now(); }, 1000);
  onScopeDispose(() => clearInterval(tick));

  watch(() => poll.value?.id, (id) => { snapshots.value = id ? load(id) : []; }, { immediate: true });

  watch(
    () => poll.value ? poll.value.options.map(o => `${o.id}:${o.votes}`).join('|') : '',
    () => {
      const p = poll.value;
      if (!p || !p.options?.length) return;
      const c: Record<string, number> = {};
      for (const o of p.options) c[o.id] = Math.max(0, o.votes || 0);
      const list = [...snapshots.value];
      if (!list.length && p.createdAt) {
        list.push({ t: p.createdAt, c: Object.fromEntries(p.options.map(o => [o.id, 0])) });
      }
      const last = list[list.length - 1];
      if (last && JSON.stringify(last.c) === JSON.stringify(c)) return;
      list.push({ t: Date.now(), c });
      snapshots.value = list.slice(-MAX_SNAPSHOTS);
      try { localStorage.setItem(key(p.id), JSON.stringify(snapshots.value)); } catch { /* quota */ }
    },
    { immediate: true },
  );

  /** Share (0–100) of an option at each snapshot that had votes. */
  function shareSeries(optionId: string): number[] {
    return snapshots.value
      .filter(s => total(s) > 0)
      .map(s => ((s.c[optionId] || 0) / total(s)) * 100);
  }

  /** Change in share (percentage points) since the earliest observed snapshot with votes. */
  function deltaPp(optionId: string): number | null {
    const s = shareSeries(optionId);
    if (s.length < 2) return null;
    return s[s.length - 1] - s[0];
  }

  const leaderId = computed(() => {
    const opts = poll.value?.options || [];
    if (!opts.length || !opts.some(o => o.votes > 0)) return null;
    return [...opts].sort((a, b) => b.votes - a.votes)[0].id;
  });

  /** Leader's margin over the runner-up (pp) at each snapshot — the momentum line. */
  const marginSeries = computed(() => {
    const ids = poll.value?.options.map(o => o.id) || [];
    return snapshots.value.filter(s => total(s) > 0).map(s => {
      const shares = ids.map(id => ((s.c[id] || 0) / total(s)) * 100).sort((a, b) => b - a);
      return { t: s.t, v: (shares[0] || 0) - (shares[1] || 0) };
    });
  });

  /** Votes gained per observed change, with when it happened. */
  const gains = computed(() => {
    const out: { t: number; n: number }[] = [];
    for (let i = 1; i < snapshots.value.length; i++) {
      const n = total(snapshots.value[i]) - total(snapshots.value[i - 1]);
      if (n > 0) out.push({ t: snapshots.value[i].t, n });
    }
    return out;
  });

  /** Lifetime average votes/hour since the poll opened. */
  const votesPerHour = computed(() => {
    const p = poll.value;
    if (!p?.createdAt) return 0;
    const hours = Math.max((Math.min(now.value, p.expiresAt || now.value) - p.createdAt) / 3_600_000, 1 / 60);
    return (p.totalVotes || 0) / hours;
  });

  /**
   * Net votes gained in the last hour. Summing positive steps over-counted:
   * the tally can dip transiently (0 while a page reloads, an optimistic vote
   * reconciled) and climb back, so one real vote showed up as 2. Compare the
   * current total with the last total seen before the window instead,
   * clamped to [0, current total].
   */
  const lastHourVotes = computed(() => {
    const list = snapshots.value;
    if (!list.length) return 0;
    const cutoff = now.value - 3_600_000;
    const current = poll.value?.totalVotes ?? total(list[list.length - 1]);
    let before: TallySnapshot | undefined;
    for (const s of list) { if (s.t < cutoff) before = s; else break; }
    const base = before ? total(before) : 0;
    return Math.min(current, Math.max(0, current - base));
  });

  const timeLeftMs = computed(() => (poll.value?.expiresAt ? Math.max(0, poll.value.expiresAt - now.value) : null));

  return { snapshots, shareSeries, deltaPp, leaderId, marginSeries, gains, votesPerHour, lastHourVotes, timeLeftMs, now };
}
