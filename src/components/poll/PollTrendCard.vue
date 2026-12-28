<template>
  <div class="ptc">
    <div class="ptc-head">
      <span>{{ $ui("Vote share over time") }}</span>
      <div class="ptc-win" role="tablist">
        <button v-for="w in WINDOWS" :key="w" role="tab" :aria-selected="win === w" :class="{ on: win === w }" @click="win = w">{{ w }}</button>
      </div>
    </div>
    <LineChart
      v-if="ready"
      :series="series" :xs="xs" :x-labels="xLabels" :y-max="100" y-suffix="%"
      :label="$ui('Vote share over time')"
    />
    <p v-else class="ptc-empty">{{ loading ? $ui("Loading trend…") : $ui("The trend fills in as votes come in. The relay samples results every 15 minutes.") }}</p>
    <ul class="ptc-legend">
      <li v-for="(o, i) in poll.options" :key="o.id">
        <span class="dot" :style="{ background: accent(i) }"></span>
        <span class="txt">{{ plainText(o.text) }}</span>
        <span class="n">{{ shareNow(i) }}%</span>
      </li>
    </ul>
  </div>
</template>

<script setup lang="ts">
import { computed, ref, watch } from 'vue';
import type { Poll } from '../../types/poll';
import { plainText } from '@/utils/plainText';
import { optionAccent as accent } from '../../utils/pollAccents';
import { useRelayStatsStore } from '../../stores/relayStatsStore';
import type { PollTrend } from '../../services/relayStatsService';
import LineChart from '../LineChart.vue';

const WINDOWS = ['24h', '7d'] as const;
const props = defineProps<{ poll: Poll }>();
const stats = useRelayStatsStore();
const win = ref<'24h' | '7d'>('24h');
const trend = ref<PollTrend | null>(null);
const loading = ref(false);

async function load() {
  loading.value = true;
  try { trend.value = await stats.loadPollTrend(props.poll.id, win.value); }
  finally { loading.value = false; }
}
watch([() => props.poll.id, win], load, { immediate: true });

const windowMs = computed(() => (win.value === '7d' ? 7 : 1) * 86_400_000);

// Points with at least one vote, as share percentages.
const pts = computed(() => (trend.value?.points || [])
  .map(p => ({ t: p.t, total: p.counts.reduce((a, b) => a + b, 0), counts: p.counts }))
  .filter(p => p.total > 0));

const ready = computed(() => pts.value.length >= 2);

const xs = computed(() => {
  const end = Date.now(), start = end - windowMs.value;
  return pts.value.map(p => Math.min(1, Math.max(0, (p.t - start) / (end - start))));
});

const series = computed(() => props.poll.options.map((_, i) => ({
  color: accent(i),
  values: pts.value.map(p => ((p.counts[i] || 0) / p.total) * 100),
})));

const xLabels = computed(() => {
  const end = Date.now(), span = windowMs.value;
  const fmt = (t: number) => win.value === '7d'
    ? new Date(t).toLocaleDateString(undefined, { weekday: 'short' })
    : new Date(t).toLocaleTimeString(undefined, { hour: 'numeric' });
  return [0, 0.25, 0.5, 0.75].map(f => fmt(end - span + f * span)).concat('Now');
});

const total = computed(() => props.poll.options.reduce((a, o) => a + (o.votes || 0), 0));
const shareNow = (i: number) => total.value ? Math.round(((props.poll.options[i]?.votes || 0) / total.value) * 100) : 0;
</script>

<style scoped>
.ptc-head { display: flex; align-items: center; justify-content: space-between; margin-bottom: 10px; font-size: 13px; font-weight: 700; color: var(--app-text); }
.ptc-win { display: inline-flex; border: 1px solid var(--app-border, rgba(255,255,255,.1)); border-radius: 999px; padding: 2px; }
.ptc-win button { background: none; border: 0; color: var(--app-text-muted); font: inherit; font-size: 11px; font-weight: 600; padding: 3px 10px; border-radius: 999px; cursor: pointer; }
.ptc-win button.on { background: var(--app-accent); color: var(--app-on-accent); }
.ptc-empty { font-size: 12px; color: var(--app-text-muted); margin: 18px 0; }
.ptc-legend { list-style: none; margin: 8px 0 0; padding: 0; display: flex; flex-wrap: wrap; gap: 6px 16px; }
.ptc-legend li { display: flex; align-items: center; gap: 6px; font-size: 12px; color: var(--app-text-muted); }
.ptc-legend .dot { width: 9px; height: 9px; border-radius: 50%; }
.ptc-legend .txt { max-width: 160px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.ptc-legend .n { color: var(--app-text); font-weight: 700; font-variant-numeric: tabular-nums; }
</style>
