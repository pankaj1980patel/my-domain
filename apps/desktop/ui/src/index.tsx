import { render } from "solid-js/web";
import { getCurrentWindow } from "@tauri-apps/api/window";
import "@fontsource-variable/inter"; // Inter, bundled (OFL: public/licenses/Inter-OFL.txt)
import "./styles/tokens.css";
import "./styles/app.css";
import { initLanguage } from "./i18n";
import { followThemeChanges, initTheme } from "./lib/theme";
import { installTooltips } from "./lib/tooltips";

initTheme();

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
})();
