<template>
  <ion-page>
    <ion-header>
      <ion-toolbar>
        <ion-buttons slot="start">
          <button class="back-btn" :aria-label="$ui('Back')" @click="router.back()">
            <svg viewBox="0 0 24 24" fill="none"><path d="M15 18l-6-6 6-6" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"/></svg>
          </button>
        </ion-buttons>
        <ion-title>{{ $ui("Monetization") }}</ion-title>
      </ion-toolbar>
    </ion-header>

    <ion-content>
      <DesktopPageShell>
        <div class="m-body">
          <section class="reach">
            <h2>{{ $ui("Your reach") }}</h2>
            <div class="total">
              <span class="total-num">{{ loading ? '–' : totalViews.toLocaleString() }}</span>
              <span class="total-label">{{ $ui("views across your posts and polls") }}</span>
            </div>
            <div class="track" role="progressbar" :aria-label="$ui('Progress to the view goal')" aria-valuemin="0" :aria-valuemax="VIEW_GOAL" :aria-valuenow="Math.min(totalViews, VIEW_GOAL)">
              <div class="fill" :style="{ width: pct(goals[0]) + '%' }"></div>
            </div>
            <p class="status">
              <template v-if="loading">{{ $ui("Counting your views…") }}</template>
              <template v-else-if="eligible">{{ $ui("You meet every goal. You'll qualify when payouts open.") }}</template>
              <template v-else>{{ Math.max(0, VIEW_GOAL - totalViews).toLocaleString() }} {{ $ui("views to go. Monetization is an upcoming feature; what you build now counts.") }}</template>
            </p>
            <p v-if="partial" class="muted small">{{ $ui("Only your most recent content is counted here.") }}</p>

            <dl class="goals">
              <div v-for="g in goals" :key="g.label" class="goal" :class="{ done: g.value >= g.target }">
                <dt>{{ $ui(g.label) }}</dt>
                <dd>{{ g.value.toLocaleString() }} <span>{{ $ui("of") }} {{ g.target.toLocaleString() }}</span></dd>
              </div>
            </dl>
          </section>

          <section v-if="!loading" class="next">
            <div>
              <h3>{{ $ui(next.title) }}</h3>
              <p class="muted">{{ $ui(next.body) }}</p>
            </div>
            <button class="btn primary" @click="next.run()">{{ $ui(next.action) }}</button>
          </section>

          <section>
            <h3>{{ $ui("What's bringing views") }}</h3>
            <p v-if="loading" class="muted">{{ $ui("Loading…") }}</p>
            <p v-else-if="!items.length" class="muted">{{ $ui("Nothing published yet. Your posts and polls will be ranked here by views.") }}</p>
            <ul v-else class="content">
              <li v-for="i in items.slice(0, 5)" :key="i.id">
                <button class="item" @click="router.push(itemPath(i))">
                  <span class="item-title">{{ i.title }}</span>
                  <span class="item-meta">{{ $ui(i.type === 'poll' ? 'Poll' : 'Post') }}, {{ i.views.toLocaleString() }} {{ $ui("views") }}</span>
                </button>
                <button class="btn" @click="shareItem(i)">{{ copied === i.id ? $ui("Link copied") : $ui("Share") }}</button>
              </li>
            </ul>
          </section>

          <section>
            <h3>{{ $ui("Invite your audience") }}</h3>
            <p class="muted">{{ $ui("People who join through your link count toward your invite goal.") }}</p>
            <div class="invite">
              <input :value="inviteLink" readonly :aria-label="$ui('Your invite link')" @focus="($event.target as HTMLInputElement).select()" />
              <button class="btn primary" @click="copy(inviteLink, 'invite')">{{ copied === 'invite' ? $ui("Link copied") : $ui("Copy link") }}</button>
            </div>
            <div class="share">
              <button class="btn" @click="share(shareText, inviteLink, 'invite')">{{ $ui("Share…") }}</button>
              <a class="btn" :href="`https://twitter.com/intent/tweet?text=${enc(shareText)}`" target="_blank" rel="noopener">X</a>
              <a class="btn" :href="`https://wa.me/?text=${enc(shareText)}`" target="_blank" rel="noopener">WhatsApp</a>
              <a class="btn" :href="`https://t.me/share/url?url=${enc(inviteLink)}`" target="_blank" rel="noopener">Telegram</a>
            </div>
          </section>

          <section>
            <h3>{{ $ui("How you'll earn") }}</h3>
            <dl class="ways">
              <div><dt>{{ $ui("Views") }}</dt><dd>{{ $ui("The main payout, based on the views your posts and polls get.") }}</dd></div>
              <div><dt>{{ $ui("Tips") }}</dt><dd>{{ $ui("One-off support from readers.") }}</dd></div>
              <div><dt>{{ $ui("Memberships") }}</dt><dd>{{ $ui("Monthly access to your private communities.") }}</dd></div>
              <div><dt>{{ $ui("Referrals") }}</dt><dd>{{ $ui("A bonus for active members you bring to Echo.") }}</dd></div>
            </dl>
            <p class="muted small"><strong>{{ $ui("Upcoming feature.") }}</strong> {{ $ui("Creator monetization is not finalized yet and nothing pays out today. Goals, rates, payment providers and regions may still change, but it is actively being built and is coming soon.") }}</p>
          </section>
        </div>
      </DesktopPageShell>
    </ion-content>
  </ion-page>
