<template>
  <aside v-if="visible" class="rc" role="dialog" aria-labelledby="rc-title">
    <strong id="rc-title">{{ $ui("Credit the person who invited you?") }}</strong>
    <p>{{ $ui("This publishes a signed, public record linking your account to theirs. It counts toward their creator goals, and it can't be reliably removed later.") }}</p>
    <div class="rc-actions">
      <button type="button" :disabled="busy" @click="decline">{{ $ui("No thanks") }}</button>
      <button type="button" class="yes" :disabled="busy" @click="accept">{{ $ui("Yes, credit them") }}</button>
    </div>
  </aside>
</template>

<script setup lang="ts">
import { ref, watch } from 'vue';
import { useRoute } from 'vue-router';
import { useUserStore } from '../stores/userStore';

// Setup screens stay uninterrupted; the question waits until they are done.
const QUIET_PATHS = ['/onboarding', '/claim-username', '/auth/callback'];

const route = useRoute();
const userStore = useUserStore();
const visible = ref(false);
const busy = ref(false);

watch(() => route.path, (path) => {
  visible.value = !QUIET_PATHS.some(p => path.startsWith(p)) && userStore.hasPendingReferral();
}, { immediate: true });

async function accept() {
  busy.value = true;
  try { await userStore.acceptReferral(); } catch { /* stays pending, asked again later */ }
  busy.value = false;
  visible.value = false;
}
function decline() {
  userStore.declineReferral();
  visible.value = false;
}
</script>

<style scoped>
.rc { position:fixed;z-index:2147483450;left:50%;transform:translateX(-50%);bottom:calc(76px + env(safe-area-inset-bottom));width:min(420px,calc(100vw - 28px));padding:16px;border-radius:14px;border:1px solid rgba(var(--app-accent-rgb),0.42);background:var(--system-chrome-color,#040506);color:var(--app-text);box-shadow:0 18px 54px rgba(0,0,0,0.4); }
.rc strong { font-size:15px; }
.rc p { font-size:13px;line-height:1.5;color:var(--app-text-muted);margin:6px 0 14px; }
.rc-actions { display:flex;justify-content:flex-end;gap:8px; }
.rc button { padding:9px 16px;border-radius:999px;border:1px solid rgba(var(--app-ink-rgb),0.3);background:transparent;color:var(--app-text);font-size:13px;font-weight:600;cursor:pointer; }
.rc button.yes { background:var(--app-accent);color:var(--app-on-accent);border-color:transparent; }
.rc button:focus-visible { outline:2px solid var(--app-accent);outline-offset:2px; }
</style>
