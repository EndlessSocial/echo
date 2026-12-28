<template>
  <div class="lc">
    <svg :viewBox="`0 0 ${W} ${H}`" preserveAspectRatio="none" class="lc-svg" role="img" :aria-label="label">
      <g class="lc-grid">
        <line v-for="t in yTicks" :key="t.v" :x1="PL" :x2="W - PR" :y1="t.y" :y2="t.y" />
      </g>
      <g v-for="(s, si) in scaled" :key="si">
        <path v-if="area && si === 0" :d="s.area" :fill="s.color" class="lc-area" />
        <path :d="s.line" :stroke="s.color" class="lc-line" />
        <circle v-if="s.last" :cx="s.last.x" :cy="s.last.y" r="3.5" :fill="s.color" />
      </g>
    </svg>
    <div class="lc-y">
      <span v-for="t in yTicks" :key="t.v" :style="{ top: (t.y / H) * 100 + '%' }">{{ t.text }}</span>
    </div>
    <div class="lc-x">
      <span v-for="(x, i) in xLabels" :key="i">{{ x }}</span>
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed } from 'vue';

interface Series { values: number[]; color: string }
const props = withDefaults(defineProps<{
  series: Series[];
  xLabels: string[];
  /** Fixed y max (e.g. 100 for percentages); auto when omitted. */
  yMax?: number;
  ySuffix?: string;
  area?: boolean;
  label?: string;
  /** x positions in [0,1] per point; evenly spaced when omitted. */
  xs?: number[];
}>(), { ySuffix: '', area: false, label: 'chart' });

const W = 300, H = 120, PL = 4, PR = 6, PT = 8, PB = 6;

const max = computed(() => {
  if (props.yMax != null) return props.yMax;
  const m = Math.max(0, ...props.series.flatMap(s => s.values));
  if (m <= 4) return 4;
  const mag = Math.pow(10, Math.floor(Math.log10(m)));
  return Math.ceil(m / mag) * mag;
});

const yTicks = computed(() => [0, 0.5, 1].map(f => {
  const v = Math.round(max.value * (1 - f));
  return { v: f, y: PT + f * (H - PT - PB), text: `${v.toLocaleString()}${props.ySuffix}` };
}));

const scaled = computed(() => props.series.map(s => {
  const n = s.values.length;
  const pts = s.values.map((v, i) => {
    const fx = props.xs?.[i] ?? (n <= 1 ? 1 : i / (n - 1));
    return { x: PL + fx * (W - PL - PR), y: PT + (1 - Math.min(v, max.value) / (max.value || 1)) * (H - PT - PB) };
  });
  const line = pts.map((p, i) => `${i ? 'L' : 'M'}${p.x.toFixed(1)},${p.y.toFixed(1)}`).join(' ');
  const area = pts.length ? `${line} L${pts[pts.length - 1].x.toFixed(1)},${H - PB} L${pts[0].x.toFixed(1)},${H - PB} Z` : '';
  return { line, area, color: s.color, last: pts[pts.length - 1] };
}));
</script>

<style scoped>
.lc { position: relative; padding-left: 38px; padding-bottom: 20px; }
.lc-svg { width: 100%; height: 140px; display: block; overflow: visible; }
.lc-grid line { stroke: rgba(255, 255, 255, 0.08); stroke-dasharray: 3 4; stroke-width: 1; vector-effect: non-scaling-stroke; }
.lc-line { fill: none; stroke-width: 2; vector-effect: non-scaling-stroke; stroke-linejoin: round; stroke-linecap: round; }
.lc-area { opacity: 0.14; }
.lc-y { position: absolute; left: 0; top: 0; width: 34px; height: 140px; }
.lc-y span { position: absolute; right: 0; transform: translateY(-50%); font-size: 10px; color: var(--app-text-muted); font-variant-numeric: tabular-nums; }
.lc-x { display: flex; justify-content: space-between; margin-top: 6px; font-size: 10px; color: var(--app-text-muted); }
</style>
