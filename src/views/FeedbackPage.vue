<template>
  <ion-page>
    <ion-header>
      <ion-toolbar>
        <ion-buttons slot="start">
          <button class="back-btn" :aria-label="$ui('Back')" @click="goBack">
            <svg viewBox="0 0 24 24" fill="none"><path d="M15 18l-6-6 6-6" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"/></svg>
          </button>
        </ion-buttons>
        <ion-title>{{ $ui("Send feedback") }}</ion-title>
      </ion-toolbar>
    </ion-header>

    <ion-content>
      <DesktopPageShell>
        <div class="fb-body">
          <div v-if="sent" class="fb-card fb-done">
            <h2>{{ $ui("Thanks, we got it") }}</h2>
            <p>{{ $ui("The Echo team reads every message.") }}</p>
            <div class="fb-row">
              <button class="fb-btn" @click="reset">{{ $ui("Send another") }}</button>
              <button class="fb-btn fb-btn--ghost" @click="goBack">{{ $ui("Back") }}</button>
            </div>
          </div>

          <form v-else class="fb-card" @submit.prevent="submit">
            <h2>{{ $ui("Tell us what's broken or what you'd like") }}</h2>
            <p class="fb-hint">{{ $ui("This goes to the Echo team only. It is not posted publicly.") }}</p>

            <div class="fb-kinds" role="radiogroup" :aria-label="$ui('Type')">
              <button v-for="k in kinds" :key="k.id" type="button" role="radio" :aria-checked="kind === k.id"
                class="fb-kind" :class="{ active: kind === k.id }" @click="kind = k.id">{{ $ui(k.label) }}</button>
            </div>

            <label class="fb-label" for="fb-message">{{ $ui("Message") }}</label>
            <textarea id="fb-message" v-model="message" class="fb-input" rows="6" maxlength="4000"
              :placeholder="kind === 'bug' ? $ui('What happened, and what did you expect?') : $ui('Your idea or comment')"></textarea>

            <label class="fb-label" for="fb-contact">{{ $ui("Contact (optional)") }}</label>
            <input id="fb-contact" v-model="contact" class="fb-input" maxlength="200" autocomplete="off"
              :placeholder="$ui('Username, email or Discord, if you want a reply')" />

            <p v-if="feedback.error" class="fb-error" role="alert">{{ feedback.error }}</p>

            <button class="fb-btn" type="submit" :disabled="feedback.sending || message.trim().length < 3">
              {{ feedback.sending ? $ui("Sending…") : $ui("Send") }}
            </button>
          </form>
        </div>
      </DesktopPageShell>
    </ion-content>
  </ion-page>
</template>

<script setup lang="ts">
import { ref } from 'vue';
import { useRoute, useRouter } from 'vue-router';
import { IonPage, IonHeader, IonToolbar, IonTitle, IonContent, IonButtons } from '@ionic/vue';
import DesktopPageShell from '../components/DesktopPageShell.vue';
import { useFeedbackStore } from '../stores/feedbackStore';
import type { FeedbackKind } from '../services/feedbackService';

const router = useRouter();
const route = useRoute();
const feedback = useFeedbackStore();

const kinds: Array<{ id: FeedbackKind; label: string }> = [
  { id: 'bug', label: 'Bug' },
  { id: 'idea', label: 'Idea' },
  { id: 'other', label: 'Other' },
];
const kind = ref<FeedbackKind>('bug');
const message = ref('');
const contact = ref('');
const sent = ref(false);

// The kind of page the user came from, so a bug report says where it happened. Only the
// route pattern is sent: real URLs can hold invite keys, receipt codes and who someone chats with.
const fromPath = typeof route.query.from === 'string' && route.query.from.startsWith('/')
  ? router.resolve(route.query.from).matched.at(-1)?.path ?? ''
  : '';

async function submit() {
  const ok = await feedback.send({ kind: kind.value, message: message.value, contact: contact.value, path: fromPath });
  if (ok) sent.value = true;
}
function reset() { message.value = ''; sent.value = false; }
function goBack() { if (window.history.length > 1) router.back(); else void router.push('/home'); }
</script>

<style scoped>
.back-btn {
  display: flex; align-items: center; justify-content: center;
  width: 36px; height: 36px; background: none; border: none;
  border-radius: 50%; color: var(--app-text-muted); cursor: pointer; margin-left: 4px;
}
.back-btn svg { width: 22px; height: 22px; }
.fb-body { max-width: 640px; margin: 0 auto; padding: 16px; }
.fb-card {
  display: flex; flex-direction: column; gap: 10px; padding: 18px;
  border-radius: 14px; background: var(--app-bg-elevated); border: 1px solid var(--app-border);
}
.fb-card h2 { margin: 0; font-size: 18px; font-weight: 700; color: var(--app-text); }
.fb-card p { margin: 0; color: var(--app-text-muted); font-size: 14px; }
.fb-kinds { display: flex; gap: 8px; margin: 6px 0 2px; }
.fb-kind {
  flex: 1; height: 36px; border-radius: 10px; border: 1px solid var(--app-border); background: none;
  color: var(--app-text-muted); font: inherit; font-size: 14px; font-weight: 600; cursor: pointer;
}
.fb-kind.active { border-color: var(--app-accent); color: var(--app-accent); background: rgba(var(--app-accent-rgb), 0.1); }
.fb-label { font-size: 13px; font-weight: 600; color: var(--app-text); margin-top: 4px; }
.fb-input {
  width: 100%; box-sizing: border-box; padding: 10px 12px; border-radius: 10px; resize: vertical;
  border: 1px solid var(--app-border); background: rgba(255, 255, 255, 0.03); color: var(--app-text); font: inherit; font-size: 15px;
}
.fb-input:focus { outline: none; border-color: rgba(var(--app-accent-rgb), 0.6); }
.fb-error { color: #f87171 !important; }
.fb-row { display: flex; gap: 8px; margin-top: 6px; }
.fb-btn {
  height: 42px; padding: 0 18px; border: none; border-radius: 10px; cursor: pointer; margin-top: 6px;
  background: var(--app-accent); color: var(--app-on-accent); font: inherit; font-size: 15px; font-weight: 700;
}
.fb-btn:disabled { opacity: 0.5; cursor: default; }
.fb-btn--ghost { background: none; color: var(--app-text); border: 1px solid var(--app-border); }
</style>
