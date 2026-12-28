<template>
  <section class="pi">
    <!-- Live stats strip -->
    <div class="pi-strip">
      <span v-if="isLive" class="pi-live"><span class="pi-live__dot"></span>{{ $ui("LIVE") }}</span>
      <span v-else class="pi-ended">{{ $ui("Ended") }}</span>
      <span class="pi-stat"><strong>{{ poll.totalVotes || 0 }}</strong> {{ $ui("votes") }}</span>
      <span v-if="poll.uniqueViewers" class="pi-stat"><strong>{{ poll.uniqueViewers }}</strong> {{ $ui("viewers") }}</span>
      <span class="pi-stat"><strong>{{ formatRate(m.votesPerHour.value) }}</strong> {{ $ui("votes/hr avg") }}</span>
      <span v-if="m.timeLeftMs.value !== null" class="pi-stat pi-stat--clock">
        {{ isLive ? $ui("Closes in") : $ui("Closed") }} <strong v-if="isLive">{{ formatLeft(m.timeLeftMs.value) }}</strong>
      </span>
    </div>

    <div v-if="resultsVisible && !poll.isPrivate" class="pi-card pi-trend">
      <PollTrendCard :poll="poll" />
    </div>

    <div v-if="resultsVisible" class="pi-grid">
      <!-- Momentum: leader's margin over runner-up, as observed -->
      <div class="pi-card">
        <div class="pi-card__head">
          <span>{{ $ui("Lead margin") }}</span>
          <span v-if="leader" class="pi-tag" :style="{ color: leader.color }">{{ plainText(leader.text) }} +{{ currentMargin.toFixed(1) }} pp</span>
        </div>
        <Sparkline
          v-if="marginValues.length >= 2"
          :values="marginValues" :width="320" :height="70" :min="0" color="var(--ion-color-primary)" dot
          class="pi-chart"
        />
        <p v-else class="pi-empty">{{ $ui("Trend appears once this device sees the tally change.") }}</p>
      </div>

      <!-- Vote arrivals seen by this device -->
      <div class="pi-card">
        <div class="pi-card__head">
          <span>{{ $ui("Vote arrivals") }}</span>
          <span class="pi-tag">{{ m.lastHourVotes.value }} {{ $ui("in the last hour") }}</span>
        </div>
        <div v-if="bars.length" class="pi-bars" role="img" :aria-label="$ui('Votes arriving over time')">
          <span v-for="(b, i) in bars" :key="i" class="pi-bar" :style="{ height: `${b}%` }"></span>
        </div>
        <p v-else class="pi-empty">{{ $ui("No new votes observed yet.") }}</p>
      </div>

      <!-- Share split -->
      <div class="pi-card">
        <div class="pi-card__head"><span>{{ $ui("Share split") }}</span></div>
        <div class="pi-split">
          <span
            v-for="(o, i) in poll.options" :key="o.id"
            class="pi-split__seg"
            :style="{ flexGrow: o.votes || 0, background: accent(i) }"
            :title="`${o.text}: ${o.votes}`"
          ></span>
        </div>
        <ul class="pi-legend">
          <li v-for="(o, i) in poll.options" :key="o.id">
            <span class="pi-legend__dot" :style="{ background: accent(i) }"></span>
            <span class="pi-legend__txt">{{ plainText(o.text) }}</span>
            <span class="pi-legend__n">{{ share(o.votes) }}%</span>
          </li>
        </ul>
      </div>
    </div>

    <!-- Plain-language readout of the numbers above -->
    <ul v-if="resultsVisible && insights.length" class="pi-insights">
      <li v-for="(line, i) in insights" :key="i">{{ line }}</li>
    </ul>
  </section>
</template>

<script setup lang="ts">
import { plainText } from '@/utils/plainText';
import { computed } from 'vue';
import type { Poll } from '../../types/poll';
import type { usePollMomentum } from '../../composables/usePollMomentum';
import { optionAccent as accent } from '../../utils/pollAccents';
import { ui } from '../../i18n';
import Sparkline from './Sparkline.vue';
import PollTrendCard from './PollTrendCard.vue';

const props = defineProps<{ poll: Poll; resultsVisible: boolean; momentum: ReturnType<typeof usePollMomentum> }>();
const m = props.momentum;

const isLive = computed(() => !props.poll.expiresAt || m.timeLeftMs.value! > 0);
const totalVotes = computed(() => props.poll.options.reduce((a, o) => a + (o.votes || 0), 0));
const share = (v: number) => (totalVotes.value ? Math.round((v / totalVotes.value) * 1000) / 10 : 0);

const ranked = computed(() => props.poll.options
  .map((o, i) => ({ ...o, color: accent(i) }))
  .sort((a, b) => b.votes - a.votes));
const leader = computed(() => (totalVotes.value ? ranked.value[0] : null));
const currentMargin = computed(() => (ranked.value.length > 1
  ? share(ranked.value[0].votes) - share(ranked.value[1].votes)
  : share(ranked.value[0]?.votes || 0)));

const marginValues = computed(() => m.marginSeries.value.map(p => p.v));