</template>

<script setup lang="ts">
import { ref, computed } from 'vue';
import { useRouter } from 'vue-router';
import { IonPage, IonHeader, IonToolbar, IonTitle, IonContent, IonButtons, onIonViewWillEnter } from '@ionic/vue';
import DesktopPageShell from '../components/DesktopPageShell.vue';
import { useUserStore } from '../stores/userStore';
import type { CreatorItem } from '../services/creatorStatsService';

interface Goal { label: string; value: number; target: number }

// Placeholder thresholds, mostly views-based. Not final.
const VIEW_GOAL = 100000;
const INVITE_GOAL = 5;

const router = useRouter();
const userStore = useUserStore();
const copied = ref('');
const loading = ref(true);
const items = ref<CreatorItem[]>([]);
const partial = ref(false);

const invites = computed(() => userStore.referralCount);
const totalViews = computed(() => items.value.reduce((sum, i) => sum + i.views, 0));

onIonViewWillEnter(async () => {
  try {
    if (!userStore.currentUser) await userStore.loadCurrentUser();
    void userStore.loadReferralCount();
    const content = await userStore.loadCreatorContent();
    items.value = content.items;
    partial.value = content.partial;
  } catch { /* offline: keep what we have */ }
  finally { loading.value = false; }
});

const goals = computed<Goal[]>(() => [
  { label: 'Views', value: totalViews.value, target: VIEW_GOAL },
  { label: 'Invited members', value: invites.value, target: INVITE_GOAL },
]);
const pct = (g: Goal) => Math.max(0, Math.min(100, (g.value / g.target) * 100));
const eligible = computed(() => goals.value.every(g => g.value >= g.target));

// The single most useful thing to do now.
const next = computed(() => {
  if (!items.value.length) {
    return { title: 'Publish your first poll', body: 'A question people want to answer is the quickest way to get views.', action: 'Create a poll', run: () => { void router.push('/create-poll'); } };
  }
  if (invites.value < INVITE_GOAL) {
    const top = items.value[0];
    return { title: 'Share your best performer', body: 'The link carries your invite code, so it can bring both views and new members.', action: 'Share it', run: () => { void shareItem(top); } };
  }
  return { title: 'Keep the views coming', body: 'Ask your audience something new.', action: 'Create a poll', run: () => { void router.push('/create-poll'); } };
});

function withRef(path: string): string {
  const id = userStore.currentUser?.id;
  return `${window.location.origin}${path}${id ? `?ref=${encodeURIComponent(id)}` : ''}`;
}
const inviteLink = computed(() => withRef('/onboarding'));
const shareText = computed(() => `Join me on Echo, the decentralised polling and discussion platform: ${inviteLink.value}`);
const enc = (s: string) => encodeURIComponent(s);
const itemPath = (i: CreatorItem) => `/${i.type}/${encodeURIComponent(i.id)}`;

async function copy(text: string, key: string) {
  try {
    await navigator.clipboard.writeText(text);
    copied.value = key;
    setTimeout(() => (copied.value = ''), 1800);
  } catch { /* clipboard blocked */ }
}
async function share(text: string, url: string, key: string) {
  if (!navigator.share) return copy(url, key);
  try { await navigator.share({ title: 'Echo', text, url }); } catch { /* cancelled */ }
}
function shareItem(i: CreatorItem) {
  return share(i.title, withRef(itemPath(i)), i.id);
}
</script>

