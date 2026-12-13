<template>
  <ion-page>
    <ion-header>
      <ion-toolbar>
        <ion-buttons slot="start">
          <button class="back-btn" :aria-label="$ui('Back')" @click="goBack">
            <svg viewBox="0 0 24 24" fill="none"><path d="M15 18l-6-6 6-6" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"/></svg>
          </button>
        </ion-buttons>
        <ion-title>{{ content.eyebrow }}</ion-title>
      </ion-toolbar>
    </ion-header>

    <ion-content>
      <DesktopPageShell>
        <article class="info-body">
          <header class="info-hero">
            <p class="info-eyebrow">{{ content.eyebrow }}</p>
            <h1>{{ content.title }}</h1>
            <p class="info-lead">{{ content.lead }}</p>
          </header>

          <section v-for="(s, i) in content.sections" :key="i" class="info-section">
            <h2>{{ s.heading }}</h2>
            <p v-for="(p, j) in s.body" :key="j">{{ p }}</p>
          </section>

          <nav class="info-links" :aria-label="$ui('More about Echo')">
            <router-link v-for="l in otherLinks" :key="l.to" :to="l.to">{{ l.label }}</router-link>
          </nav>
          <button class="info-cta" @click="router.push('/home')">{{ $ui("Open Echo") }}</button>
        </article>
      </DesktopPageShell>
    </ion-content>
  </ion-page>
</template>

<script setup lang="ts">
/**
 * Static information pages (/pricing, /solutions, /platform, /faq, /compare).
 * Plain copy only: no store, service or peer access, so they render immediately
 * (App.vue skips the boot loader for routes with meta.static).
 */
import { computed } from 'vue';
import { useRouter } from 'vue-router';
import { IonPage, IonHeader, IonToolbar, IonTitle, IonContent, IonButtons } from '@ionic/vue';
import DesktopPageShell from '../components/DesktopPageShell.vue';
import { ui } from '../i18n';

type InfoPageKey = 'pricing' | 'solutions' | 'platform' | 'faq' | 'compare';
interface Section { heading: string; body: string[] }
interface PageContent { eyebrow: string; title: string; lead: string; sections: Section[] }

const props = defineProps<{ page: InfoPageKey }>();
const router = useRouter();

function goBack() {
  if (window.history.length > 1) router.back();
  else void router.push('/home');
}

