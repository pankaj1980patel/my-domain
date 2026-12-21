import { render } from "solid-js/web";
import { getCurrentWindow } from "@tauri-apps/api/window";
import "@fontsource-variable/inter"; // Inter, bundled (OFL: public/licenses/Inter-OFL.txt)
import "./styles/tokens.css";
import "./styles/app.css";
import "./styles/device.css";
import { initLanguage } from "./i18n";
import { followThemeChanges, initTheme } from "./lib/theme";
import { installTooltips } from "./lib/tooltips";
import { installBusyButtons } from "./lib/busyButtons";

initTheme();
// A spinner on any button while what it asked for runs.
installBusyButtons();

// No web-page menu (Reload, Inspect Element...) on a right-click: the app
// is not a web page. Kept where it helps: in a text box, and on selected
// text (Copy, Look Up...). A part of the app with its own right-click
// (file rows, the screen view) handles it first.
document.addEventListener("contextmenu", (e) => {
  if (e.defaultPrevented) return;
  const el = e.target as HTMLElement | null;
  const editable = !!el?.closest("input, textarea, [contenteditable=''], [contenteditable='true']");
  const selected = (window.getSelection()?.toString() ?? "").trim() !== "";
  if (!editable && !selected) e.preventDefault();
});

// The same bundle draws the menu-bar icon's quick panel in its own window
// (quick_panel.rs), told apart by the window's label.
const label = getCurrentWindow().label;
const panel = label === "quick-panel";
// ... and the bar shown while another computer controls this one (kvm.rs).
const kvmBar = label === "kvm-overlay";
if (kvmBar) {
  document.documentElement.classList.add("kvm-window");
  followThemeChanges();
}
if (panel) {
  document.documentElement.classList.add("qp-window");
  followThemeChanges();
}

// Each window loads only its own screen, and the language catalogue is in
// before any module that builds strings at load time is evaluated.
(async () => {
  await initLanguage();
  const Root = kvmBar
    ? (await import("./screens/KvmOverlay")).default
    : panel
      ? (await import("./screens/QuickPanel")).default
      : (await import("./App")).default;
  installTooltips();
  render(() => <Root />, document.getElementById("root")!);
  // Mock screenshots (?audit=1): list icon-only controls with no name
  // (no text, aria-label or title), for the tooltip check.
  if (import.meta.env.MODE === "mock" && new URLSearchParams(location.search).has("audit")) {
    setTimeout(() => {
      const bad = [...document.querySelectorAll('button, a[href], [role="button"], [role="tab"]')]
        .filter((el) => !(el.textContent ?? "").trim() && !el.getAttribute("aria-label") && !el.getAttribute("title") && !el.getAttribute("aria-labelledby"))
        .map((el) => `${el.tagName.toLowerCase()}.${(el.getAttribute("class") ?? "").replace(/ /g, ".")} <- ${(el.parentElement?.getAttribute("class") ?? "").split(" ")[0]} ${el.innerHTML.match(/lucide-([a-z0-9-]+)/)?.[1] ?? ""}`);
      const pre = document.createElement("pre");
      pre.id = "md-audit";
      pre.textContent = JSON.stringify(bad);
      document.body.appendChild(pre);
    }, 3000);
  }
})();
