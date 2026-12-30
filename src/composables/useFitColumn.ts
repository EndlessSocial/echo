import { onBeforeUnmount, onMounted, type Ref } from 'vue';

const GAP = 16;

/**
 * Side column that never scrolls: it stays pinned and always fits the screen.
 * When it is too tall, `data-fit` gains steps ("1", "1 2", "1 2 3"…) until the
 * content fits; the component's CSS tightens spacing first and drops rows last.
 * `--fit-gap` (px) on the column sets the space to keep below it.
 */
export function useFitColumn(el: Ref<HTMLElement | null>, steps: number): void {
  let observer: ResizeObserver | undefined;
  let content: MutationObserver | undefined;
  let frame = 0;
  let scrollEl: HTMLElement | undefined;

  function fit() {
    const node = el.value;
    const column = node?.parentElement;
    if (!node || !column || !node.offsetHeight) return; // page is cached and hidden
    const scroller = scrollEl ?? document.documentElement;
    const top = scrollEl
      ? column.getBoundingClientRect().top - scroller.getBoundingClientRect().top + scroller.scrollTop
      : column.getBoundingClientRect().top + scroller.scrollTop;
    const gap = parseFloat(getComputedStyle(node).getPropertyValue('--fit-gap')) || GAP;
    const available = Math.floor(scroller.clientHeight - top - gap);

    // Measure the natural height, without the fill-the-column limits.
    node.style.minHeight = '0';
    node.style.maxHeight = 'none';
    node.dataset.fit = '';
    for (let step = 1; step <= steps && node.offsetHeight > available; step++) {
      node.dataset.fit = `${node.dataset.fit} ${step}`.trim();
    }
    node.style.minHeight = '';
    node.style.maxHeight = '';
    node.style.top = `${top}px`; // same as its resting place, so it never moves
    node.style.setProperty('--fit-height', `${Math.max(0, available)}px`);
  }

  const schedule = () => { cancelAnimationFrame(frame); frame = requestAnimationFrame(fit); };

  onMounted(async () => {
    const node = el.value;
    if (!node || typeof ResizeObserver === 'undefined') return;
    const host = node.closest('ion-content') as (HTMLElement & { getScrollElement?: () => Promise<HTMLElement> }) | null;
    observer = new ResizeObserver(schedule);
    observer.observe(node);
    // The capped height hides later growth from the ResizeObserver, so watch rows arriving too.
    content = new MutationObserver(schedule);
    content.observe(node, { childList: true, subtree: true });
    observer.observe(host ?? document.documentElement);
    if (host) {
      await customElements.whenDefined('ion-content');
      scrollEl = await host.getScrollElement?.();
      schedule();
    }
  });

  onBeforeUnmount(() => { observer?.disconnect(); content?.disconnect(); cancelAnimationFrame(frame); });
}
