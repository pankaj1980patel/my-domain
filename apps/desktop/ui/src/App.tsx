// App shell: sign in first, then a sidebar: Devices / Activity / Transfers,
// then Tools (Notes / Timers / Read later / Search), and Settings / Help with
// the health check's pill at the bottom. A device opens its page (in tabs);
// the Developer screen is hidden.

import DeviceArt from "./components/DeviceArt";
import { createEffect, createSignal, lazy, Match, Suspense, on, onCleanup, onMount, Show, Switch } from "solid-js";
import { dismissRing, onOpenDevice, onQuickOpen, peerName, resume, signOut, state } from "./lib/core";
import { listen } from "@tauri-apps/api/event";
import { SignedOutPrompt } from "./components/Account";
import { unlockAudio } from "./lib/ring";
import { niceName } from "./lib/words";
import { setTopbarSlot } from "./lib/topbarSlot";
import { theme, toggleTheme } from "./lib/theme";
import { toast, Toasts } from "./components/ui";
import { ConfirmHost } from "./components/Confirm";
import CommandPalette, { type Place } from "./components/CommandPalette";
import CallOverlay from "./components/CallOverlay";
import { PanelHost, setPanelNav } from "./components/panels";
import SendToPicker from "./components/SendToPicker";
import DropAnywhere from "./components/DropAnywhere";
import UpdateBanner from "./components/UpdateBanner";
import { KeyRotationBanner } from "./components/KeyRotation";
import { DownloadAsk, DownloadOnPicker } from "./components/DownloadOn";
import { initRemoteDownloads } from "./lib/remoteDownload";
import { logoSrc, Wordmark } from "./components/Brand";
import { unreadTotal } from "./lib/msgRead";
import { activityFromOthers } from "./lib/activity";
import SignIn from "./screens/SignIn";
import Home from "./screens/Home";
const Dashboard = lazy(() => import("./screens/Dashboard"));
const Messages = lazy(() => import("./screens/Messages"));
const Automations = lazy(() => import("./screens/Automations"));
const Device = lazy(() => import("./screens/Device"));
const Activity = lazy(() => import("./screens/Activity"));
const Transfers = lazy(() => import("./screens/Transfers"));
const Settings = lazy(() => import("./screens/Settings"));
const Developer = lazy(() => import("./screens/Developer"));
const Help = lazy(() => import("./screens/Help"));
const Search = lazy(() => import("./screens/Search"));
import { revealFound, type Found } from "./lib/search";
import type { NoteRequest } from "./screens/Notes";
const Notes = lazy(() => import("./screens/Notes"));
import NoteReminders from "./components/NoteReminders";
const Timers = lazy(() => import("./screens/Timers"));
import TimerAlarm from "./components/TimerAlarm";
import { timers } from "./lib/timers";
import { notes } from "./lib/notes";
const ReadLater = lazy(() => import("./screens/ReadLater"));
const LinksMap = lazy(() => import("./screens/LinksMap"));
import Health, { type HealthNav } from "./screens/Health";
import Setup from "./screens/Setup";
import { loadSetup, problemCount, watchHealth } from "./lib/health";
import { readLater } from "./lib/readLater";
import { setHelpOpener } from "./help/HelpLink";
import { t, tn, type Key, type PluralKey } from "./i18n";
import { rememberFocus } from "./lib/a11y";
import { commands } from "./bindings";
import { Icon, type IconName, type Tone } from "./components/Icon";
import { openPalette } from "./components/CommandPalette";
import { HotspotAsk } from "./components/HotspotAsk";
import { PrintAsk } from "./components/PrintAsk";
import { PermissionAsk, PermissionNotice } from "./components/PeerPermissions";
import { UnlockDialog } from "./components/PhoneUnlock";
import { FilePreview } from "./components/FilePreview";

/** Open at this part (a device's tab, a Settings section); `at` makes the
 *  same ask again count as new. */
type Ask = { id: string; tile?: string; at: number };

type View =
  | { name: "home"; only?: boolean }
  | { name: "overview" }
  | { name: "messages" }
  | { name: "automations" }
  | { name: "device"; node: string; tab?: Ask }
  | { name: "notes"; request?: NoteRequest }
  | { name: "timers" }
  | { name: "readLater" }
  | { name: "linksMap" }
  | { name: "health" }
  | { name: "setup" }
  | { name: "activity" }
  | { name: "transfers" }
  | { name: "settings"; section?: Ask }
  | { name: "developer" }
  | { name: "help"; topic?: string }
  | { name: "search"; query?: string };

