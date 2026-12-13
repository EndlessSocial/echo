<template>
  <svg v-if="values.length >= 2" :viewBox="`0 0 ${width} ${height}`" :width="width" :height="height" class="spark" aria-hidden="true">
    <path v-if="fill" :d="areaPath" :fill="color" opacity="0.12" />
    <path :d="linePath" :stroke="color" fill="none" stroke-width="1.6" stroke-linejoin="round" stroke-linecap="round" />
    <circle v-if="dot" :cx="points[points.length - 1][0]" :cy="points[points.length - 1][1]" r="2.6" :fill="color" />
  </svg>
</template>

<script setup lang="ts">
import { computed } from 'vue';

const props = withDefaults(defineProps<{
  values: number[];
  color?: string;
  width?: number;
  height?: number;
  /** Fixed range; defaults to the data's own min/max. */
  min?: number;
  max?: number;
  fill?: boolean;
  dot?: boolean;
}>(), { color: 'currentColor', width: 100, height: 28, fill: true, dot: false });

const points = computed<[number, number][]>(() => {
  const v = props.values;
  const lo = props.min ?? Math.min(...v);
  const hi = props.max ?? Math.max(...v);
  const span = hi - lo || 1;
  const pad = 3;
  return v.map((y, i) => [
    (i / (v.length - 1)) * props.width,
    pad + (1 - (y - lo) / span) * (props.height - pad * 2),
  ]);
});

const linePath = computed(() => points.value.map(([x, y], i) => `${i ? 'L' : 'M'}${x.toFixed(1)},${y.toFixed(1)}`).join(''));
const areaPath = computed(() => `${linePath.value}L${props.width},${props.height}L0,${props.height}Z`);
</script>

<style scoped>
.spark { display: block; overflow: visible; }
</style>
