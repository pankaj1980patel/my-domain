// Pack a two-column grid of cards like a masonry wall: each card spans as
// many 1px rows as it is tall (plus the gap), so a short card doesn't leave
// a hole beside a tall one; the next card moves up under it. Kept up to date
// as cards resize, appear or go (ResizeObserver + MutationObserver).
//
// The grid gets the `masonry` class (styles/app.css: 1px auto rows, no row
// gap, items aligned to their start so they keep their own height).

import { onCleanup } from "solid-js";

export function masonry(grid: HTMLElement) {
  grid.classList.add("masonry");
  const gap = () => parseFloat(getComputedStyle(grid).columnGap) || 0;
  const fit = (el: HTMLElement) => {
    if (el.hidden) return;
    const h = el.getBoundingClientRect().height;
    el.style.gridRowEnd = `span ${Math.max(1, Math.ceil(h + gap()))}`;
  };
  const sizes = new ResizeObserver((entries) => {
    for (const e of entries) fit(e.target as HTMLElement);
  });
  const watch = () => {
    for (const c of Array.from(grid.children)) {
      const el = c as HTMLElement;
      sizes.observe(el);
      fit(el);
    }
  };
  const kids = new MutationObserver(watch);
  kids.observe(grid, { childList: true, attributes: true, subtree: false, attributeFilter: ["hidden"] });
  watch();
  onCleanup(() => {
    sizes.disconnect();
    kids.disconnect();
    grid.classList.remove("masonry");
  });
}