/** The places the sidebar opens with nothing more to say. */
type SimplePlace =
  | "home"
  | "overview"
  | "messages"
  | "automations"
  | "linksMap"
  | "activity"
  | "transfers"
  | "notes"
  | "timers"
  | "readLater"
  | "search"
  | "settings"
  | "health"
  | "help";

const isMac = /mac/i.test(navigator.platform || navigator.userAgent);

export default function App() {
  // null while checking for a saved session, so sign-in doesn't flash.
  const [signedIn, setSignedIn] = createSignal<boolean | null>(null);
  onMount(() => {
    unlockAudio();
    resume().then(setSignedIn, () => setSignedIn(false));
  });
  // The server signed this computer out (password changed, or signed out
  // from another device): ask for the password, now or at the next start.
  const [signedOut, setSignedOut] = createSignal<{ username: string } | null>(null);
  onMount(() => {
    commands
      .signedOutElsewhere()
      .then(async (yes) => yes && setSignedOut({ username: (await commands.getSavedSession()).username }))
      .catch(() => {});
    const off = listen<{ username: string }>("signed-out", (e) => setSignedOut({ username: e.payload.username }));
    onCleanup(() => off.then((f) => f()).catch(() => {}));
  });
  const afterSignInAgain = () => {
    setSignedOut(null);
    if (signedIn()) return;
    resume().then((yes) => (yes ? signedInNow() : setSignedIn(false)), () => setSignedIn(false));
  };
  const [view, setView] = createSignal<View>(import.meta.env.MODE === "mock" ? mockView() : { name: "overview" });
  let main: HTMLElement | undefined;
  // Narrow window (≤1100 px): the sidebar is an icon rail; this opens it as
  // an overlay with the names (any place picked closes it).
  const [railOpen, setRailOpen] = createSignal(false);
  // A wide window can be collapsed to the same icon rail by hand (kept
  // between visits); its toggle then expands it back.
  const narrowQuery = window.matchMedia("(max-width: 1100px)");
  const [narrow, setNarrow] = createSignal(narrowQuery.matches);
  narrowQuery.addEventListener("change", (e) => setNarrow(e.matches));
  const [navCollapsed, setNavCollapsed] = createSignal(localStorage.getItem("nav.collapsed") === "1");
  const collapseNav = (on: boolean) => {
    setNavCollapsed(on);
    localStorage.setItem("nav.collapsed", on ? "1" : "0");
  };
  const handRail = () => navCollapsed() && !narrow();
  // Back: the places visited before, newest last (a page opened again
  // with other details, such as another Settings section, isn't a new step).
  const [backStack, setBackStack] = createSignal<View[]>([]);
  const samePlace = (a: View, b: View) =>
    a.name === b.name && (a as { node?: string }).node === (b as { node?: string }).node;
  const go = (v: View) => {
    setRailOpen(false);
    const now = view();
    // A device page comes back at the tab it was left on (it keeps that).
    const was: View = now.name === "device" ? { name: "device", node: now.node } : now;
    if (!samePlace(now, v)) setBackStack((s) => [...s.slice(-29), was]);
    setView(v);
  };
  const goBack = () => {
    const s = backStack();
    const prev = s[s.length - 1];
    // A device page opened first: Back goes to All devices.
    if (!prev) {
      if (view().name === "device") go({ name: "home" });
      return;
    }
    setBackStack(s.slice(0, -1));
    setRailOpen(false);
    setView(prev);
  };
  onMount(() => {
    // Cmd+[ (Mac) or Alt+Left, and a mouse's Back button.
    const key = (e: KeyboardEvent) => {
      const typing = (e.target as HTMLElement | null)?.closest("input, textarea, [contenteditable], canvas");
      if (typing) return;
      if ((isMac && e.metaKey && e.key === "[") || (e.altKey && e.key === "ArrowLeft")) {
        e.preventDefault();
        goBack();
      }
    };
    const mouse = (e: MouseEvent) => {
      if (e.button !== 3 || (e.target as HTMLElement | null)?.closest("canvas")) return;
      e.preventDefault();
      goBack();
    };
    // A device page moved to another tab: where it was becomes a Back step.
    const step = (e: Event) => {
      const d = (e as CustomEvent<{ node: string; tab: string; tile?: string }>).detail;
      const now = view();
      if (now.name !== "device" || now.node !== d.node) return;
      setBackStack((s) => [...s.slice(-29), { name: "device", node: d.node, tab: { id: d.tab, tile: d.tile, at: Date.now() } }]);
    };
    window.addEventListener("md-device-step", step);
    window.addEventListener("keydown", key);
    window.addEventListener("mouseup", mouse);
    onCleanup(() => {
      window.removeEventListener("md-device-step", step);
      window.removeEventListener("keydown", key);
      window.removeEventListener("mouseup", mouse);
    });
  });
  // A new screen: the window title names it, and focus moves to its content
  // when it was in the sidebar or got lost with the old screen (keyboard and
  // screen reader users land on the new page, not back at the top).
  const titles: Record<View["name"], Key> = {
    home: "nav.allDevices",
    overview: "nav.overview",
    messages: "msg.title",
    automations: "automation.title",
    device: "nav.devices",
    notes: "nav.notes",
    timers: "nav.timers",
    readLater: "nav.readLater",
    linksMap: "map.title",
    health: "health.title",
    setup: "setup.title",
    activity: "nav.activity",
    transfers: "nav.transfers",
    settings: "nav.settings",
    developer: "nav.settings",
    help: "nav.help",
    search: "nav.search",
  };
  createEffect(
    on(
      () => view().name,
      (name) => {
        document.title = `${t(titles[name])} · ${t("app.name")}`;
        const at = document.activeElement;
        if (!at || at === document.body || at.closest(".sidebar") || !at.isConnected) {
          requestAnimationFrame(() => {
            const now = document.activeElement;
            if (!now || now === document.body || now.closest(".sidebar")) main?.focus({ preventScroll: true });
          });
        }
      },
      { defer: true },
    ),
  );
  const skip = (e: MouseEvent) => {
    e.preventDefault();
    main?.focus();
  };
  // The command palette's places; a Settings section scrolls into view once
  // the page is drawn.
  const goPlace = (place: Place, section?: string) => {
    // Help's "section" is a topic.
    if (place === "help") return go({ name: "help", topic: section });
    // Settings opens the section's category and brings it into view itself.
    if (place === "settings") return go({ name: "settings", section: section ? { id: section, at: Date.now() } : undefined });
    go({ name: place });
    if (!section) return;
    requestAnimationFrame(() =>
      requestAnimationFrame(() => document.getElementById(section)?.scrollIntoView({ block: "start" })),
    );
  };
  // A screen deep in the app asks for a Settings section (a tile's "Turn on
  // here" link): window event, so tiles needn't be handed a callback.
  onMount(() => {
    const open = (e: Event) => goPlace("settings", (e as CustomEvent<string>).detail);
    window.addEventListener("md-open-settings", open);
    onCleanup(() => window.removeEventListener("md-open-settings", open));
  });

  // Health check and setup: where their buttons go.
  const healthNav: HealthNav = {
    onDevice: (node) => go({ name: "device", node }),
    onMap: () => go({ name: "linksMap" }),
    onSettings: (section) => goPlace("settings", section),
    onHelp: (topic) => go({ name: "help", topic }),
    onActivity: () => go({ name: "activity" }),
    onDevices: () => go({ name: "home" }),
  };
  setPanelNav(healthNav);
  // The health check runs while signed in (the sidebar's badge).
  createEffect(
    on(signedIn, (yes) => {
      if (!yes) return;
      const stop = watchHealth();
      onCleanup(stop);
    }),
  );
  /** Signed in or joined just now: first-run setup, unless done here before. */
  const signedInNow = () => {
    setSignedIn(true);
    loadSetup().then((s) => !s.finished && go({ name: "setup" }), () => {});
  };
  /** A device's page, at one of its tabs. */
  const openDevice = (node: string, tab?: string, tile?: string) =>
    go({ name: "device", node, tab: tab ? { id: tab, tile, at: Date.now() } : undefined });
  // The map's "Connection details": the device's page, at its Connection tile.
  const openConnection = (node: string) => {
    openDevice(node, "settings", "connection");
    requestAnimationFrame(() =>
      requestAnimationFrame(() => document.querySelector(".conn-tile")?.scrollIntoView({ block: "start" })),
    );
  };
  // A search result opens where it lives: a device's page with that
  // message, clip, notification or folder brought into view and marked;
  // Notes with that note open; Transfers with that file; the Settings
  // section; the Help topic.
  const openFound = (f: Found) => {
    const missing = () => toast(t("search.gone"));
    switch (f.kind) {
      case "devices":
        return go({ name: "device", node: f.id });
      case "notes":
        if (notes.loaded && !notes.byId[f.id]) return missing();
        return go({ name: "notes", request: { id: f.id, at: Date.now() } });
      case "read_later":
        if (readLater.loaded && !readLater.byId[f.id]) return missing();
        go({ name: "readLater" });
        return revealFound({ kind: f.kind, id: f.id }, missing);
      case "messages":
      case "clipboard":
      case "notifications":
      case "folders":
        if (!f.node) return;
        // The tab that holds it: chat, clipboard history, notification
        // history, the folder browser.
        if (f.kind === "messages") openDevice(f.node, "talk", "chat");
        else if (f.kind === "notifications") openDevice(f.node, "talk", "notifications");
        else openDevice(f.node, "files", f.kind === "clipboard" ? "clipboard-history" : "browse");
        return revealFound({ kind: f.kind, id: f.id, node: f.node }, missing);
      case "transfers":
        go({ name: "transfers" });
        return revealFound({ kind: f.kind, id: f.id, node: f.node }, missing);
      case "automations":
        return go({ name: "automations" });
      case "schedules":
      case "shortcuts":
        return goPlace("settings", `settings-${f.kind}`);
      case "settings":
        return goPlace("settings", `settings-${f.id}`);
      case "help":
        return go({ name: "help", topic: f.id });
    }
  };
  // A note (or a new one, `id` null) from the command palette.
  const openNote = (id: string | null) => go({ name: "notes", request: { id, at: Date.now() } });
  // A "?" next to a setting opens its Help topic.
  setHelpOpener((topic) => go({ name: "help", topic }));
  // The tray's "Open" on a device jumps to that device's page.
  onMount(() => {
    const off = onOpenDevice((node, tab, tile) => {
      // Heard live: drop the copy kept for a window that wasn't up yet.
      commands.takePendingOpen().catch(() => {});
      openDevice(node, tab, tile);
    });
    // A click on a pop-up that started the app came before this listened.
    commands
      .takePendingOpen()
      .then((p) => p && openDevice(p.node_id, p.tab ?? undefined, p.tile ?? undefined))
      .catch(() => {});
    onCleanup(() => off.then((f) => f()));
  });
  // Links downloaded on a device (either way), and the "Download on…" picker.
  onMount(() => {
    const off = initRemoteDownloads();
    onCleanup(() => off.then((f) => f()).catch(() => {}));
  });
  // The quick panel's footer: Settings, Timers, or Search with what was typed there
  // ("Open my-domain" just brings the window forward as it is).
  onMount(() => {
    const off = onQuickOpen((place, query) => {
      if (place === "settings") go({ name: "settings" });
      else if (place === "timers") go({ name: "timers" });
      else if (place === "activity") go({ name: "activity" });
      else if (place === "search") go({ name: "search", query: query ?? undefined });
    });
    onCleanup(() => off.then((f) => f()));
  });
  // The bell: what other devices did (Activity rows) since you last looked. Counted
  // from the real feed, the time last looked is kept across restarts.
  const SEEN_KEY = "activity.seenAt";
  const [seenAt, setSeenAt] = createSignal(Number(localStorage.getItem(SEEN_KEY)) || Date.now());
  const [freshN, setFreshN] = createSignal(0);
  const markSeen = () => {
    const n = Date.now();
    setSeenAt(n);
    try {
      localStorage.setItem(SEEN_KEY, String(n));
    } catch {}
    setFreshN(0);
  };
  const recount = async () => {
    if (view().name === "activity") return;
    try {
      const page = await commands.activityFeed({ node: null, kinds: null, text: null, before_ts: null, before_id: null, limit: 100 });
      if (view().name === "activity") return;
      setFreshN(page.items.filter((a) => (a.ts ?? 0) > seenAt() && activityFromOthers(a)).length);
    } catch {}
  };
  // Looking at Activity counts as seen, on the way in and on the way out.
  createEffect(
    on(
      () => view().name,
      (n, prev) => {
        if (n === "activity" || prev === "activity") markSeen();
        else void recount();
      },
    ),
  );
  onMount(() => {
    const off = listen("activity-changed", () => void recount());
    const tick = window.setInterval(() => !document.hidden && void recount(), 30_000);
    onCleanup(() => {
      window.clearInterval(tick);
      off.then((f) => f());
    });
  });
  const fresh = () => (view().name === "activity" ? 0 : freshN());
  // Messages that came in this session and weren't looked at, on every device.
  const unreadMessages = () => unreadTotal();
  const is = (n: View["name"]) => view().name === n || (n === "home" && view().name === "device");
  // Running timers (ended ones too, until stopped).
  const activeTimers = () => Object.values(timers.byId).filter((x) => x.state === "running").length;
  const activeTransfers = () =>
    Object.values(state.transfers).filter((x) => x.state === "waiting" || x.state === "sending" || x.state === "receiving").length;

  /** One place in the sidebar, with its count (and the count in words for
   *  screen readers). */
  const NavItem = (p: {
    place: SimplePlace;
    icon: IconName;
    tone?: Tone;
    label: Key;
    active: boolean;
    count?: number;
    countWords?: PluralKey;
    /** The count is a problem (red). */
    alert?: boolean;
    onClick?: () => void;
  }) => (
    <li>
      <button
        class={`nav-item ${p.active ? "active" : ""}`}
        aria-current={p.active ? "page" : undefined}
        title={t(p.label)}
        onClick={() => (p.onClick ? p.onClick() : go({ name: p.place }))}
      >
        <Icon name={p.icon} tone={p.tone} />
        <span class="nav-label">{t(p.label)}</span>
        <Show when={(p.count ?? 0) > 0}>
          <span class="nav-count" classList={{ "nav-count-alert": !!p.alert }} aria-hidden="true">
            {p.count}
          </span>
          <Show when={p.countWords} fallback={<span class="sr-only">, {p.count}</span>}>
            {(k) => <span class="sr-only">, {tn(k(), p.count ?? 0)}</span>}
          </Show>
        </Show>
      </button>
    </li>
  );

  return (
    <>
      <Show when={signedIn() !== null}>
        <Show when={signedIn()} fallback={<SignIn onDone={signedInNow} />}>
        <a class="skip-link" href="#main" onClick={skip}>
          {t("a11y.skip")}
        </a>
        <div class="shell" classList={{ "shell-setup": view().name === "setup", "shell-rail": handRail() }}>
          <Show when={railOpen()}>
            <div class="rail-backdrop" aria-hidden="true" onClick={() => setRailOpen(false)} />
          </Show>
          {/* Hidden during first-run setup: nothing to wander off to. */}
          <nav
            class="sidebar"
            classList={{ "rail-open": railOpen() }}
            aria-label={t("nav.label")}
            hidden={view().name === "setup"}
            onKeyDown={(e) => e.key === "Escape" && railOpen() && setRailOpen(false)}
          >
            {/* Only on a narrow window: show or hide the names. */}
            <Show
              when={handRail()}
              fallback={
                <button
                  class="rail-toggle"
                  aria-expanded={railOpen()}
                  aria-label={railOpen() ? t("nav.collapse") : t("nav.expand")}
                  title={railOpen() ? t("nav.collapse") : t("nav.expand")}
                  onClick={() => setRailOpen(!railOpen())}
                >
                  <Icon name={railOpen() ? "close" : "list"} />
                </button>
              }
            >
              {/* Collapsed by hand: expand it back. */}
              <button
                class="rail-toggle"
                aria-label={t("nav.expandSide")}
                title={t("nav.expandSide")}
                onClick={() => collapseNav(false)}
              >
                <Icon name="panel-open" />
              </button>
            </Show>
            <div class="brand">
              <img src={logoSrc()} alt="" />
              <span class="brand-text">
                <Wordmark />
              </span>
              {/* A wide window, full sidebar: collapse it to icons. */}
              <Show when={!narrow() && !navCollapsed()}>
                <button
                  class="nav-collapse"
                  aria-label={t("nav.collapseSide")}
                  title={t("nav.collapseSide")}
                  onClick={() => collapseNav(true)}
                >
                  <Icon name="panel-close" />
                </button>
              </Show>
            </div>
            {/* Groups, as the places go together: devices; what moves
                between them; doing things; keeping safe. Only these
                scroll; the brand and this computer stay put. */}
            <div class="nav-scroll">
            <ul class="nav-list">
              <NavItem place="overview" icon="home" tone="cyan" label="nav.overview" active={view().name === "overview"} />
              <NavItem
                place="home"
                icon="devices"
                tone="cyan"
                label="nav.allDevices"
                active={is("home")}
              />
              <NavItem place="linksMap" icon="map" tone="cyan" label="nav.connections" active={is("linksMap")} />
            </ul>
            <hr class="nav-divider" />
            <ul class="nav-list">
              <NavItem place="transfers" icon="transfers" tone="blue" label="nav.files" active={is("transfers")} count={activeTransfers()} countWords="a11y.transfersActive" />
              <NavItem place="messages" icon="chat" tone="violet" label="nav.messages" active={is("messages")} count={unreadMessages()} />
              <NavItem
                place="notes"
                icon="notes"
                tone="amber"
                label="nav.notesGroup"
                active={is("notes") || is("timers") || is("readLater")}
                count={activeTimers()}
              />
              <NavItem place="activity" icon="activity" tone="violet" label="nav.activity" active={is("activity")} />
              <NavItem place="automations" icon="workflow" tone="violet" label="nav.automations" active={is("automations")} />
            </ul>
            <hr class="nav-divider" />
            <ul class="nav-list">
              <NavItem place="health" icon="security" tone="green" label="nav.securityHealth" active={is("health")} count={problemCount()} alert />
              <NavItem place="settings" icon="settings" label="nav.settings" active={is("settings") || is("developer") || is("setup")} />
              <NavItem place="help" icon="help" label="nav.help" active={is("help")} />
            </ul>
            </div>
            {/* Pop-ups held while a phone is on Do Not Disturb. */}
            <Show when={state.quietPhones.length > 0}>
              <div class="quiet-badge small" role="status" title={t("quiet.hint")}>
                <span class="quiet-dot" aria-hidden="true" />
                {t("quiet.on")}
              </div>
            </Show>
            {/* This computer's sound playing on a phone: always in sight,
                with its Stop, while it lasts. */}
            <Show when={(state.computerAudio?.playing_to.length ?? 0) > 0}>
              <div class="sound-badge small" role="status">
                <span class="sound-dot" aria-hidden="true" />
                <span class="sound-badge-text">
                  {t("computerAudio.badge", { names: (state.computerAudio?.playing_to ?? []).map(peerName).join(", ") })}
                </span>
                <button
                  class="btn btn-ghost btn-sm"
                  title={t("computerAudio.badgeStop")}
                  aria-label={t("computerAudio.badgeStop")}
                  onClick={() => commands.computerAudioStop(null)}
                >
                  {t("computerAudio.stop")}
                </button>
              </div>
            </Show>
            {/* This computer: its name, and a way to its settings. */}
            <button
              class="this-device"
              title={`${niceName(state.me?.name ?? "")} · ${t("nav.thisComputer")}`}
              onClick={() => goPlace("settings", "settings-device")}
            >
              <span class="this-device-icon">
                <DeviceArt icon={state.ownIcon} size={36} />
              </span>
              <span class="this-device-text">
                <strong>{niceName(state.me?.name ?? "")}</strong>
                <span class="muted small">{t("nav.thisComputer")}</span>
              </span>
              <Icon name="chevron-right" />
            </button>
          </nav>
          <main class="content" id="main" tabIndex={-1} ref={main}>
            {/* Search anything (the command palette), what's new, you. */}
            <header class="topbar">
              <button
                class="topbar-btn topbar-back"
                aria-label={t("topbar.back")}
                title={`${t("topbar.back")} (${isMac ? "⌘[" : "Alt ←"})`}
                disabled={backStack().length === 0 && view().name !== "device"}
                onClick={goBack}
              >
                <Icon name="arrow-left" />
              </button>
              {/* The page's own header can sit here (a device's name row). */}
              <div class="topbar-slot" ref={setTopbarSlot} />
              {/* Search: an icon (⌘K); on Search itself the page's field is the one. */}
              <Show when={view().name !== "search"}>
                <button
                  class="topbar-btn topbar-search-btn"
                  aria-label={t("topbar.search")}
                  title={`${t("topbar.search")} (${isMac ? "⌘K" : "Ctrl K"})`}
                  onClick={openPalette}
                  aria-keyshortcuts={isMac ? "Meta+K" : "Control+K"}
                >
                  <Icon name="search" />
                </button>
              </Show>
              <button
                class="topbar-btn"
                aria-label={theme() === "light" ? t("topbar.toDark") : t("topbar.toLight")}
                title={theme() === "light" ? t("topbar.toDark") : t("topbar.toLight")}
                onClick={toggleTheme}
              >
                <Icon name={theme() === "light" ? "moon" : "sun"} />
              </button>
              <button
                class="topbar-btn"
                aria-label={tn("topbar.activityNew", fresh())}
                title={tn("topbar.activityNew", fresh())}
                onClick={() => go({ name: "activity" })}
              >
                <Icon name="notifications" />
                <Show when={fresh() > 0}>
                  <span class="topbar-count" aria-hidden="true">
                    {fresh() > 99 ? "99+" : fresh()}
                  </span>
                </Show>
              </button>
              <button
                class="topbar-avatar"
                aria-label={t("topbar.account", { name: state.account.username || "…" })}
                title={t("topbar.account", { name: state.account.username || "…" })}
                onClick={() => goPlace("settings", "settings-account")}
              >
                {(state.account.username || "?").slice(0, 1).toUpperCase()}
              </button>
            </header>
            <UpdateBanner />
            <KeyRotationBanner />
            {/* null fallback: the shell stays put while a screen's chunk loads (local, a few ms) */}
            <Suspense fallback={null}>
            <Switch>
              <Match when={view().name === "home"}>
                <Home onOpen={openDevice} onMap={() => go({ name: "linksMap" })} onSetup={() => go({ name: "setup" })} />
              </Match>
              <Match when={view().name === "overview"}>
                <Dashboard
                  onOpen={openDevice}
                  onAllDevices={() => go({ name: "home" })}
                  onMap={() => go({ name: "linksMap" })}
                  onHealth={() => go({ name: "health" })}
                  onActivity={() => go({ name: "activity" })}
                  onSettings={(section) => goPlace("settings", section)}
                  onAutomations={() => go({ name: "automations" })}
                  onNote={() => openNote(null)}
                  onSetup={() => go({ name: "setup" })}
                />
              </Match>
              <Match when={view().name === "messages"}>
                <Messages onOpen={(node) => openDevice(node)} onAdd={() => goPlace("home")} />
              </Match>
              <Match when={view().name === "automations"}>
                <Automations />
              </Match>
              <Match when={view().name === "health"}>
                <Health {...healthNav} />
              </Match>
              <Match when={view().name === "setup"}>
                <Setup onClose={() => go({ name: "home" })} nav={healthNav} />
              </Match>
              <Match when={view().name === "linksMap"}>
                <LinksMap onDevice={openConnection} />
              </Match>
              <Match when={view().name === "device" && view()}>
                {(v) => (
                  <Device
                    node={(v() as { node: string }).node}
                    tab={(v() as { tab?: Ask }).tab}
                    onBack={() => go({ name: "home" })}
                    onHealth={() => go({ name: "health" })}
                    onActivity={() => go({ name: "activity" })}
                  />
                )}
              </Match>
              <Match when={view().name === "notes" && view()}>
                {(v) => <Notes request={(v() as { request?: NoteRequest }).request} onTool={(tool) => go({ name: tool })} />}
              </Match>
              <Match when={view().name === "timers"}>
                <Timers onTool={(tool) => go({ name: tool })} />
              </Match>
              <Match when={view().name === "readLater"}>
                <ReadLater onTool={(tool) => go({ name: tool })} />
              </Match>
              <Match when={view().name === "activity"}>
                <Activity
                  onOpen={(x) =>
                    x.kind === "timers"
                      ? go({ name: "timers" })
                      : openFound({ kind: x.kind, id: x.id, node: x.node, title: "", detail: "", score: 0 })
                  }
                />
              </Match>
              <Match when={view().name === "transfers"}>
                <Transfers />
              </Match>
              <Match when={view().name === "settings" && view()}>
                {(v) => (
                <Settings
                  section={(v() as { section?: Ask }).section}
                  onDeveloper={() => go({ name: "developer" })}
                  onHealth={() => go({ name: "health" })}
                  onSetup={() => go({ name: "setup" })}
                />
                )}
              </Match>
              <Match when={view().name === "help" && view()}>
                {(v) => <Help topic={(v() as { topic?: string }).topic} onTopic={(topic) => go({ name: "help", topic })} />}
              </Match>
              <Match when={view().name === "search" && view()}>
                {(v) => <Search query={(v() as { query?: string }).query} onOpen={openFound} />}
              </Match>
              <Match when={view().name === "developer"}>
                <Developer onBack={() => go({ name: "settings" })} />
              </Match>
            </Switch>
            </Suspense>
          </main>
        </div>
        <CommandPalette
          onDevice={(node) => go({ name: "device", node })}
          onPlace={goPlace}
          onFound={openFound}
          onSearch={(query) => go({ name: "search", query })}
          onNote={openNote}
          device={() => {
            const v = view();
            return v.name === "device" ? v.node : null;
          }}
          onTab={(node, id, tile) => go({ name: "device", node, tab: { id, tile, at: Date.now() } })}
        />
        <CallOverlay />
        <SendToPicker />
        <DropAnywhere enabled={() => view().name !== "device"} />
        <DownloadOnPicker />
        <DownloadAsk />
        <HotspotAsk />
        <PrintAsk />
        <PermissionAsk />
        <PermissionNotice />
        <UnlockDialog />
        <FilePreview />
        <NoteReminders onOpen={(id) => openNote(id)} />
        <TimerAlarm onOpen={() => go({ name: "timers" })} />
        </Show>
      </Show>
      <Show when={signedOut()}>
        {(who) => (
          <SignedOutPrompt
            username={who().username}
            onDone={afterSignInAgain}
            onOther={() => void signOut()}
          />
        )}
      </Show>
      <Show when={state.ringing}>{(r) => <RingBanner from={r().from} />}</Show>
      <ConfirmHost />
      <PanelHost />
      <Toasts />
    </>
  );
}