const pages = computed<Record<InfoPageKey, PageContent>>(() => ({
  pricing: {
    eyebrow: ui('Pricing'),
    title: ui('Echo is free'),
    lead: ui('No plans, no tiers, no paywall. Every feature is available to everyone.'),
    sections: [
      { heading: ui('What you pay'), body: [ui('Nothing. Making an account, creating communities, running polls, posting, commenting and messaging all cost nothing. There is no paid tier, no trial period and no card to enter.')] },
      { heading: ui("What you don't get"), body: [
        ui('No subscriptions or paid features: there is no payment code in the app.'),
        ui('No ads in the app.'),
        ui('No selling your data: there is no central database of your posts and votes to sell.'),
      ] },
      { heading: ui('Want to help keep it running?'), body: [ui('Echo runs on relays that anyone can operate. The relay kit is open source and free to run on a home server, a Raspberry Pi or a VPS. Any hosting costs are between you and your provider.')] },
    ],
  },
  solutions: {
    eyebrow: ui('Solutions'),
    title: ui('What you can do with Echo'),
    lead: ui('Polls, discussion and private groups, without handing your community to a single company.'),
    sections: [
      { heading: ui('Run a poll people can trust'), body: [ui('Each vote is signed on the voter\'s device and comes with a receipt they can check in the Chain Explorer. You can require an invite code or a Google or Microsoft sign-in, set an end date and hide results until people vote.')] },
      { heading: ui("Start a community that can't be switched off"), body: [ui('Posts, polls and threaded comments are copied to members\' devices and to relays, so the discussion does not depend on one server staying online.')] },
      { heading: ui('Keep a group private'), body: [ui('Private communities are encrypted in the browser before anything is sent. Relays only carry scrambled data.')] },
      { heading: ui('Run your own infrastructure'), body: [ui('Groups that want full control can run their own relay and point the app at it in Settings.')] },
      { heading: ui('Honest limits'), body: [ui('Anti-fraud checks make duplicate voting expensive, not impossible. Echo is not a fit for elections that need guaranteed one person, one vote.')] },
    ],
  },
  platform: {
    eyebrow: ui('Platform'),
    title: ui('How Echo works'),
    lead: ui('Polls, posts and communities are stored by the people using them, not by one company.'),
    sections: [
      { heading: ui('Your device'), body: [ui('When you join, Echo creates a key pair on your device. Every vote, post and comment is signed with it. Votes also go into a hash-linked log on your device, so changing an old entry visibly breaks the chain.')] },
      { heading: ui('A shared copy'), body: [ui('Content is stored with GunDB, a peer-to-peer database. Each connected device and relay keeps a copy and passes changes on, so there is no single database to switch off.')] },
      { heading: ui("What a relay can and can't do"), body: [ui('A relay passes data along and keeps a copy. It can be slow, go offline or refuse to carry something. It cannot write a post in your name or change your vote, because it does not have your key and the app checks signatures.')] },
      { heading: ui('Your feed'), body: [ui('Feed ranking runs on your device. By default it mixes engagement (votes, likes, comments, views) with freshness. You can switch to newest first at any time.')] },
    ],
  },
  faq: {
    eyebrow: ui('FAQ'),
    title: ui('Frequently asked questions'),
    lead: ui('Data ownership, moderation, relays and cost.'),
    sections: [
      { heading: ui('Who owns my data?'), body: [ui('You hold the key. Your account is a key pair created on your own device, and everything you post or vote is signed with it. Content is saved on your device first, then copied to relays and other people\'s devices. No single company holds the only copy.')] },
      { heading: ui('How does moderation work?'), body: [ui('Community moderators set the rules for their community and can remove posts and polls in it. Relay operators decide what their relay stores and serves. Members can report, mute and block. Because copies can exist elsewhere, removing something from one relay does not guarantee it disappears everywhere.')] },
      { heading: ui('How do relays work?'), body: [ui('A relay is a small server that keeps a copy of public content and passes new activity between devices. Anyone can run one and add it in Settings. If a relay goes down, the app keeps working with what is on your device and syncs again when a relay is reachable.')] },
      { heading: ui('Is it free?'), body: [ui('Yes. There are no plans, tiers, paid features or ads in the app.')] },
    ],
  },
  compare: {
    eyebrow: ui('Compare'),
    title: ui('Echo compared with centralized tools'),
    lead: ui('This compares Echo with general categories of tools (hosted poll services, company-run forums and group apps), not with specific products.'),
    sections: [
      { heading: ui('Who holds the data'), body: [ui('Centralized: one company stores everything on its servers and can change, remove or lose it. Echo: your device signs what you write, and copies spread across relays and other devices.')] },
      { heading: ui('Votes'), body: [ui('Centralized: you trust the provider\'s count. Echo: each vote is signed and you get a receipt you can check yourself.')] },
      { heading: ui('Accounts'), body: [ui('Centralized: usually an email or phone number. Echo: a key created on your device; no email or phone number needed.')] },
      { heading: ui('Trade-offs'), body: [ui('Centralized tools are often more convenient: one support desk, instant global search and easy account recovery. On Echo, a lost key cannot be recovered by anyone, sync can take a moment, and removing content from one relay does not remove every copy.')] },
    ],
  },
}));

const content = computed(() => pages.value[props.page]);

const otherLinks = computed(() => ([
  { to: '/platform', key: 'platform', label: ui('How it works') },
  { to: '/solutions', key: 'solutions', label: ui('Solutions') },
  { to: '/pricing', key: 'pricing', label: ui('Pricing') },
  { to: '/faq', key: 'faq', label: ui('FAQ') },
  { to: '/compare', key: 'compare', label: ui('Compare') },
]).filter(l => l.key !== props.page));
</script>

<style scoped>
.info-body { max-width: 720px; margin: 0 auto; padding: 24px 18px 64px; line-height: 1.6; }
.info-hero { margin-bottom: 24px; }
.info-eyebrow { text-transform: uppercase; letter-spacing: .08em; font-size: 12px; opacity: .7; margin: 0 0 6px; }
.info-hero h1 { font-size: 28px; margin: 0 0 10px; }
.info-lead { font-size: 17px; opacity: .85; margin: 0; }
.info-section { margin: 22px 0; }
.info-section h2 { font-size: 18px; margin: 0 0 6px; }
.info-section p { margin: 0 0 8px; opacity: .9; }
.info-links { display: flex; flex-wrap: wrap; gap: 14px; margin: 32px 0 18px; }
.info-links a { color: var(--ion-color-primary, #4ade80); text-decoration: none; }
.info-cta { padding: 10px 18px; border-radius: 10px; border: none; background: var(--ion-color-primary, #22c55e); color: #fff; font-weight: 600; cursor: pointer; }
.back-btn { background: none; border: none; color: inherit; padding: 6px; cursor: pointer; }
.back-btn svg { width: 22px; height: 22px; }
</style>
