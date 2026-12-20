// Theme picker: Dark or Light, as a two-segment control. Self-contained, so
// any screen can drop it in: <ThemePicker />. Choosing switches at once and
// is remembered (lib/theme.ts).
//
// A radio group for the keyboard too: Tab reaches the chosen theme only, and
// the arrow keys move between the two, choosing as they go.

import { For } from "solid-js";
import { setTheme, theme, THEMES } from "../lib/theme";
import { t, type Key } from "../i18n";
import { Icon } from "./Icon";

export function ThemePicker() {
  let group: HTMLDivElement | undefined;
  const onKeyDown = (e: KeyboardEvent) => {
    if (!["ArrowRight", "ArrowDown", "ArrowLeft", "ArrowUp", "Home", "End"].includes(e.key)) return;
    e.preventDefault();
    const n = THEMES.length;
    const i = THEMES.findIndex((th) => th.id === theme());
    const next = e.key === "Home" ? 0 : e.key === "End" ? n - 1 : (i + (e.key === "ArrowRight" || e.key === "ArrowDown" ? 1 : -1) + n) % n;
    setTheme(THEMES[next].id);
    group?.querySelectorAll<HTMLButtonElement>('[role="radio"]')[next]?.focus();
  };
  return (
    <div class="segmented" role="radiogroup" aria-label={t("settings.appearance")} ref={group} onKeyDown={onKeyDown}>
      <For each={THEMES}>
        {(th) => (
          <button
            type="button"
            role="radio"
            aria-checked={theme() === th.id}
            tabIndex={theme() === th.id ? 0 : -1}
            class="segmented-option"
            classList={{ selected: theme() === th.id }}
            onClick={() => setTheme(th.id)}
          >
            <Icon name={th.id === "light" ? "sun" : "moon"} size={18} />
            {t(`theme.${th.id}` as Key)}
          </button>
        )}
      </For>
    </div>
  );
}
