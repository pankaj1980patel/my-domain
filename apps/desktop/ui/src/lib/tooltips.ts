// Tooltips for icon-only controls, everywhere at once: hover (or keyboard
// focus) on a button or link that shows no text and has an aria-label (and
// no title of its own), and after a moment its name shows in a small label
// under it (above it near the window's bottom). Gone on leaving, a press,
// a key, or a scroll. Install once (`installTooltips`, main.tsx).

const DELAY_MS = 450;
const GAP = 8;
const CONTROL = 'button, a[href], [role="button"], [role="tab"], [role="menuitem"], summary';

let tip: HTMLDivElement | undefined;
let timer: ReturnType<typeof setTimeout> | undefined;
let target: Element | undefined;

// A title of its own: shown in the same label (quick, styled) instead of
// the system's slow one, which is held off meanwhile (put back after).
// (A control named only by its title keeps that name meanwhile.)
let heldTitle: { el: Element; text: string; named: boolean } | undefined;
function holdTitle(el: Element) {
  const text = el.getAttribute("title")?.trim();
  if (!text) return undefined;
  const named = !el.hasAttribute("aria-label") && !(el.textContent ?? "").trim() && el.matches(CONTROL);
  if (named) el.setAttribute("aria-label", text);
  el.removeAttribute("title");
  heldTitle = { el, text, named };
  return text;
}
function giveTitleBack() {
  const h = heldTitle;
  heldTitle = undefined;
  if (!h) return;
  if (!h.el.hasAttribute("title")) h.el.setAttribute("title", h.text);
  if (h.named && h.el.getAttribute("aria-label") === h.text) h.el.removeAttribute("aria-label");
}

/** The control's name, if it is one that needs a tooltip. */
function nameOf(el: Element): string | undefined {
  if (el.closest("[data-no-tip]")) return undefined;
  if (el.hasAttribute("title")) return holdTitle(el);
  // It shows its name already (words hidden by the layout don't count: a
  // narrow window's icon-only tabs, the collapsed sidebar).
  const shown = el instanceof HTMLElement ? el.innerText : el.textContent;
  if ((shown ?? "").trim() !== "") return undefined;
  const label = el.getAttribute("aria-label")?.trim() || (el.textContent ?? "").trim();
  return label || undefined;
}

function hide() {
  giveTitleBack();
  if (timer) clearTimeout(timer);
  timer = undefined;
  target = undefined;
  if (tip) tip.hidden = true;
}

function show(el: Element, text: string) {
  if (!el.isConnected) return;
  if (!tip) {
    tip = document.createElement("div");
    tip.className = "md-tip";
    tip.setAttribute("role", "presentation");
    tip.setAttribute("aria-hidden", "true");
    document.body.appendChild(tip);
  }
  // Inside a full-screen stage (moved onto <body>) or any dialog: on top.
  tip.textContent = text;
  tip.hidden = false;
  const r = el.getBoundingClientRect();
  const t = tip.getBoundingClientRect();
  const below = r.bottom + GAP + t.height <= window.innerHeight;
  const top = below ? r.bottom + GAP : r.top - GAP - t.height;
  const left = Math.max(6, Math.min(window.innerWidth - t.width - 6, r.left + r.width / 2 - t.width / 2));
  tip.style.top = `${Math.round(top)}px`;
  tip.style.left = `${Math.round(left)}px`;
}

// While a tip shows: gone with its control (a toolbar swapped, a dialog
// closed) even when no pointer event says so.
let watch: ReturnType<typeof setInterval> | undefined;
function watchGone() {
  if (watch) return;
  watch = setInterval(() => {
    if (target?.isConnected && tip && !tip.hidden) return;
    if (tip && !tip.hidden && !target?.isConnected) hide();
    if (!target) {
      clearInterval(watch);
      watch = undefined;
    }
  }, 300);
}

function arm(el: Element, now = false) {
  if (el === target) return;
  hide();
  const text = nameOf(el);
  if (!text) return;
  target = el;
  timer = setTimeout(() => {
    show(el, text);
    watchGone();
  }, now ? 0 : DELAY_MS);
}

export function installTooltips() {
  document.addEventListener(
    "pointerover",
    (e) => {
      if ((e as PointerEvent).pointerType === "touch") return;
      const at = e.target as Element | null;
      const el = at?.closest?.(`${CONTROL}, [title]`);
      if (el) arm(el);
      else if (target) hide();
    },
    true,
  );
  document.addEventListener(
    "pointerout",
    (e) => {
      if (!target) return;
      const to = (e as PointerEvent).relatedTarget as Node | null;
      if (!to || !target.contains(to)) hide();
    },
    true,
  );
  // Keyboard focus shows it too (only when focus is visible: not after a click).
  document.addEventListener(
    "focusin",
    (e) => {
      const el = e.target as Element;
      if (el.matches?.(":focus-visible") && el.matches(CONTROL)) arm(el, false);
    },
    true,
  );
  document.addEventListener("focusout", hide, true);
  document.addEventListener("pointerdown", hide, true);
  document.addEventListener("keydown", (e) => e.key !== "Tab" && hide(), true);
  // Scrolling under the control moves it; a list scrolling elsewhere
  // (a log, the picture) doesn't.
  window.addEventListener("scroll", (e) => {
    const box = e.target;
    if (target && (box === document || (box instanceof Node && box.contains(target)))) hide();
  }, true);
  window.addEventListener("blur", hide);
}
