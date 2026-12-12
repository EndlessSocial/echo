import { defineStore } from 'pinia';
import { ref } from 'vue';

/**
 * Start-up readiness shared between App.vue (the full-screen AppLoader) and HomePage.
 *
 * App.vue keeps the loader up on a cold start into the home feed until HomePage reports
 * that its first batch of posts/polls has landed (or gave up waiting), so people never see
 * an empty or half-filled feed reshuffling under them.
 */
export const useBootStore = defineStore('boot', () => {
  const firstFeedReady = ref(false);

  function markFirstFeedReady() {
    firstFeedReady.value = true;
  }

  return { firstFeedReady, markFirstFeedReady };
});
