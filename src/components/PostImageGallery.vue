<template>
  <div class="pig" role="group" aria-roledescription="carousel" :aria-label="$ui('Carousel')" @click.stop>
    <div class="pig-head">
      <span class="pig-title">
        <ion-icon :icon="imagesOutline" aria-hidden="true"></ion-icon>
        {{ $ui("Carousel") }}
      </span>
      <span class="pig-count" aria-live="polite">{{ active + 1 }} / {{ list.length }}</span>
      <button type="button" class="pig-expand" :aria-label="$ui('Expand image')" @click="openAt(active)">
        <ion-icon :icon="expandOutline" aria-hidden="true"></ion-icon>
      </button>
    </div>

    <div
      class="pig-stage"
      tabindex="0"
      @keydown.left.prevent="step(-1)"
      @keydown.right.prevent="step(1)"
      @touchstart.passive="onTouchStart"
      @touchend.passive="onTouchEnd"
      @click="openAt(active)"
    >
      <img
        v-if="srcs[active]"
        :src="srcs[active]!"
        :alt="`${alt} (${active + 1}/${list.length})`"
        class="pig-img"
        loading="lazy"
      />
      <div v-else class="pig-skeleton" :class="{ 'pig-skeleton--failed': failed[active] }">
        <span v-if="failed[active]" class="pig-retry">{{ $ui("Tap to retry") }}</span>
      </div>
    </div>

    <div ref="stripEl" class="pig-thumbs">
      <button
        v-for="(cid, i) in list"
        :key="cid"
        type="button"
        class="pig-thumb"
        :class="{ 'pig-thumb--active': i === active }"
        :aria-label="`${i + 1} / ${list.length}`"
        :aria-current="i === active"
        @click="select(i)"
      >
        <img v-if="srcs[i]" :src="srcs[i]!" alt="" loading="lazy" />
        <span v-else class="pig-skeleton" :class="{ 'pig-skeleton--failed': failed[i] }"></span>
      </button>
    </div>

    <ImageLightbox :open="lbOpen" :srcs="lbSrcs" :start="lbStart" :alt="alt" @close="lbOpen = false" />
  </div>
</template>

<script setup lang="ts">
import { computed, nextTick, ref, watch } from 'vue';
import { IonIcon } from '@ionic/vue';
import { expandOutline, imagesOutline } from 'ionicons/icons';
import ImageLightbox from './ImageLightbox.vue';
import { MAX_POST_IMAGES } from '../services/postService';

const props = defineProps<{
  /** Ordered image cids; the first one may be pre-resolved via `primarySrc`. */
  cids: string[];
  /** Already-available src (thumbnail) for cids[0], avoids a Gun round-trip. */
  primarySrc?: string;
  alt?: string;
  /** Detail view: prefer full resolution. Feed view: synced previews only. */
  full?: boolean;
}>();

// The list comes from another peer: dedupe and cap it so a crafted post can't
// trigger unbounded reads and DOM nodes.
const list = computed(() => [...new Set(props.cids)].slice(0, MAX_POST_IMAGES));

const active = ref(0);
const srcs = ref<(string | null)[]>([]);
const failed = ref<boolean[]>([]);
const stripEl = ref<HTMLElement | null>(null);

const lbOpen = ref(false);
const lbStart = ref(0);
// Only images that have loaded; map the current slide onto its slot in that list.
const lbSrcs = computed(() => srcs.value.filter((s): s is string => !!s));
function openAt(i: number) {
  if (!srcs.value[i]) {
    if (failed.value[i]) void fetchTile(list.value[i], i, generation);
    return;
  }
  lbStart.value = srcs.value.slice(0, i).filter(Boolean).length;
  lbOpen.value = true;
}

function select(i: number) {
  active.value = i;
  if (failed.value[i]) void fetchTile(list.value[i], i, generation);
  // Scroll only the strip: scrollIntoView would also move the feed.
  void nextTick(() => {
    const strip = stripEl.value;
    const thumb = strip?.children[i] as HTMLElement | undefined;
    if (strip && thumb) {
      strip.scrollTo({ left: thumb.offsetLeft - (strip.clientWidth - thumb.offsetWidth) / 2, behavior: 'smooth' });
    }
  });
}

function step(delta: number) {
  const n = list.value.length;
  if (n) select((active.value + delta + n) % n);
}