/** Screenshot mode only (`vite --mode mock`, ?mock=1; the check on MODE drops
 *  this from the real build): the screen named by ?view= (with ?device=,
 *  ?topic=, ?q=), so scripts/screenshots-desktop.sh can open each one. */
function mockView(): View {
  const p = new URLSearchParams(location.search);
  if (p.get("mock") !== "1") return { name: "home" };
  if ((p.get("view") ?? "home") === "home") return { name: "home", only: p.get("only") === "1" };
  const name = p.get("view") ?? "home";
  switch (name) {
    case "device":
      return {
        name,
        node: p.get("device") ?? "",
        tab: p.get("tab") ? { id: p.get("tab")!, tile: p.get("tile") ?? undefined, at: 0 } : undefined,
      };
    case "settings":
      return { name, section: p.get("section") ? { id: `settings-${p.get("section")}`, at: 0 } : undefined };
    case "help":
      return { name, topic: p.get("topic") ?? undefined };
    case "search":
      return { name, query: p.get("q") ?? undefined };
    case "notes":
      return p.get("note") ? { name, request: { id: p.get("note"), at: Date.now() } } : { name };
    case "overview":
    case "messages":
    case "automations":
    case "timers":
    case "readLater":
    case "linksMap":
    case "health":
    case "setup":
    case "activity":
    case "transfers":
    case "developer":
      return { name };
    default:
      return { name: "home" };
  }
}

/** Another device is looking for this one: any click silences it. Stop takes
 *  focus while it shows; focus goes back where it was after. */
function RingBanner(props: { from: string }) {
  let stop: HTMLButtonElement | undefined;
  let root: HTMLDivElement | undefined;
  const restore = rememberFocus();
  onMount(() => requestAnimationFrame(() => stop?.focus()));
  onCleanup(() => {
    const at = document.activeElement;
    if (!at || at === document.body || root?.contains(at)) restore();
  });
  return (
    <div
      ref={root}
      class="ring-banner"
      role="alertdialog"
      aria-modal="false"
      aria-labelledby="ring-banner-title"
      onClick={dismissRing}
      onKeyDown={(e) => e.key === "Escape" && dismissRing()}
    >
      <span class="ring-pulse" aria-hidden="true" />
      <strong id="ring-banner-title">{t("ring.title", { name: peerName(props.from) })}</strong>
      <button class="btn btn-primary" ref={stop} onClick={dismissRing}>
        {t("ring.stop")}
      </button>
    </div>
  );
}
