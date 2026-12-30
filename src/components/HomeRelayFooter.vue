<template>
  <section class="hrf" :aria-label="$ui('About this relay')">
    <div class="hrf-about">
      <h2>{{ $ui("About this relay") }}</h2>
      <p>{{ $ui("Community-run spaces for polls, discussion and shared interests. No single company can delete your groups, and your private communities stay encrypted on your device.") }}</p>
      <router-link class="hrf-link" to="/platform">{{ $ui("Learn how it works") }}
        <svg viewBox="0 0 24 24" fill="none" width="15" height="15" aria-hidden="true"><path d="M7 17L17 7M9 7h8v8" stroke="currentColor" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round"/></svg>
      </router-link>
      <nav class="hrf-links" :aria-label="$ui('More about Echo')">
        <router-link to="/pricing">{{ $ui("Pricing") }}</router-link>
        <router-link to="/faq">{{ $ui("FAQ") }}</router-link>
        <router-link to="/compare">{{ $ui("Compare") }}</router-link>
      </nav>
    </div>
    <div class="hrf-chart">
      <h2>{{ $ui("Posts this week") }}<span v-if="weekly" class="hrf-total">{{ weekly.total.toLocaleString() }}</span></h2>
      <LineChart v-if="weekly" :series="[{ values: weekly.values, color: 'var(--app-accent)' }]" :x-labels="weekly.labels" area :label="$ui('Posts this week')" />
      <p v-else class="hrf-empty">{{ $ui("Relay stats are loading…") }}</p>
    </div>
  </section>
</template>

<script setup lang="ts">
import { computed, onMounted } from 'vue';
import LineChart from './LineChart.vue';
import { useRelayStatsStore } from '../stores/relayStatsStore';

const relayStats = useRelayStatsStore();
onMounted(() => { void relayStats.loadDaily(); });
const weekly = computed(() => {
  const d = relayStats.daily;
  if (!d?.length) return null;
  const values = d.map(x => x.posts + x.polls);
  const labels = d.map(x => new Date(`${x.day}T12:00:00Z`).toLocaleDateString(undefined, { weekday: 'short' }));
  return { values, labels, total: values.reduce((a, b) => a + b, 0) };
});
</script>

<style scoped>
.hrf { display: none; }
@media (min-width: 1024px) {
  .hrf {
    display: grid; grid-template-columns: 1fr 1.25fr; gap: 48px;
    width: min(1320px, calc(100% - 64px)); margin: 0 auto; padding: 8px 16px 72px;
  }
}
.hrf h2 { margin: 0 0 12px; font-size: 26px; font-weight: 800; letter-spacing: -0.02em; color: var(--app-text); text-shadow: none; display: flex; align-items: center; gap: 12px; }
.hrf-about { padding-right: 48px; border-right: 1px solid var(--app-border); }
.hrf-about p { margin: 0 0 14px; font-size: 15.5px; line-height: 1.6; color: var(--app-text-muted); max-width: 620px; }
.hrf-link { display: inline-flex; align-items: center; gap: 6px; color: var(--app-accent); font-weight: 700; font-size: 15px; text-decoration: none; }
.hrf-link:hover { text-decoration: underline; }
.hrf-links { display: flex; gap: 16px; margin-top: 14px; font-size: 13px; }
.hrf-links a { color: var(--app-text-muted); text-decoration: none; }
.hrf-links a:hover { color: var(--app-text); }
.hrf-total { font-size: 12px; font-weight: 650; padding: 3px 10px; border-radius: 999px; color: var(--app-text-muted); border: 1px solid var(--app-border); letter-spacing: 0; }
.hrf-empty { color: var(--app-text-muted); font-size: 13px; }
</style>