const bars = computed(() => {
  const g = m.gains.value.slice(-24);
  const max = Math.max(1, ...g.map(x => x.n));
  return g.map(x => Math.max(8, (x.n / max) * 100));
});

const insights = computed(() => {
  const out: string[] = [];
  const r = ranked.value;
  if (leader.value && r.length > 1) {
    if (r[0].votes === r[1].votes) out.push(`${ui("Tied at the top:")} ${r[0].text} / ${r[1].text}`);
    else out.push(`${r[0].text} ${ui("leads by")} ${r[0].votes - r[1].votes} ${ui("votes")} (${currentMargin.value.toFixed(1)} pp)`);
  }
  const movers = props.poll.options
    .map(o => ({ o, d: m.deltaPp(o.id) }))
    .filter((x): x is { o: typeof x.o; d: number } => x.d !== null && Math.abs(x.d) >= 0.5)
    .sort((a, b) => Math.abs(b.d) - Math.abs(a.d));
  if (movers[0]) out.push(`${ui("Biggest swing since you started watching:")} ${movers[0].o.text} ${movers[0].d > 0 ? '+' : ''}${movers[0].d.toFixed(1)} pp`);
  if (m.lastHourVotes.value) out.push(`${m.lastHourVotes.value} ${ui("new votes arrived in the last hour")}`);
  return out;
});

function formatRate(r: number): string {
  return r >= 10 ? Math.round(r).toString() : r.toFixed(1);
}
function formatLeft(ms: number): string {
  const s = Math.floor(ms / 1000);
  const d = Math.floor(s / 86400), h = Math.floor((s % 86400) / 3600), mi = Math.floor((s % 3600) / 60), se = s % 60;
  if (d) return `${d}d ${h}h`;
  if (h) return `${h}h ${mi}m`;
  return `${mi}:${String(se).padStart(2, '0')}`;
}
</script>

<style scoped>
.pi { margin: 4px 0 18px; }
.pi-strip { display: flex; flex-wrap: wrap; align-items: center; gap: 8px 18px; font-size: .82rem; color: var(--app-text-muted, #9aa4b2); margin-bottom: 12px; }
.pi-stat strong { color: var(--ion-text-color); font-variant-numeric: tabular-nums; }
.pi-live { display: inline-flex; align-items: center; gap: 6px; padding: 2px 9px; border-radius: 6px; background: rgba(255, 77, 77, .15); color: #ff5c5c; font-weight: 800; letter-spacing: .04em; font-size: .72rem; }
.pi-live__dot { width: 7px; height: 7px; border-radius: 50%; background: #ff5c5c; animation: pi-pulse 1.4s infinite; }
.pi-ended { padding: 2px 9px; border-radius: 6px; background: rgba(255,255,255,.08); font-weight: 700; font-size: .72rem; }
@keyframes pi-pulse { 50% { opacity: .3; } }
@media (prefers-reduced-motion: reduce) { .pi-live__dot { animation: none; } }

.pi-grid { display: grid; grid-template-columns: repeat(auto-fit, minmax(220px, 1fr)); gap: 10px; }
.pi-trend { margin-bottom: 12px; }
.pi-card { padding: 12px 14px; border-radius: 14px; background: rgba(255,255,255,.025); border: 1px solid rgba(255,255,255,.08); min-width: 0; }
.pi-card__head { display: flex; justify-content: space-between; gap: 8px; font-size: .8rem; font-weight: 650; margin-bottom: 10px; }
.pi-tag { font-weight: 700; font-size: .75rem; color: var(--ion-color-primary); white-space: nowrap; overflow: hidden; text-overflow: ellipsis; max-width: 60%; }
.pi-chart { width: 100%; height: 70px; }
.pi-empty { font-size: .75rem; opacity: .55; margin: 6px 0; }

.pi-bars { display: flex; align-items: flex-end; gap: 3px; height: 70px; }
.pi-bar { flex: 1; max-width: 12px; border-radius: 2px 2px 0 0; background: var(--ion-color-primary); opacity: .85; }

.pi-split { display: flex; height: 10px; border-radius: 5px; overflow: hidden; background: rgba(255,255,255,.06); gap: 2px; }
.pi-split__seg { flex-basis: 0; min-width: 0; }
.pi-legend { list-style: none; padding: 0; margin: 10px 0 0; display: flex; flex-direction: column; gap: 4px; font-size: .75rem; }
.pi-legend li { display: flex; align-items: center; gap: 6px; }
.pi-legend__dot { width: 8px; height: 8px; border-radius: 2px; flex: none; }
.pi-legend__txt { flex: 1; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.pi-legend__n { font-variant-numeric: tabular-nums; opacity: .8; }

.pi-insights { list-style: none; margin: 10px 0 0; padding: 10px 14px; border-radius: 14px; border: 1px solid rgba(255,255,255,.08); font-size: .8rem; display: flex; flex-direction: column; gap: 6px; }
.pi-insights li::before { content: '›'; color: var(--ion-color-primary); font-weight: 800; margin-right: 8px; }
</style>
