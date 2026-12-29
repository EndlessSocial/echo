import { onBeforeUnmount, onMounted, type Ref } from 'vue';

const GAP = 16;

/**
 * Sticky column that may be taller than the screen: a negative `top` lets it
 * scroll with the page until its bottom shows, then pins it. No inner scrollbar.
 */
export function useTallSticky(el: Ref<HTMLElement | null>): void {
  let observer: ResizeObserver | undefined;

  onMounted(() => {
    const node = el.value;
    if (!node || typeof ResizeObserver === 'undefined') return;
    const scroller = node.closest<HTMLElement>('ion-content') ?? document.documentElement;
    observer = new ResizeObserver(() => {
      if (!node.offsetHeight) return; // page is cached and hidden
      node.style.top = `${Math.min(GAP, scroller.clientHeight - node.offsetHeight - GAP)}px`;
    });
    observer.observe(node);
    observer.observe(scroller);
  });

  onBeforeUnmount(() => observer?.disconnect());
}