<style scoped>
.back-btn { display:flex;align-items:center;justify-content:center;width:36px;height:36px;background:none;border:none;border-radius:50%;color:var(--app-text-muted);cursor:pointer;margin-left:4px; }
.back-btn svg { width:22px;height:22px; }
.m-body { max-width:680px;margin:0 auto;padding:8px 16px 72px; }
section { padding:28px 0;border-bottom:1px solid rgba(var(--app-ink-rgb),0.2); }
section:last-child { border-bottom:none; }
h2,h3 { color:var(--app-text);font-weight:700; }
h2 { font-size:15px;margin:0 0 8px; }
h3 { font-size:17px;margin:0 0 6px; }
.muted { font-size:14px;line-height:1.55;color:var(--app-text-muted);margin:0; }
.small { font-size:12px;margin-top:12px; }

.total { display:flex;align-items:baseline;flex-wrap:wrap;gap:4px 12px; }
.total-num { font-size:clamp(56px,14vw,88px);font-weight:800;letter-spacing:-0.04em;line-height:1;color:var(--app-text);font-variant-numeric:tabular-nums; }
.total-label { font-size:14px;color:var(--app-text-muted); }
.track { height:10px;margin:18px 0 10px;border-radius:999px;background:rgba(var(--app-ink-rgb),0.18);overflow:hidden; }
.fill { height:100%;background:var(--app-accent);border-radius:999px;transition:width 600ms ease; }
.status { font-size:14px;line-height:1.55;color:var(--app-text);margin:0; }
.goals { display:grid;grid-template-columns:repeat(2,1fr);gap:12px;margin:22px 0 0; }
.goal dt { font-size:12px;color:var(--app-text-muted); }
.goal dd { margin:2px 0 0;font-size:20px;font-weight:700;color:var(--app-text);font-variant-numeric:tabular-nums; }
.goal dd span { display:block;font-size:12px;font-weight:500;color:var(--app-text-muted); }
.goal.done dd { color:var(--app-accent); }

.next { display:flex;align-items:center;justify-content:space-between;flex-wrap:wrap;gap:14px; }
.next > div { flex:1 1 260px; }

.content { list-style:none;margin:8px 0 0;padding:0; }
.content li { display:flex;align-items:center;gap:12px;padding:10px 0; }
.content li + li { border-top:1px solid rgba(var(--app-ink-rgb),0.12); }
.item { flex:1;min-width:0;display:flex;flex-direction:column;gap:2px;background:none;border:none;padding:0;text-align:left;cursor:pointer; }
.item-title { font-size:14px;font-weight:600;color:var(--app-text);overflow:hidden;text-overflow:ellipsis;white-space:nowrap; }
.item-meta { font-size:12px;color:var(--app-text-muted); }

.invite { display:flex;gap:8px;margin-top:14px; }
.invite input { flex:1;min-width:0;padding:9px 12px;border-radius:10px;border:1px solid rgba(var(--app-ink-rgb),0.3);background:rgba(var(--app-ink-rgb),0.08);color:var(--app-text);font-size:13px; }
.share { display:flex;flex-wrap:wrap;gap:8px;margin-top:10px; }
.btn { flex:none;display:inline-flex;align-items:center;padding:9px 16px;border-radius:999px;border:1px solid rgba(var(--app-ink-rgb),0.3);background:transparent;color:var(--app-text);font-size:13px;font-weight:600;cursor:pointer;text-decoration:none; }
.btn.primary { background:var(--app-accent);color:var(--app-on-accent);border-color:transparent; }
.btn:focus-visible,.item:focus-visible,.back-btn:focus-visible,input:focus-visible { outline:2px solid var(--app-accent);outline-offset:2px; }

.ways { margin:8px 0 0; }
.ways div { display:grid;grid-template-columns:110px 1fr;gap:12px;padding:7px 0;font-size:14px;line-height:1.5; }
.ways dt { color:var(--app-text);font-weight:600; }
.ways dd { margin:0;color:var(--app-text-muted); }
@media (prefers-reduced-motion: reduce) { .fill { transition:none; } }
</style>
