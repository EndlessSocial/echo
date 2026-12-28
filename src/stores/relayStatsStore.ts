// src/stores/relayStatsStore.ts — relay-wide counts for the home sidebars and poll trends.
import { defineStore } from 'pinia';
import { ref } from 'vue';
import { RelayStatsService, type RelayOverview, type DailyCount, type PollTrend } from '../services/relayStatsService';

const FRESH_MS = 60_000;

export const useRelayStatsStore = defineStore('relayStats', () => {
  const overview = ref<RelayOverview | null>(null);
  const daily = ref<DailyCount[] | null>(null);
  let overviewAt = 0;
  let dailyAt = 0;

  async function loadOverview(): Promise<void> {
    if (Date.now() - overviewAt < FRESH_MS) return;
    overviewAt = Date.now();
    const r = await RelayStatsService.overview();
    if (r) overview.value = r;
  }

  async function loadDaily(): Promise<void> {
    if (Date.now() - dailyAt < FRESH_MS) return;
    dailyAt = Date.now();
    const r = await RelayStatsService.daily(7);
    if (r) daily.value = r;
  }

  function loadPollTrend(pollId: string, window: '24h' | '7d'): Promise<PollTrend | null> {
    return RelayStatsService.pollTrend(pollId, window);
  }

  return { overview, daily, loadOverview, loadDaily, loadPollTrend };
});
