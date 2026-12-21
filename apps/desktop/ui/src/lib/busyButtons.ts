import { commands } from "../bindings";

// Every button shows that its click worked: a button whose click calls the
// core (a Tauri command) gets a circular spinner until that call ends, so
// nobody wonders whether it took. One place for every button, not code in
// each: the click marks its button for the moment it runs; a command made
// then belongs to it.
//
// A wait that goes past the command (the phone's answer, say) can hold the
// spinner too: `holdBusy(button, promise)`.

/** Shown only past this (a quick action doesn't flash). */
const SHOW_AFTER_MS = 150;
/** Once shown, at least this long (no flicker). */
const MIN_SHOWN_MS = 350;

let clicked: HTMLElement | null = null;
const pending = new WeakMap<HTMLElement, number>();
const shownAt = new WeakMap<HTMLElement, number>();

function begin(el: HTMLElement) {
  const n = (pending.get(el) ?? 0) + 1;
  pending.set(el, n);
  if (n > 1) return;
  setTimeout(() => {
    if ((pending.get(el) ?? 0) > 0 && el.isConnected) {
      el.classList.add("is-busy");
      el.setAttribute("aria-busy", "true");
      shownAt.set(el, performance.now());
    }
  }, SHOW_AFTER_MS);
}

function end(el: HTMLElement) {
  const n = Math.max(0, (pending.get(el) ?? 1) - 1);
  pending.set(el, n);
  if (n > 0) return;
  const since = shownAt.get(el);
  const clear = () => {
    if ((pending.get(el) ?? 0) > 0) return;
    el.classList.remove("is-busy");
    el.removeAttribute("aria-busy");
    shownAt.delete(el);
  };
  if (since === undefined) return clear();
  setTimeout(clear, Math.max(0, MIN_SHOWN_MS - (performance.now() - since)));
}

/** Keep [el]'s spinner while [p] runs (e.g. until the device answers). */
export function holdBusy<T>(el: HTMLElement | null | undefined, p: Promise<T>): Promise<T> {
  if (!el) return p;
  begin(el);
  return p.finally(() => end(el));
}

/** The button a click (or Enter / Space on it) is running for, if any. */
export function clickedButton(): HTMLElement | null {
  return clicked;
}

export function installBusyButtons() {
  // Never in the way of the app starting.
  try {
    wrapCommands();
  } catch (e) {
    console.warn("busy buttons: off", e);
    return;
  }
  // Capture: marked before the button's own handler runs; cleared once
  // this task is done (a handler's first `await`s still count).
  document.addEventListener(
    "click",
    (e) => {
      const b = (e.target as Element | null)?.closest?.("button, [role='button'], [role='menuitem']") as HTMLElement | null;
      if (!b || (b as HTMLButtonElement).disabled) return;
      clicked = b;
      setTimeout(() => {
        if (clicked === b) clicked = null;
      }, 0);
    },
    true,
  );
}

/** Each core command (bindings' `commands`): a call made while a click runs
 *  holds that button's spinner. (Tauri's own `invoke` can't be replaced: it
 *  is read-only.) */
function wrapCommands() {
  const all = commands as unknown as Record<string, unknown>;
  for (const name of Object.keys(all)) {
    const fn = all[name];
    if (typeof fn !== "function") continue;
    all[name] = (...args: unknown[]) => {
      const out = (fn as (...a: unknown[]) => unknown)(...args);
      const el = clicked;
      if (el && out instanceof Promise) holdBusy(el, out).catch(() => {});
      return out;
    };
  }
}