const SWIPE_MIN_PX = 40;
let touchX = 0;
let touchY = 0;
function onTouchStart(e: TouchEvent) {
  touchX = e.changedTouches[0].clientX;
  touchY = e.changedTouches[0].clientY;
}
function onTouchEnd(e: TouchEvent) {
  const dx = e.changedTouches[0].clientX - touchX;
  const dy = e.changedTouches[0].clientY - touchY;
  if (Math.abs(dx) >= SWIPE_MIN_PX && Math.abs(dx) > Math.abs(dy)) step(dx < 0 ? 1 : -1);
}

// A single Gun read often misses on first load (the node hasn't synced yet), so retry with
// growing gaps before giving up; a failed slide can then be tapped to try again.
const RETRY_GAPS_MS = [0, 2000, 5000, 10000];
let generation = 0;

async function fetchTile(cid: string, i: number, gen: number) {
  const { IPFSService } = await import('../services/ipfsService');
  failed.value[i] = false;
  for (const gap of RETRY_GAPS_MS) {
    if (gap) await new Promise(r => setTimeout(r, gap));
    if (gen !== generation || list.value[i] !== cid || srcs.value[i]) return;
    try {
      // Detail view wants full-res (local IndexedDB first); feed only needs the synced thumbnail.
      const data = props.full
        ? await IPFSService.downloadImage(cid)
        : (i === 0 && props.primarySrc) || await IPFSService.getThumbnail(cid);
      if (data) { if (gen === generation && list.value[i] === cid) srcs.value[i] = data; return; }
    } catch { /* try again */ }
  }
  if (gen === generation) failed.value[i] = true;
}

function load() {
  const cids = list.value;
  generation++;
  active.value = 0;
  srcs.value = cids.map((_, i) => (i === 0 && props.primarySrc ? props.primarySrc : null));
  failed.value = cids.map(() => false);
  cids.forEach((cid, i) => { if (!srcs.value[i]) void fetchTile(cid, i, generation); });
}

watch(() => [list.value.join(','), props.full], load, { immediate: true });
</script>

<style scoped>
.pig {
  border: 1px solid var(--app-border-strong);
  border-radius: 12px;
  background: var(--app-surface);
  padding: 8px;
}
.pig-head { display: flex; align-items: center; gap: 10px; padding: 0 2px 8px; font-size: 12.5px; color: var(--app-text); }
.pig-title { display: flex; align-items: center; gap: 6px; margin-right: auto; font-weight: 600; }
.pig-count { color: var(--app-text-muted); font-variant-numeric: tabular-nums; }
.pig-expand {
  display: flex; align-items: center; justify-content: center;
  width: 28px; height: 28px; padding: 0; border-radius: 7px; cursor: pointer;
  border: 1px solid var(--app-border-strong); background: transparent; color: var(--app-text); font-size: 15px;
}
.pig-stage {
  aspect-ratio: 4 / 3; border-radius: 8px; overflow: hidden; cursor: zoom-in;
  background: rgba(0, 0, 0, 0.28); touch-action: pan-y;
}
@media (min-width: 640px) { .pig-stage { aspect-ratio: 16 / 9; } }
.pig-img { width: 100%; height: 100%; display: block; object-fit: contain; }
.pig-thumbs {
  /* positioned so thumb.offsetLeft is relative to the strip */
  position: relative;
  display: flex; justify-content: safe center; gap: 8px;
  overflow-x: auto; padding: 8px 2px 2px; scrollbar-width: none;
}
.pig-thumbs::-webkit-scrollbar { display: none; }
.pig-thumb {
  flex: 0 0 auto; width: 64px; height: 44px; padding: 2px; cursor: pointer; overflow: hidden;
  border: 1.5px solid var(--app-border-strong); border-radius: 8px; background: transparent;
  opacity: 0.7;
}
.pig-thumb--active { border-color: var(--app-accent); opacity: 1; }
@media (min-width: 640px) { .pig-thumb { width: 84px; height: 52px; } }
.pig-thumb img { width: 100%; height: 100%; display: block; object-fit: cover; border-radius: 5px; }
.pig-skeleton { display: block; width: 100%; height: 100%; animation: pig-pulse 1.4s ease-in-out infinite; background: rgba(127, 127, 127, 0.14); }
.pig-skeleton--failed { animation: none; display: flex; align-items: center; justify-content: center; cursor: pointer; }
.pig-retry { font-size: 12.5px; color: var(--app-accent); border: 1px solid var(--app-border-strong); border-radius: 5px; padding: 4px 10px; }
@keyframes pig-pulse { 0%, 100% { opacity: 0.6; } 50% { opacity: 1; } }
</style>
