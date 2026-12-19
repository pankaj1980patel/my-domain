// Themes: two, dark (the brand's cosmic look) and light. The
// colours live in styles/tokens.css under <html data-theme="...">; this file
// only picks one and remembers it (localStorage, like a cookie that never
// leaves the machine).
//
//   import { theme, setTheme, THEMES } from "../lib/theme";
//   setTheme("light");        // switch now and on every later launch
//   theme();                  // the current id (a Solid signal, reactive)

import { createSignal } from "solid-js";

/** "cosmic-blue" is Dark (the id stays: tokens.css and saved choices use it). */
export type ThemeId = "cosmic-blue" | "light";

export type ThemeInfo = {
  id: ThemeId;
  /** Swatches for a picker: background, surface, primary, accent. */
  swatch: [string, string, string, string];
  /** Browser/OS chrome colour (the <meta name="theme-color">). */
  chrome: string;
};

/** Dark first: it is the brand default. */
export const THEMES: ThemeInfo[] = [
  { id: "cosmic-blue", swatch: ["#050b18", "#0b1630", "#1455d9", "#22c7f2"], chrome: "#050b18" },
  { id: "light", swatch: ["#f4f8ff", "#ffffff", "#1769e8", "#38bdf8"], chrome: "#f4f8ff" },
];

export const DEFAULT_THEME: ThemeId = "cosmic-blue";
const STORAGE_KEY = "md.theme";

function isTheme(v: unknown): v is ThemeId {
  return THEMES.some((t) => t.id === v);
}

function saved(): ThemeId {
  try {
    const v = localStorage.getItem(STORAGE_KEY);
    // The retired dark palettes (aurora, ocean, midnight) become Dark.
    return isTheme(v) ? v : DEFAULT_THEME;
  } catch {
    return DEFAULT_THEME;
  }
}

const [current, setCurrent] = createSignal<ThemeId>(saved());

/** The active theme id. */
export const theme = current;

function apply(id: ThemeId) {
  const root = document.documentElement;
  root.dataset.theme = id;
  let meta = document.querySelector<HTMLMetaElement>('meta[name="theme-color"]');
  if (!meta) {
    meta = document.createElement("meta");
    meta.name = "theme-color";
    document.head.appendChild(meta);
  }
  meta.content = THEMES.find((t) => t.id === id)!.chrome;
}

/** Switch theme now and remember it for the next launch. */
export function setTheme(id: ThemeId) {
  if (!isTheme(id)) return;
  setCurrent(id);
  apply(id);
  try {
    localStorage.setItem(STORAGE_KEY, id);
  } catch {
    // Storage unavailable: the theme still applies for this session.
  }
}

/** Dark ⇄ Light (the button by the bell). */
export function toggleTheme() {
  setTheme(current() === "light" ? "cosmic-blue" : "light");
}

/** Apply the saved theme. Call once before the first render (index.tsx). */
export function initTheme() {
  apply(current());
}

/** Another window (the quick panel follows the main one) picked a theme:
 *  apply it here too. */
export function followThemeChanges() {
  window.addEventListener("storage", (e) => {
    if (e.key === STORAGE_KEY && isTheme(e.newValue)) {
      setCurrent(e.newValue);
      apply(e.newValue);
    }
  });
}
