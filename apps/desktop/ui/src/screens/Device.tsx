// One device: its status, then a tile per feature.

import { isOnlineNow, isWaking, wake } from "../lib/wake";
import { markReadIfSeen } from "../lib/msgRead";
import { hidOf, isModifier, mapped, MEDIA } from "../lib/hidKeys";

/** This system's WebCodecs decodes H.264 (Baseline): checked once. */
const [H264_OK, setH264Ok] = createRoot(() => createSignal(false));
if (typeof VideoDecoder !== "undefined") {
  const config = { codec: "avc1.42E01F", optimizeForLatency: true };
  VideoDecoder.isConfigSupported(config)
    .then((r) => setH264Ok(!!r.supported))
    .catch(() => setH264Ok(false));
}

/** This computer is a Mac (for swapping Command and Control). */
const HERE_MAC = /mac/i.test(navigator.platform || navigator.userAgent);
import DeviceArt, { frameOf } from "../components/DeviceArt";
import { createEffect, createMemo, createRoot, createSignal, For, on, onCleanup, onMount, Show, untrack, type JSX } from "solid-js";
import { listen } from "@tauri-apps/api/event";
import { Portal } from "solid-js/web";
import { createStore, reconcile } from "solid-js/store";
import { topbarSlot } from "../lib/topbarSlot";
import { subscribeMedia } from "../lib/mediaStream";
import { overlay as statsOverlay, reports as videoReports, videoStats } from "../lib/videoStats";
import { commands } from "../bindings";
import {
  cancelFile,
  chatKeep,
  chatPage,
  chatTick,
  clearChat,
  clearClipHistory,
  clipKept,
  loadClipKept,
  connect,
  disconnect,
  copyText,
  loadClipHistory,
  mutedApps,
  notificationAction,
  notifTick,
  phoneNotifications,
  phoneNotifPrefs,
  setMutedApps,
  setPhoneNotifPrefs,
  openFile,
  openUrlOn,
  peerModel,
  peerIcon,
  lastSeenAgoS,
  peerName,
  pickAndSendFile,
  pickAndSendFolder,
  pullClipboard,
  reconnect,
  requestApps,
  requestStatus,
  revealFile,
  ringDevice,
  runAction,
  sendMessage,
  setClipSync,
  sendNotificationTo,
  setState,
  state,
  toggleApp,
  RADIOS,
  type ChatMessage,
  type DeviceStatus,
  type NotifGroup,
  type NotifPrefs,
  type Radio,
  type WifiNetwork,
  type Transfer,
  unwrap,
} from "../lib/core";
import { fileFailReason, friendlyError, isLive, humanSize, presenceLabel, presenceTone, progressLabel, timeAgo, clockTime, shortDate } from "../lib/words";
import { Gate, linkStateOf, routeFor, RouteChip, toast } from "../components/ui";
import { DeviceLabelForm } from "../components/DeviceLabel";
import KeyChangeBanner from "../components/KeyChangeBanner";
import { deviceProblems } from "../lib/health";
import ScreenSettingsRow from "./device/ScreenSettingsRow";
import { t, tn, type Key } from "../i18n";
import { MenuButton, type MenuItem } from "../components/Menu";
import { Tabs, panelProps } from "../components/Tabs";
import { Icon, type IconName, type Tone } from "../components/Icon";
import { LockBadge, PhoneAdbInfo, PhoneUnlock } from "../components/PhoneUnlock";
import { needUnlocked, phoneLocked } from "../lib/unlockGate";
import { CtlRow } from "../components/CtlRow";
import { quickGetClipboard, quickRing, quickSendClipboard, quickSendFile, quickSendFolder } from "../lib/quickActions";
import Overview from "./device/Overview";
import TvRemote from "./device/TvRemote";
import { osName } from "../lib/deviceInfo";
import { focusSoon, rememberFocus, trapTab } from "../lib/a11y";
import PhotosTile from "./device/PhotosTile";
import BrowseTile from "./device/BrowseTile";
import SyncTile from "./device/SyncTile";
import DropToSend from "./device/DropToSend";
import ScheduleTile from "./device/ScheduleTile";
import CommandsTile from "./device/CommandsTile";
import LostModeTile from "./device/LostModeTile";
import { HelpLink } from "../help/HelpLink";
import NotificationHistory from "./device/NotificationHistory";
import { foundId, foundTarget, isFound } from "../lib/search";
import ClipHistoryTile from "./device/ClipHistoryTile";
import PhoneAudioTile from "./device/PhoneAudioTile";
import ComputerAudioTile from "./device/ComputerAudioTile";
import CameraTile from "./device/CameraTile";
import InsertTile from "./device/InsertTile";
import NowPlayingTile from "./device/NowPlayingTile";
import { WakeButton } from "../components/WakeButton";
import { agoText, minutesLeft, minutesSince, STALE_MINUTES } from "../lib/ago";
import ConnectionTile from "./device/ConnectionTile";
import { NearbyBadge } from "../components/NearbyBadge";
import { moveOnto, moveStep, pageKind, type PageKind, type TileDef } from "../lib/pageLayout";
import type { PageLayoutView } from "../bindings";
import { useVerify } from "../components/VerifyDevice";
import { isVerified } from "../lib/verify";
import { RemoveDeviceConfirm } from "../components/RemovedDevices";
import { askConfirm } from "../components/Confirm";
import { PermissionsTile } from "../components/PeerPermissions";
import { CallDialPad } from "../components/CallsSetting";
import { PhoneTile, setPhonePane, showPhonePane, type PhonePane } from "./device/PhoneTiles";
import { SwitchRow } from "../components/SettingRow";

/** The page's tabs, in order. A tile lives in one (its `tab`); Overview is
 *  the device's dashboard (device/Overview.tsx). A tab with nothing this
 *  device offers isn't shown. */
const TAB_IDS = ["overview", "talk", "files", "camera", "remote", "media", "settings"] as const;
type DeviceTab = (typeof TAB_IDS)[number];
/** Tabs kept out of the tab bar (none now: Settings is the last tab, and
 *  the header's menu still opens it). */
const HIDDEN_TABS: DeviceTab[] = [];
/** Tab ids from before the redesign (saved ones, links). Calls & texts
 *  ("phone") is its own tab again, beside Messages ("talk"). */
const TAB_ALIAS: Record<string, DeviceTab> = { messages: "talk", phone: "talk", tools: "overview", find: "overview" };
const normTab = (id: string | null | undefined): DeviceTab | null => {
  const v = TAB_ALIAS[id ?? ""] ?? id ?? "";
  return (TAB_IDS as readonly string[]).includes(v) ? (v as DeviceTab) : null;
};
const TAB_ICON: Record<DeviceTab, IconName> = {
  overview: "home",
  talk: "chat",
  files: "files",
  camera: "camera",
  remote: "screen",
  media: "media",
  settings: "settings",
};
const TAB_LABEL: Record<DeviceTab, Key> = {
  overview: "device.tab.overview",
  talk: "feat.group.talk",
  files: "feat.group.files",
  camera: "feat.group.camera",
  remote: "feat.group.screen",
  media: "feat.group.media",
  settings: "nav.settings",
};
/** Tabs whose features need the phone unlocked: opening one while it's
 *  locked opens the Unlock window. */
const NEEDS_UNLOCK: DeviceTab[] = ["files", "camera", "remote", "settings"];

/** The tabs a device's page had when its status last came: shown at once
 *  next time, so Phone or Media don't pop in when its status arrives. */
const TABS_STORE = "md.deviceTabs.";
function savedTabs(node: string): DeviceTab[] {
  try {
    const v = JSON.parse(localStorage.getItem(TABS_STORE + node) ?? "[]");
    return Array.isArray(v) ? [...new Set(v.map((x) => normTab(x)).filter((x): x is DeviceTab => !!x && !HIDDEN_TABS.includes(x)))] : [];
  } catch {
    return [];
  }
}
function saveTabs(node: string, tabs: DeviceTab[]) {
  try {
    localStorage.setItem(TABS_STORE + node, JSON.stringify(tabs));
  } catch {
    /* no storage: the tabs come with the status, as before */
  }
}

/** The tiles a device's page offered when its status last came: their
 *  tabs and sub-tabs stay while it's offline (each says how to connect),
 *  instead of coming and going with the link. */
const TILES_STORE = "md.deviceTiles.";
function savedTiles(node: string): Set<string> {
  try {
    const v = JSON.parse(localStorage.getItem(TILES_STORE + node) ?? "[]");
    return new Set(Array.isArray(v) ? v.filter((x): x is string => typeof x === "string") : []);
  } catch {
    return new Set();
  }
}
function saveTiles(node: string, ids: string[]) {
  try {
    localStorage.setItem(TILES_STORE + node, JSON.stringify(ids));
  } catch {
    /* no storage: tabs follow the status, as before */
  }
}

/** The tab last open on each device's page (this computer only). */
const TAB_STORE = "md.deviceTab.";
function savedTab(node: string): DeviceTab | null {
  try {
    const v = normTab(localStorage.getItem(TAB_STORE + node));
    return v && !HIDDEN_TABS.includes(v) ? v : null;
  } catch {
    return null;
  }
}
function saveTab(node: string, tab: DeviceTab) {
  try {
    localStorage.setItem(TAB_STORE + node, tab);
  } catch {
    /* no storage: it opens on Overview next time */
  }
}

/** Every tile a device's page can show, in default order. A new tile is one
 *  entry here (its `id` is kept in saved layouts: never rename one); a saved
 *  layout that predates it shows it at this place. */
type TalkSub = "messages" | "notifications" | "calls" | "texts" | "contacts";
const TALK_SUBS: TalkSub[] = ["messages", "notifications", "calls", "texts", "contacts"];
/** The sub-tabs the phone's card (Calls, Texts, Contacts) shows, one at a time. */
const PHONE_SUBS: TalkSub[] = ["calls", "texts", "contacts"];
/** Mock UI only: `?sub=calls` opens that sub-tab (for screenshots). */
const MOCK_SUB = import.meta.env.MODE === "mock" ? ((new URLSearchParams(location.search).get("sub") as TalkSub | null) ?? undefined) : undefined;
/** Which sub-tab of Messages & calls a tile is on (others: Notifications;
 *  the phone's card is on Calls, Texts and Contacts). */
const TALK_SUB: Record<string, TalkSub> = {
  chat: "messages",
  notifications: "notifications",
  notify: "notifications",
  dial: "calls",
  "phone-call": "calls",
  "phone-sms": "texts",
  "phone-contacts": "contacts",
};
const TALK_SUB_ICON: Record<TalkSub, IconName> = { messages: "chat", notifications: "notifications", calls: "call", texts: "sms", contacts: "contact" };
const TALK_SUB_LABEL: Record<TalkSub, Key> = {
  messages: "chat.title",
  notifications: "notifications.title",
  calls: "phone.calls.title",
  texts: "phone.sms.title",
  contacts: "phone.contacts.title",
};

const TILES: TileDef[] = [
  { id: "chat", icon: "chat", tab: "talk", title: () => t("chat.title"), wide: true, render: (n) => <ChatTile node={n} /> },
  // Notifications and their history are one tab; sending one and the
  // per-app settings are "More".
  { id: "notifications", icon: "notifications", tab: "talk", title: () => t("notifications.title"), wide: true, render: (n) => <TileStack><NotificationsTile node={n} /><StackItem icon="history"><Compact><NotificationHistory node={n} /></Compact></StackItem></TileStack> },
  // A phone's Phone tab: call, texts, call history, contacts (status
  // `phone_data`; the phone asks its owner before it shows any).
  { id: "phone", icon: "call", tab: "talk", title: () => t("device.tab.phone"), wide: true, available: (n) => !!state.status[n]?.phoneData, render: (n) => <PhoneTile node={n} bare /> },
  // Files as one card: send on top, then Browse files | Synced folders
  // (their parts keep their ids, so a link to "browse" or "sync" still
  // scrolls to them). The phone's photos are their own card, below.
  {
    id: "files",
    icon: "files",
    tab: "files",
    title: () => t("files.title"),
    wide: true,
    render: (n) => (
      <section class="tile files-panel">
        <FilesTile node={n} />
        <div class="files-cols">
          <div class="files-col" data-tile="browse">
            <BrowseTile node={n} />
          </div>
          <div class="files-col" data-tile="sync">
            <SyncTile node={n} />
          </div>
        </div>
      </section>
    ),
  },
  {
    id: "photos",
    icon: "media",
    tab: "files",
    title: () => t("photos.title"),
    wide: true,
    available: (n) => !!state.status[n]?.actions.includes("gallery"),
    render: (n) => <PhotosTile node={n} />,
  },
  // Clipboard last in Files (send files, browse, photos, synced folders first).
  { id: "clipboard", icon: "clipboard", tab: "remote", title: () => t("clipboard.title"), wide: true, render: (n) => <TileStack><ClipboardTile node={n} /><StackItem icon="history"><Compact><ClipHistoryTile node={n} /></Compact></StackItem></TileStack> },
  {
    id: "screen",
    icon: "screen",
    tab: "remote",
    title: (n) =>
      state.status[n]?.platform === "android"
        ? t(state.kinds[n]?.form === "tv" ? "tvScreen.title" : "phoneScreen.title")
        : state.status[n]?.actions.includes("input")
          ? t("screen.titleControl")
          : t("screen.title"),
    available: (n) => !!state.status[n]?.actions.includes("screen"),
    render: (n) => <ScreenTile node={n} />,
  },
  // The phone's keys (back, home, recents, lock), by the screen they work on.
  {
    id: "keys",
    icon: "keyboard",
    tab: "remote",
    title: (n) => (state.kinds[n]?.form === "tv" ? t("feat.a.tvRemote") : t("control.group.keys")),
    available: (n) => !!state.status[n]?.actions.includes("key"),
    render: (n) => (
      <Show when={state.status[n]}>
        {(x) => (
          <Show
            when={state.kinds[n]?.form === "tv"}
            fallback={
              <Group icon="keyboard" tone="violet" title={t("control.group.keys")}>
                <KeyRow node={n} st={x()} />
              </Group>
            }
          >
            {/* A TV: its whole remote here (the phone has the same). */}
            <Group icon="remote" tone="violet" title={t("feat.a.tvRemote")}>
              <TvRemote node={n} />
            </Group>
          </Show>
        )}
      </Show>
    ),
  },
  // Calling, for a phone without Calls & texts' own (find & power is on Overview).
  {
    id: "dial",
    icon: "call",
    tab: "talk",
    title: () => t("control.dial"),
    available: (n) => {
      const x = state.status[n];
      return !!x && !x.phoneData && (x.actions.includes("dial") || pageKind(n) === "phone");
    },
    render: (n) => <DialTile node={n} />,
  },
  // Its settings from here: radios, sound, screen and light, keep awake.
  {
    id: "phone-settings",
    icon: "settings",
    tab: "settings",
    title: () => t("control.group.settings"),
    wide: true,
    available: (n) => SETTING_ACTIONS.some((a) => !!state.status[n]?.actions.includes(a)),
    render: (n) => <DeviceSettingsTile node={n} />,
  },
  { id: "open-link", icon: "connect", tab: "settings", title: () => t("control.openLink"), render: (n) => <OpenLinkTile node={n} /> },
  { id: "schedules", icon: "calendar", tab: "settings", title: () => t("schedule.title"), wide: true, render: (n) => <ScheduleTile node={n} /> },
  {
    id: "commands",
    icon: "terminal",
    tab: "remote",
    title: () => t("run.title"),
    available: (n) => !!state.status[n]?.actions.includes("run"),
    render: (n) => <CommandsTile node={n} />,
  },
  {
    // A phone that can show its camera here (it says camera_view).
    id: "camera",
    icon: "camera",
    tab: "camera",
    title: () => t("camera.title"),
    kinds: ["phone"],
    available: (n) => !!state.status[n]?.cameraView && state.status[n]?.platform === "android",
    render: (n) => <CameraTile node={n} />,
  },
  {
    // Insert from phone: a photo or a scan taken on the phone, into
    // Downloads and the clipboard here (it says insert_capture).
    id: "insert",
    icon: "scan",
    tab: "camera",
    title: () => t("insert.title"),
    kinds: ["phone"],
    available: (n) => !!state.status[n]?.insertCapture && state.status[n]?.platform === "android",
    render: (n) => <InsertTile node={n} />,
  },
  {
    // What plays there, with play/pause, skip, seek and volume when its
    // app takes media commands (media_ctl); an older one just shows it.
    id: "now-playing",
    icon: "music",
    tab: "media",
    title: () => t("media.title"),
    available: (n) => !!state.status[n]?.mediaCtl || !!state.playing[n],
    render: (n) => <NowPlayingTile node={n} />,
  },
  {
    id: "phone-audio",
    icon: "mic",
    tab: "media",
    title: () => t("phoneAudio.title"),
    kinds: ["phone"],
    available: (n) => !!state.status[n]?.audioSource && state.status[n]?.platform === "android",
    render: (n) => <PhoneAudioTile node={n} />,
  },
  {
    // A phone that plays this computer's sound (it says audio_sink).
    id: "computer-audio",
    icon: "speaker",
    tab: "media",
    title: () => t("computerAudio.title"),
    kinds: ["phone"],
    available: (n) => !!state.status[n]?.audioSink && state.status[n]?.platform === "android",
    render: (n) => <ComputerAudioTile node={n} />,
  },
  // What this device may do here: control this computer, see its screen,
  // take over its mouse and keyboard (all off until allowed). First in
  // Settings; Connection (a one-line summary, details on request) after it.
  { id: "permissions", icon: "shield", tab: "settings", title: () => t("perm.title"), wide: true, render: (n) => <PermissionsTile node={n} /> },
  { id: "connection", icon: "connect", tab: "settings", title: () => t("conn.title"), wide: true, render: (n) => <ConnectionTile node={n} /> },
  { id: "notify", icon: "send", tab: "talk", title: () => t("notify.more"), wide: true, render: (n) => <TileStack><NotifyTile node={n} /><StackItem icon="apps"><Compact><AppsTile node={n} /></Compact></StackItem></TileStack> },
];

/** Tiles that were merged into another: a saved layout, a search result or
 *  a link that names the old id lands on the one that holds it now. */
const TILE_ALIAS: Record<string, string> = {
  "notification-history": "notifications",
  "clipboard-history": "clipboard",
  apps: "notify",
  "phone-call": "phone",
  "phone-sms": "phone",
  "phone-contacts": "phone",
};
const tileId = (id: string) => TILE_ALIAS[id] ?? id;
/** The tab a tile is on now (a link from before a tile moved still lands). */
const tabOfTile = (tile?: string): DeviceTab | undefined =>
  tile ? (TILES.find((d) => d.id === tileId(tile))?.tab as DeviceTab | undefined) : undefined;
/** What the Phone settings card can hold. */
const SETTING_ACTIONS = ["radio", "bt_connect", "wifi", "volume", "mute", "media", "ringer", "flashlight", "screen_settings", "keep_awake"];

/** Merged tiles, one under the other. */
function TileStack(props: { children: JSX.Element }) {
  return <div class="tile-stack">{props.children}</div>;
}

/** One card of a stack, with its own icon before its title. */
function StackItem(props: { icon: IconName; children: JSX.Element }) {
  return (
    <div class="stack-item">
      <Icon name={props.icon} class="slot-icon" />
      {props.children}
    </div>
  );
}

/** A heavy part of a card (a history list) cut to its first rows, with
 *  "Show all" under it (opens it in place) only when there is more. */
function Compact(props: { children: JSX.Element }) {
  const [open, setOpen] = createSignal(false);
  const [more, setMore] = createSignal(false);
  let box: HTMLDivElement | undefined;
  onMount(() => {
    if (!box) return;
    const el = box;
    // The card inside is cut by the stylesheet; it is "more" when its
    // content is taller than what shows.
    const look = () => {
      const card = el.firstElementChild as HTMLElement | null;
      if (card && !open()) setMore(card.scrollHeight > card.clientHeight + 4);
    };
    const ro = new ResizeObserver(look);
    ro.observe(el);
    const mo = new MutationObserver(look);
    mo.observe(el, { childList: true, subtree: true, characterData: true });
    onCleanup(() => {
      ro.disconnect();
      mo.disconnect();
    });
    look();
  });
  return (
    <div class="compact" classList={{ "compact-open": open(), "compact-cut": more() && !open() }}>
      <div class="compact-body" ref={box}>
        {props.children}
      </div>
      <Show when={more() || open()}>
        <button type="button" class="btn btn-ghost btn-sm compact-toggle" aria-expanded={open()} onClick={() => setOpen(!open())}>
          {open() ? t("device.showLess") : t("device.showAll")}
        </button>
      </Show>
    </div>
  );
}

export default function Device(props: {
  node: string;
  /** Open at this tab (a search result, the map's Connection details). */
  tab?: { id: string; tile?: string; at: number };
  onBack: () => void;
  onHealth?: () => void;
  onActivity?: () => void;
}) {
  const peer = createMemo(() => state.peers.find((p) => p.node_id === props.node));
  const s = () => linkStateOf(props.node);
  const live = () => s() === "direct" || s() === "relay";
  const [editing, setEditing] = createSignal(false);
  // Another device's page: close the form.
  createEffect(on(() => props.node, () => setEditing(false), { defer: true }));

  // The page's arrangement ("Edit page"): its tiles in the saved order,
  // for this kind of device or this device alone.
  const [arranging, setArranging] = createSignal(false);
  const [layout, setLayout] = createSignal<PageLayoutView | null>(null);
  const kind = createMemo(() => pageKind(props.node));
  const kindTiles = createMemo(() => TILES.filter((d) => !d.kinds || d.kinds.includes(kind())));
  createEffect(on(() => props.node, () => setArranging(false), { defer: true }));
  createEffect(
    on([() => props.node, kind, kindTiles], ([node, k, tiles]) => {
      setLayout(null);
      commands
        .getPageLayout(k, node, tiles.map((d) => d.id))
        .then((v) => node === props.node && k === kind() && setLayout(v))
        .catch(() => {});
    }),
  );
  // Until the saved layout is read: the default order.
  const shownTiles = createMemo(() => {
    const l = layout();
    const byId = new Map(kindTiles().map((d) => [d.id, d]));
    if (!l) return kindTiles();
    return l.order.filter((id) => !l.hidden.includes(id)).flatMap((id) => byId.get(id) ?? []);
  });

  // Tabs: the shown tiles, by tab ("Edit page" order and hiding still
  // apply inside each). A tab with nothing the device offers is left out.
  const inTab = (d: TileDef, tab: DeviceTab) => d.tab === tab;
  const offered = (d: TileDef) => d.available?.(props.node) ?? true;
  // What it offered last time, while there is no status: kept in the tabs
  // and sub-tabs (the tab says how to connect).
  const remembered = createMemo(() => savedTiles(props.node));
  createEffect(() => {
    if (state.status[props.node]) saveTiles(props.node, kindTiles().filter(offered).map((d) => d.id));
  });
  const listed = (d: TileDef) => offered(d) || (!state.status[props.node] && remembered().has(d.id));
  const liveTabs = () =>
    TAB_IDS.filter((tab) => tab === "overview" || shownTiles().some((d) => inTab(d, tab) && listed(d)));
  // Until its status comes (just after starting), the tabs it had last time.
  const tabs = createMemo(() => {
    const live = liveTabs();
    if (!state.status[props.node]) {
      const before = savedTabs(props.node);
      return before.length ? TAB_IDS.filter((x) => live.includes(x) || before.includes(x)) : live;
    }
    saveTabs(props.node, live);
    return live;
  });
  const [tab, setTab] = createSignal<DeviceTab>(savedTab(props.node) ?? "overview");
  createEffect(on(() => props.node, (node) => setTab(savedTab(node) ?? "overview"), { defer: true }));
  // Asked to open at a tab: that one (when the device has it).
  createEffect(
    on(
      () => props.tab,
      (ask) => {
        const id = (ask && tabOfTile(ask.tile)) ?? normTab(ask?.id);
        if (ask && id) {
          setTab(id);
          if (ask.tile) {
            showPhonePane(props.node, ask.tile);
            setSub({ ...sub(), [id]: tileId(ask.tile) });
            showTile(tileId(ask.tile));
          }
        }
      },
    ),
  );
  // The tab shown: the chosen one, else Overview when it went away.
  const current = () => (tabs().includes(tab()) ? tab() : "overview");
  const choose = (id: string) => {
    // Another tab is a step the app's Back returns from.
    const was = current();
    if (id !== was)
      window.dispatchEvent(
        new CustomEvent("md-device-step", { detail: { node: props.node, tab: was, tile: sub()[was] } }),
      );
    const to = normTab(id) ?? "overview";
    setTab(to);
    saveTab(props.node, to);
    // A tab's features need the device: not connected, connect now (a
    // phone is woken by push), then ask what it offers.
    if (to !== "overview") connectFor(props.node);
  };
  // Messages & calls has three sub-tabs: Messages (the chat), Calls (the
  // phone's calls, texts and contacts) and Notifications (theirs, and
  // sending one). Only those with something to show are offered.
  const subOfTile = (id: string): TalkSub => TALK_SUB[id] ?? "notifications";
  // The phone's card is on each of Calls, Texts and Contacts.
  const onSub = (id: string, x: TalkSub) => (id === "phone" ? PHONE_SUBS.includes(x) : subOfTile(id) === x);
  const [talkPick, setTalkPick] = createSignal<Partial<Record<string, TalkSub>>>({});
  const talkSubs = () =>
    TALK_SUBS.filter((x) => shownTiles().some((d) => inTab(d, "talk") && listed(d) && onSub(d.id, x)));
  const talkSub = (): TalkSub => {
    const want = talkPick()[props.node] ?? MOCK_SUB ?? "messages";
    const have = talkSubs();
    return have.includes(want) ? want : (have[0] ?? "messages");
  };
  const pickTalk = (x: TalkSub) => setTalkPick({ ...talkPick(), [props.node]: x });
  // Calls, Texts or Contacts: the phone's card shows that one.
  createEffect(() => {
    const x = talkSub();
    if (current() === "talk" && PHONE_SUBS.includes(x)) setPhonePane(props.node, x as PhonePane);
  });
  const tabTiles = () =>
    shownTiles().filter((d) => inTab(d, current()) && (current() !== "talk" || onSub(d.id, talkSub())));
  // A tab whose features need the phone unlocked, while it's locked: the
  // Unlock window on opening the tab (you asked for it). Not when the phone
  // locks meanwhile: that is the phone going to sleep, not a request, and
  // the window would ask for Touch ID out of nowhere.
  createEffect(
    on([() => props.node, current], ([node, tab]) => {
      if (untrack(() => phoneLocked(node)) && NEEDS_UNLOCK.includes(tab)) needUnlocked(node);
    }),
  );
  // Every tile of a tab is on the page at once (no row of sub-tabs). `sub`
  // is the tile last asked for on each tab: it is scrolled to and lit
  // briefly, and Back returns to it.
  const [sub, setSub] = createSignal<Partial<Record<string, string>>>({});
  const showTile = (id: string) => {
    setTimeout(() => {
      const el = document.querySelector<HTMLElement>(`.device-tiles [data-tile="${id}"]`);
      if (!el) return;
      el.scrollIntoView({ block: "nearest", behavior: "smooth" });
      el.classList.add("slot-lit");
      setTimeout(() => el.classList.remove("slot-lit"), 1600);
    }, 60);
  };
  const unread = () => state.messages.filter((m) => m.node === props.node && m.dir === "in").length;
  const moving = () =>
    Object.values(state.transfers).filter(
      (x) => x.node === props.node && (x.state === "waiting" || x.state === "sending" || x.state === "receiving"),
    ).length;
  const tabDefs = () =>
    tabs().filter((id) => !HIDDEN_TABS.includes(id)).map((id) => ({
      id,
      label: t(TAB_LABEL[id]),
      icon: TAB_ICON[id],
      count: id === "talk" ? unread() : id === "files" ? moving() : undefined,
    }));

  // The "⋯" menu: less-used actions. Verify and Remove open their dialogs.
  const verify = useVerify(() => props.node);
  const [removing, setRemoving] = createSignal(false);
  const menu = (): MenuItem[] => [
    // Overview has its own Quick actions card: the header's "Actions" button
    // isn't shown there, its items are here.
    ...(current() === "overview" ? quickMenu().map((m) => ({ ...m, divider: false })) : []),
    {
      icon: "layout",
      divider: current() === "overview",
      label: arranging() ? t("layout.done") : t("layout.edit"),
      hint: t("layout.editHint"),
      onSelect: () => setArranging((v) => !v),
    },
    { icon: "settings", label: t("dc.deviceSettings"), hint: t("dc.deviceSettingsHint"), onSelect: () => choose("settings") },
    { icon: "verify", label: t("verify.button"), hint: t("verify.buttonHint"), onSelect: verify.show },
    { icon: "remove", label: t("removeDevice.button"), hint: t("removeDevice.hint"), danger: true, onSelect: () => setRemoving(true) },
  ];
  // The link control: Online / Offline, with Reconnect and Disconnect, or
  // Connect.
  const linkMenu = (): MenuItem[] =>
    live()
      ? [
          {
            icon: "reconnect",
            label: t("device.reconnect"),
            hint: t("device.reconnectHint"),
            onSelect: () => reconnect(props.node).catch((e) => toast(friendlyError(e), "error")),
          },
          {
            icon: "disconnect",
            label: t("device.disconnect"),
            hint: t("device.disconnectHint"),
            onSelect: () => disconnect(props.node).catch((e) => toast(friendlyError(e), "error")),
          },
        ]
      : [
          {
            icon: "connect",
            label: t("device.connect"),
            onSelect: () => connect(props.node).catch((e) => toast(friendlyError(e), "error")),
          },
        ];
  // "Quick actions": what's done most, one click each (they wait for a
  // device that isn't reachable; getting its clipboard needs a link).
  const quickMenu = (): MenuItem[] => [
    { icon: "send-file", label: t("quick.sendFile"), onSelect: () => quickSendFile(props.node) },
    { icon: "send-folder", label: t("files.sendFolder"), onSelect: () => quickSendFolder(props.node) },
    { icon: "send-clip", label: t("quick.sendClipboard"), onSelect: () => quickSendClipboard(props.node) },
    ...(live() ? [{ icon: "get-clip" as const, label: t("quick.getClipboard"), onSelect: () => quickGetClipboard(props.node) }] : []),
    { icon: "ring", label: t("control.ring"), divider: true, onSelect: () => quickRing(props.node) },
  ];
  const goTo = (asked: string, tile?: string) => {
    const tab = tabOfTile(tile) ?? normTab(asked) ?? "overview";
    choose(tab);
    if (tile) {
      showPhonePane(props.node, tile);
      if (tab === "talk") pickTalk(subOfTile(tileId(tile)));
      setSub({ ...sub(), [tab]: tileId(tile) });
      showTile(tileId(tile));
    }
  };
  // A tile asks for another tile of this page ("Text" on a call opens Texts).
  onMount(() => {
    const open = (e: Event) => {
      const d = (e as CustomEvent<{ node: string; tab: string; tile?: string }>).detail;
      if (d?.node === props.node) goTo(d.tab, d.tile);
    };
    window.addEventListener("md-device-tile", open);
    onCleanup(() => window.removeEventListener("md-device-tile", open));
  });
  // Last seen and how it's linked: from the connections map, read once
  // for this page (and again when the link changes).
  const [seen, setSeen] = createSignal<{ ago: number | null; how: string } | null>(null);
  createEffect(
    on([() => props.node, live], ([node]) => {
      commands
        .linksMap()
        .then((v) => {
          const d = v.map.devices.find((x) => x.node_id === node);
          const how = v.edges.find((e) => e.mine && e.b === node)?.how ?? "";
          if (node === props.node) setSeen(d ? { ago: d.last_seen_ago_s, how } : null);
        })
        .catch(() => {});
    }),
  );
  const battery = () => state.status[props.node]?.battery;
  const network = () => {
    // Only the Wi-Fi's name: how it's reached is the route line's.
    return state.status[props.node]?.wifiSsid ?? "";
  };
  // One word for its presence (the pill and the line say the same), and
  // the route beside it when live.
  const statusTone = () => presenceTone(s());
  const route = () => routeFor(props.node);
  const lastSeenS = () => lastSeenAgoS(props.node) ?? seen()?.ago ?? null;
  const lastSeen = () => (!live() && lastSeenS() != null ? t("map.lastSeen", { ago: timeAgo(Date.now() - lastSeenS()! * 1000) }) : "");
  // Asleep / not reached: what it means, behind a "?" (not a paragraph).
  const why = () => (s() === "asleep" ? t("progress.asleep") : s() === "failed" ? progressLabel("failed") : null);
  // Not online: Wake leads (lib/wake.ts: a push, and the network wake-up
  // for a computer that allows it).
  const wakeLeads = () => !live();
  const mockMenu = import.meta.env.MODE === "mock" && new URLSearchParams(location.search).get("menu") === "1";

  // Ask for its battery whenever this page opens (answer: device-status-event).
  // Asked only over a live link (and again when one comes up): asking a
  // device that isn't connected would wake it by push just to show this.
  createEffect(
    on(
      () => [props.node, !!state.links[props.node]] as const,
      ([node, linked]) => linked && requestStatus(node).catch(() => {}),
    ),
  );

  // The name row: one slim line (back, picture, name, status, actions).
  const hero = () => (
          <header class="device-hero device-hero-slim">
            {/* Back to All devices: an arrow at the row's start, not a line of its own. */}
            <button
              class="btn btn-ghost btn-icon hero-back"
              aria-label={t("device.back")}
              title={t("device.back")}
              onClick={props.onBack}
            >
              <Icon name="arrow-left" />
            </button>
            {/* The device as it looks: its frame with its wallpaper. */}
            <div class="device-art">
              <DeviceArt
                node={props.node}
                icon={peerIcon(props.node)}
                size={["laptop", "monitor"].includes(frameOf(peerIcon(props.node))) ? 22 : 32}
                title={peerName(props.node)}
              />
            </div>
            <div class="hero-main">
              <div class="label-title">
                <h1>{peerName(props.node)}</h1>
                <button
                  class="btn btn-ghost btn-sm btn-icon hero-edit"
                  aria-label={t("label.editHint")}
                  title={t("label.editHint")}
                  aria-expanded={editing()}
                  onClick={() => setEditing((v) => !v)}
                >
                  <Icon name="edit" />
                </button>
              </div>
              {/* Presence (the same word as the pill), then the route when
                  live, or when it was last seen. */}
              <p class="hero-status">
                {/* Connecting or waking: one phrase (the step it's at, else
                    "Connecting…"), no "last seen", so the line keeps its size. */}
                <span class={`hero-presence tone-${statusTone()}`}>
                  <span class="hero-dot" aria-hidden="true" />
                  {(s() === "connecting" || s() === "waking") && progressLabel(state.progress[props.node])
                    ? progressLabel(state.progress[props.node])
                    : presenceLabel(s())}
                </span>
                <RouteChip route={route()} />
                <Show when={lastSeen() && s() !== "connecting" && s() !== "waking"}>
                  <span class="muted small">· {lastSeen()}</span>
                </Show>
                <Show when={why()}>
                  {(w) => (
                    <span class="hint-icon" tabIndex={0} role="img" aria-label={w()} title={w()}>
                      <Icon name="info" size={15} />
                    </span>
                  )}
                </Show>
              </p>
              <Show when={osName(props.node) || peerModel(props.node)}>
                <p class="muted small hero-facts">{osName(props.node) || peerModel(props.node)}</p>
              </Show>
              <div class="hero-chips">
                <Show when={isVerified(props.node)}>
                  <span class="chip chip-green" title={t("verify.badgeHint")}>
                    <Icon name="verify" size={15} />
                    {t("verify.badge")}
                  </span>
                </Show>
                <Show when={network()}>
                  <span class="chip">
                    <Icon name="wifi" size={15} />
                    {network()}
                  </span>
                </Show>
                {/* Overview's status card shows the battery; say it once. */}
                <Show when={battery() !== undefined && current() !== "overview"}>
                  <span class="chip" classList={{ "chip-red": battery()! <= 15 }}>
                    <Icon name="battery" size={15} />
                    {battery()}%
                  </span>
                </Show>
              </div>
            </div>
            <div class="hero-side">
              {/* Locked or not; a click unlocks it (its helper on). */}
              <Show when={kind() === "phone" && state.status[props.node]?.actions.includes("unlock")}>
                <LockBadge node={props.node} />
              </Show>
              {/* Not online: Wake leads. Online: the link's options behind
                  one icon (its state is the status line's). */}
              <Show when={live()} fallback={<WakeButton node={props.node} class="btn btn-primary wake-btn" />}>
                <MenuButton label={t("dash.connection")} triggerClass="btn btn-soft btn-icon hero-link" items={linkMenu()}>
                  <Icon name="connect" />
                </MenuButton>
              </Show>
              {/* One primary: Actions on every tab but Overview (which has
                  its Quick actions card), unless Wake leads. */}
              <Show when={current() !== "overview"}>
                {/* An icon (its name on hover), so the row stays slim. */}
                <MenuButton
                  label={t("dash.quick")}
                  triggerClass={`btn btn-icon hero-actions ${wakeLeads() ? "btn-soft" : "btn-primary"}`}
                  items={quickMenu()}
                >
                  <Icon name="quick" />
                </MenuButton>
              </Show>
              <MenuButton label={t("device.more", { name: peerName(props.node) })} items={menu()} startOpen={mockMenu}>
                <Icon name="more" />
              </MenuButton>
            </div>
          </header>
  );

  return (
    <Show
      when={peer()}
      fallback={
        <section class="page">
          <h1 class="sr-only">{t("nav.devices")}</h1>
          <button class="link" onClick={props.onBack}>
            {t("device.back")}
          </button>
          <p class="muted">{t("device.gone")}</p>

        </section>
      }
    >
      {(_p) => (
        <section class="page device-page">
          {/* The hero: the device's picture, its name, how it's linked, a
              few facts; the link control, Quick actions and "more". */}
          {/* One slim line on every tab: small picture, name, status,
              Quick actions (not on Overview: it has its card) and "⋯".
              The tab's content gets the room. */}
          {/* The name row sits in the top bar (the page keeps its room);
              before that's drawn, here. */}
          <Show when={topbarSlot()} fallback={hero()}>
            {(slot) => <Portal mount={slot()}>{hero()}</Portal>}
          </Show>
          {verify.dialog()}
          <Show when={removing()}>
            <RemoveDeviceConfirm
              node={props.node}
              name={peerName(props.node)}
              onClose={() => setRemoving(false)}
              onRemoved={props.onBack}
            />
          </Show>
          <KeyChangeBanner node={props.node} />
          {/* The health check found something wrong with this device. */}
          <Show when={props.onHealth && deviceProblems(props.node).some((c) => c.level === "bad")}>
            <div class="health-banner" role="status">
              <span>{t("health.deviceBanner")}</span>
              <button class="btn btn-soft btn-sm" onClick={() => props.onHealth?.()}>
                <Icon name="health" />
                {t("health.open")}
              </button>
            </div>
          </Show>
          <Show when={editing()}>
            <DeviceLabelForm node={props.node} onClose={() => setEditing(false)} />
          </Show>

          <DropToSend node={props.node} />
          <Show
            when={arranging()}
            fallback={
              <>
                <Tabs
                  label={t("device.tabsLabel", { name: peerName(props.node) })}
                  idBase="device"
                  tabs={tabDefs()}
                  selected={current()}
                  onSelect={choose}
                />
                <Show when={current() === "overview"}>
                  <div class="tab-panel" {...panelProps("device", "overview")}>
                    <Overview node={props.node} how={seen()?.how} onGo={goTo} onActivity={() => props.onActivity?.()} find={<FindCard node={props.node} />} />
                  </div>
                </Show>
                <div class="tiles tab-panel device-tiles" data-tab={current()} hidden={current() === "overview"} {...panelProps("device", current())} data-sub={current() === "talk" ? talkSub() : undefined}>
                  <Show when={current() === "talk" && talkSubs().length > 1}>
                    <div class="talk-subbar">
                    <div class="phone-card-tabs talk-subtabs" role="tablist" aria-label={t(TAB_LABEL.talk)}
                      onKeyDown={(e) => {
                        const all = talkSubs();
                        const step = e.key === "ArrowRight" ? 1 : e.key === "ArrowLeft" ? -1 : 0;
                        if (!step) return;
                        e.preventDefault();
                        const next = all[(all.indexOf(talkSub()) + step + all.length) % all.length];
                        pickTalk(next);
                        e.currentTarget.querySelector<HTMLButtonElement>(`[data-sub="${next}"]`)?.focus();
                      }}>
                      <For each={talkSubs()}>
                        {(x) => (
                          <button type="button" role="tab" class="phone-card-tab" data-sub={x}
                            aria-selected={talkSub() === x} tabIndex={talkSub() === x ? 0 : -1}
                            onClick={() => pickTalk(x)}>
                            <Icon name={TALK_SUB_ICON[x]} size={15} />
                            {t(TALK_SUB_LABEL[x])}
                            <Show when={x === "messages" && unread() > 0}>
                              <span class="tab-count">{unread()}</span>
                            </Show>
                          </button>
                        )}
                      </For>
                    </div>
                    </div>
                  </Show>
                  <For each={tabTiles()}>
                    {(d) => (
                      <Show when={offered(d)}>
                        {/* The tile with its icon before its title. */}
                        <div
                          class="icon-slot"
                          data-tile={d.id}
                          classList={{
                            // A computer's screen takes the page's width.
                            "slot-wide":
                              !!d.wide || (d.id === "screen" && state.status[props.node]?.platform !== "android"),
                          }}
                        >
                          <Icon name={d.icon} class="slot-icon" />
                          {d.render(props.node)}
                        </div>
                      </Show>
                    )}
                  </For>
                  <Show when={layout() && shownTiles().length === 0}>
                    <p class="muted small">{t("layout.allHidden")}</p>
                  </Show>
                  <Show when={!state.status[props.node] && tabTiles().length > 0 && !tabTiles().some(offered)}>
                    <TabWaiting node={props.node} />
                  </Show>
                </div>
              </>
            }
          >
            <ArrangePage
              node={props.node}
              kind={kind()}
              tiles={kindTiles()}
              layout={layout()}
              onLayout={setLayout}
              onDone={() => setArranging(false)}
            />
          </Show>
        </section>
      )}
    </Show>
  );
}

/** "Edit page": each shown tile as a card to drag by its handle (or move
 *  with Move up / Move down, or the arrow keys on the handle), and hide;
 *  hidden tiles listed below to show again. Saved as it changes (a drag
 *  when it's dropped), for every device of this kind or this one alone. */
function ArrangePage(props: {
  node: string;
  kind: PageKind;
  tiles: TileDef[];
  layout: PageLayoutView | null;
  onLayout: (v: PageLayoutView) => void;
  onDone: () => void;
}) {
  const ids = () => props.tiles.map((d) => d.id);
  const view = (): PageLayoutView => props.layout ?? { order: ids(), hidden: [], scope: "default" };
  const byId = createMemo(() => new Map(props.tiles.map((d) => [d.id, d])));
  const title = (id: string) => byId().get(id)?.title(props.node) ?? id;
  const shownIds = createMemo(() => view().order.filter((id) => !view().hidden.includes(id)));
  const hiddenIds = createMemo(() => view().order.filter((id) => view().hidden.includes(id)));
  const onlyThis = () => view().scope === "device";
  const name = () => peerName(props.node);
  const [announce, setAnnounce] = createSignal("");
  const [dragging, setDragging] = createSignal<string | null>(null);
  let grid: HTMLOListElement | undefined;
  let hiddenList: HTMLUListElement | undefined;

  // Only the newest answer counts (several saves can be on their way).
  let asked = 0;
  const save = (only: boolean, l: { order: string[]; hidden: string[] } | null) => {
    const mine = ++asked;
    return commands
      .setPageLayout(props.kind, props.node, only, l, ids())
      .then((v) => mine === asked && props.onLayout(v))
      .catch((e) => toast(friendlyError(e), "error"));
  };
  /** Shown at once; saved unless a drag is still going. */
  const change = (order: string[], hidden: string[], commit = true) => {
    props.onLayout({ order, hidden, scope: view().scope });
    if (commit) save(onlyThis(), { order, hidden });
  };
  const focusIn = (id: string, sel: string) =>
    queueMicrotask(() => {
      const card = grid?.querySelector<HTMLElement>(`[data-tile="${CSS.escape(id)}"]`);
      const el = card?.querySelector<HTMLButtonElement>(sel);
      (el && !el.disabled ? el : card?.querySelector<HTMLElement>(".arrange-handle"))?.focus();
    });
  const sayWhere = (id: string) => {
    const shown = shownIds();
    setAnnounce(t("layout.movedTo", { tile: title(id), n: shown.indexOf(id) + 1, total: shown.length }));
  };

  const step = (id: string, s: -1 | 1, refocus: string) => {
    const v = view();
    const order = moveStep(v.order, v.hidden, id, s);
    if (order === v.order) return;
    change(order, v.hidden);
    sayWhere(id);
    focusIn(id, refocus);
  };
  const hide = (id: string) => {
    const v = view();
    const next = shownIds()[shownIds().indexOf(id) + 1] ?? shownIds()[shownIds().indexOf(id) - 1];
    change(v.order, [...v.hidden, id]);
    setAnnounce(t("layout.hiddenNow", { tile: title(id) }));
    if (next) focusIn(next, ".arrange-hide");
    else queueMicrotask(() => hiddenList?.querySelector<HTMLElement>("button")?.focus());
  };
  const show = (id: string) => {
    const v = view();
    change(
      v.order,
      v.hidden.filter((x) => x !== id),
    );
    setAnnounce(t("layout.shownNow", { tile: title(id) }));
    focusIn(id, ".arrange-handle");
  };

  // Dragging: the handle keeps the pointer; the card under it takes the
  // dragged tile's place as it passes. Saved when dropped.
  const down = (id: string) => (e: PointerEvent) => {
    if (e.button !== 0) return;
    e.preventDefault();
    (e.currentTarget as HTMLElement).setPointerCapture(e.pointerId);
    setDragging(id);
  };
  const drag = (e: PointerEvent) => {
    const id = dragging();
    if (!id) return;
    const card = document.elementFromPoint(e.clientX, e.clientY)?.closest<HTMLElement>("[data-tile]");
    const over = card?.dataset.tile;
    if (!over || over === id) return;
    const v = view();
    change(moveOnto(v.order, id, over), v.hidden, false);
  };
  const drop = () => {
    const id = dragging();
    if (!id) return;
    setDragging(null);
    const v = view();
    save(onlyThis(), { order: v.order, hidden: v.hidden });
    sayWhere(id);
  };
  const handleKey = (id: string) => (e: KeyboardEvent) => {
    const s = e.key === "ArrowUp" || e.key === "ArrowLeft" ? -1 : e.key === "ArrowDown" || e.key === "ArrowRight" ? 1 : 0;
    if (!s) return;
    e.preventDefault();
    step(id, s, ".arrange-handle");
  };

  const setOnlyThis = (on: boolean) => {
    const v = view();
    // On: this device keeps what it shows now as its own. Off: it follows
    // its kind's layout again.
    save(true, on ? { order: v.order, hidden: v.hidden } : null);
  };
  const reset = () => {
    save(onlyThis(), null).then(() => setAnnounce(t("layout.resetDone")));
  };
  const allOfKind = () => (props.kind === "phone" ? t("layout.allPhones") : t("layout.allComputers"));

  return (
    <div class="arrange">
      <div class="arrange-bar">
        <h2>{t("layout.title")}</h2>
        <p class="muted small">{t("layout.hint")}</p>
        <label class="set-row switch-row">
          <span class="set-text">
            <span class="set-label">{t("layout.onlyThis")}</span>
            <span class="set-hint">{onlyThis() ? t("layout.onlyThisOn", { name: name() }) : allOfKind()}</span>
          </span>
          <input type="checkbox" role="switch" checked={onlyThis()} onChange={(e) => setOnlyThis(e.currentTarget.checked)} />
        </label>
        <div class="row">
          <button
            class="btn btn-ghost btn-sm"
            title={onlyThis() ? t("layout.resetDeviceHint", { name: name() }) : t("layout.resetHint")}
            disabled={view().scope === "default"}
            onClick={reset}
          >
            <Icon name="refresh" />
            {t("layout.reset")}
          </button>
          <span class="grow" />
          <button class="btn btn-primary btn-sm" onClick={props.onDone}>
            <Icon name="check" />
            {t("layout.done")}
          </button>
        </div>
      </div>
      <ol class="tiles arrange-grid" ref={grid} aria-label={t("layout.listLabel", { name: name() })}>
        <For each={shownIds()}>
          {(id) => {
            const d = () => byId().get(id);
            const at = () => shownIds().indexOf(id);
            return (
              <li
                class="tile arrange-card"
                classList={{ "tile-wide": !!d()?.wide, "arrange-dragging": dragging() === id }}
                data-tile={id}
              >
                <div class="row">
                  <button
                    class="arrange-handle"
                    aria-label={t("layout.handle", { tile: title(id) })}
                    title={t("layout.handleHint")}
                    onPointerDown={down(id)}
                    onPointerMove={drag}
                    onPointerUp={drop}
                    onPointerCancel={drop}
                    onKeyDown={handleKey(id)}
                  >
                    <svg width="14" height="20" viewBox="0 0 14 20" aria-hidden="true">
                      <For each={[3, 10, 17]}>
                        {(y) => (
                          <>
                            <circle cx="4" cy={y} r="1.6" fill="currentColor" />
                            <circle cx="10" cy={y} r="1.6" fill="currentColor" />
                          </>
                        )}
                      </For>
                    </svg>
                  </button>
                  <strong class="grow">{title(id)}</strong>
                </div>
                <Show when={!(d()?.available?.(props.node) ?? true)}>
                  <p class="muted small">{t("layout.notNow", { name: name() })}</p>
                </Show>
                <div class="row">
                  <button
                    class="btn btn-ghost btn-sm arrange-up"
                    disabled={at() === 0}
                    aria-label={t("layout.upLabel", { tile: title(id) })}
                    onClick={() => step(id, -1, ".arrange-up")}
                  >
                    <Icon name="chevron-down" class="icon-flip" />
                    {t("layout.up")}
                  </button>
                  <button
                    class="btn btn-ghost btn-sm arrange-down"
                    disabled={at() === shownIds().length - 1}
                    aria-label={t("layout.downLabel", { tile: title(id) })}
                    onClick={() => step(id, 1, ".arrange-down")}
                  >
                    <Icon name="chevron-down" />
                    {t("layout.down")}
                  </button>
                  <span class="grow" />
                  <button
                    class="btn btn-ghost btn-sm arrange-hide"
                    aria-label={t("layout.hideLabel", { tile: title(id) })}
                    onClick={() => hide(id)}
                  >
                    <Icon name="eye-off" />
                    {t("layout.hide")}
                  </button>
                </div>
              </li>
            );
          }}
        </For>
      </ol>
      <Show when={hiddenIds().length}>
        <div class="arrange-hidden">
          <span class="small">{t("layout.hidden")}</span>
          <ul ref={hiddenList}>
            <For each={hiddenIds()}>
              {(id) => (
                <li>
                  <span>{title(id)}</span>
                  <button
                    class="btn btn-ghost btn-sm"
                    aria-label={t("layout.showLabel", { tile: title(id) })}
                    onClick={() => show(id)}
                  >
                    <Icon name="eye" />
                    {t("layout.show")}
                  </button>
                </li>
              )}
            </For>
          </ul>
        </div>
      </Show>
      <p class="sr-only" role="status" aria-live="polite">
        {announce()}
      </p>
    </div>
  );
}

/** Saved messages loaded at first, and per step back. */
const CHAT_PAGE = 100;

/** The delivery state of a message of ours, as WhatsApp-style ticks: a clock
 *  while it waits, one tick sent, two ticks once the device's receipt came.
 *  (There is no "read" receipt in the data, so no blue ticks.) */
function Ticks(props: { m: ChatMessage }) {
  const state = () => (props.m.failed ? "failed" : props.m.delivered ? "delivered" : props.m.pending ? "sending" : "sent");
  const label = () =>
    ({ failed: t("chat.failed"), delivered: t("chat.delivered"), sending: props.m.via === "queued" ? t("chat.queued") : t("chat.sending"), sent: t("chat.sent") })[state()];
  return (
    <Show when={state() !== "failed"}>
      <span class={`bubble-ticks tick-${state()}`} role="img" aria-label={label()} title={label()}>
        <Icon name={state() === "sending" ? "clock" : state() === "delivered" ? "check-check" : "check"} size={13} />
      </span>
    </Show>
  );
}

const dayKey = (ts: number) => {
  const d = new Date(ts);
  // The local calendar day (not elapsed time, which a DST change shifts).
  return d.getFullYear() * 10_000 + d.getMonth() * 100 + d.getDate();
};

/** Today, Yesterday, or the date, for the chip between days. */
function dayLabel(ts: number): string {
  const now = new Date();
  const d = new Date(ts);
  const start = (x: Date) => new Date(x.getFullYear(), x.getMonth(), x.getDate()).getTime();
  const days = Math.round((start(now) - start(d)) / 86_400_000);
  return days === 0 ? t("activity.today") : days === 1 ? t("activity.yesterday") : shortDate(ts);
}

/** A bubble's text; a long one is cut to a few lines with "Show more". */
function BubbleText(props: { text: string }) {
  const long = () => props.text.length > 800 || props.text.split("\n").length > 14;
  const [open, setOpen] = createSignal(false);
  return (
    <>
      <span class="bubble-text" classList={{ "bubble-clamped": long() && !open() }}>
        {props.text}
      </span>
      <Show when={long()}>
        <button type="button" class="bubble-act bubble-more" onClick={() => setOpen(!open())}>
          <Icon name="chevron-down" size={14} class={open() ? "flip-v" : undefined} />
          {open() ? t("chat.showLess") : t("chat.showMore")}
        </button>
      </Show>
    </>
  );
}

export function ChatTile(props: { node: string }) {
  const [text, setText] = createSignal("");
  // Saved messages (chat_history.rs) from before this session's own,
  // oldest first; more of them as the chat is scrolled up.
  const [saved, setSaved] = createSignal<ChatMessage[]>([]);
  const [more, setMore] = createSignal(false);
  const [loading, setLoading] = createSignal(false);
  let asked = 0;
  let firstPage: Promise<void> = Promise.resolve();
  const live = () => state.messages.filter((m) => m.node === props.node);
  // A chat on screen is read (Messages' unread count, the sidebar badge).
  // Only while the window is in front: what arrives while it's hidden stays unread.
  createEffect(() => markReadIfSeen(props.node));
  // This session's bubbles carry the live state; a saved copy of one is left out.
  const thread = createMemo(() => {
    const mine = live();
    const ids = new Set(mine.map((m) => m.mid).filter(Boolean));
    const older = saved().filter((m) => !ids.has(m.mid));
    return [...older, ...mine].sort((a, b) => a.ts - b.ts);
  });
  // Messages with what a chat needs to group them: a date chip when the day
  // changes, and a run (same sender within 5 minutes) whose first bubble has
  // the tail and whose later ones sit tighter.
  // Kept by message, so a bubble stays itself (opened, scrolled to) as the
  // list around it changes.
  const rows = createMemo(() => {
    const out = new Map<ChatMessage, { day: string | null; first: boolean }>();
    let prev: ChatMessage | undefined;
    for (const m of thread()) {
      const key = dayKey(m.ts);
      const newDay = !prev || dayKey(prev.ts) !== key;
      const first = newDay || !prev || prev.dir !== m.dir || m.ts - prev.ts > 5 * 60_000;
      out.set(m, { day: newDay ? dayLabel(m.ts) : null, first });
      prev = m;
    }
    return out;
  });
  let list: HTMLDivElement | undefined;
  let field: HTMLTextAreaElement | undefined;
  const toBottom = () => queueMicrotask(() => list?.scrollTo({ top: list.scrollHeight }));
  // At the newest messages (until the reader scrolls up).
  let atEnd = true;
  // A new message (or the first page) scrolls to the newest, unless the
  // reader scrolled up to look at older ones.
  createEffect(
    on(
      () => thread().length,
      (n, prevN) => {
        if (!list) return;
        // (Not measured here: the new bubble is already in the list.)
        const mineLast = thread()[n - 1]?.dir === "out";
        if (!prevN || atEnd || mineLast) toBottom();
      },
    ),
  );
  /** The field grows with its text, up to about five lines. */
  const grow = () => {
    if (!field) return;
    field.style.height = "auto";
    field.style.height = `${Math.min(field.scrollHeight, 120)}px`;
  };
  // Enter sends, Shift+Enter is a new line (not while an input method is composing).
  const onKey = (e: KeyboardEvent) => {
    // Not the Enter that confirms an input method's composition (WebKit
    // reports it after compositionend, as key code 229).
    if (e.key === "Enter" && !e.shiftKey && !e.isComposing && e.keyCode !== 229) {
      e.preventDefault();
      (e.currentTarget as HTMLTextAreaElement).form?.requestSubmit();
    }
  };

  // The newest saved page, for this device (again after a clear or the
  // setting changing).
  createEffect(
    on([() => props.node, chatTick, chatKeep], ([node, , keep]) => {
      const mine = ++asked;
      setSaved([]);
      setMore(false);
      if (!keep) return;
      firstPage = chatPage(node, null, CHAT_PAGE)
        .then((p) => {
          if (mine !== asked) return;
          setSaved(p.messages);
          setMore(p.more);
          toBottom();
        })
        .catch(() => {});
    }),
  );

  /** One step further back; keeps what's on screen where it was. */
  const loadOlder = async () => {
    const first = saved()[0]?.mid;
    if (loading() || !more() || !first) return false;
    setLoading(true);
    const mine = asked;
    try {
      const p = await chatPage(props.node, first, CHAT_PAGE);
      if (mine !== asked) return false;
      const height = list?.scrollHeight ?? 0;
      setSaved((s) => [...p.messages, ...s]);
      setMore(p.more);
      queueMicrotask(() => {
        if (list) list.scrollTop += list.scrollHeight - height;
      });
      return p.messages.length > 0;
    } catch {
      return false;
    } finally {
      setLoading(false);
    }
  };
  // At the end, it stays there when the chat appears (it may load while its
  // tab is hidden, with nothing to scroll) or changes size.
  const onScroll = () => {
    if (!list) return;
    if (list.clientHeight > 0) atEnd = list.scrollHeight - list.scrollTop - list.clientHeight < 40;
    if (list.scrollTop < 40 && list.clientHeight > 0 && !atEnd) loadOlder();
  };
  onMount(() => {
    if (!list || typeof ResizeObserver === "undefined") return;
    const ro = new ResizeObserver(() => {
      if (atEnd && list && list.clientHeight > 0) list.scrollTop = list.scrollHeight;
    });
    ro.observe(list);
    onCleanup(() => ro.disconnect());
  });
  // A message opened from a search: step back until it's in the chat.
  createEffect(
    on(foundTarget, async (x) => {
      if (x?.kind !== "messages" || x.node !== props.node) return;
      await firstPage;
      while (!thread().some((m) => String(m.mid ?? m.id) === x.id)) {
        if (!(await loadOlder())) break;
      }
    }),
  );

  const send = async (e: Event) => {
    e.preventDefault();
    const msg = text().trim();
    if (!msg) return;
    // The bubble holds the text from here on (and the "Try again" on it if
    // the send fails), so the box is free for the next message.
    setText("");
    grow();
    toBottom();
    field?.focus();
    try {
      await sendMessage(props.node, msg);
    } catch (err) {
      toast(friendlyError(err), "error");
    }
  };
  /** Send a failed message again (same id, in a new place at the end). */
  const retry = async (m: ChatMessage) => {
    if (!m.mid) return;
    toBottom();
    try {
      await sendMessage(props.node, m.text, m.mid);
    } catch (err) {
      toast(friendlyError(err), "error");
    }
  };
  const copyBubble = (text: string) =>
    copyText(text).then(
      () => toast(t("chat.copied"), "ok"),
      (e) => toast(friendlyError(e), "error"),
    );
  const offline = () => !isLive(linkStateOf(props.node));
  return (
    <article class="tile tile-wide chat-tile">
      <div class="tile-head">
        {/* Named by the tab or sub-tab around it: kept for screen readers. */}
        <h2>{t("chat.title")}</h2>
        {/* Where the messages are kept, on the head's free side. */}
        <Show when={chatKeep()}>
          <p class="muted small chat-kept" title={t("chat.kept")}>
            <Icon name="lock" size={14} />
            <span>{t("chat.kept")}</span>
          </p>
        </Show>
        {/* Clear is destructive: in the card's "⋯", asked first. */}
        <Show when={thread().length > 0}>
          <MenuButton
            label={t("chat.more", { name: peerName(props.node) })}
            items={[
              {
                icon: "remove",
                label: t("chat.clear"),
                hint: t("chat.clearHint"),
                danger: true,
                onSelect: async () => {
                  if (await askConfirm({ title: t("chat.clearTitle"), body: t("chat.clearHint"), action: t("chat.clear") }))
                    clearChat(props.node).catch(() => {});
                },
              },
            ]}
          >
            <Icon name="more" />
          </MenuButton>
        </Show>
      </div>
      <div class="thread" ref={list} onScroll={onScroll} role="log" aria-label={t("a11y.chatLog", { name: peerName(props.node) })} tabIndex={0}>
        <Show when={more()}>
          <button class="btn btn-ghost btn-sm chat-older" disabled={loading()} onClick={() => loadOlder()}>
            {loading() ? t("chat.loadingOlder") : t("chat.older")}
          </button>
        </Show>
        <Show when={thread().length > 0} fallback={
            <div class="chat-empty muted small center">
              <p>{t("chat.empty")}</p>
              <Show when={offline()}>
                <p>{t("chat.emptyOffline")}</p>
              </Show>
            </div>
          }>
          <For each={thread()}>
            {(m) => (
              <>
                <Show when={rows().get(m)?.day}>
                  {(day) => (
                    <div class="chat-day" role="separator">
                      <span>{day()}</span>
                    </div>
                  )}
                </Show>
                <div
                  id={foundId("messages", m.mid ?? m.id)}
                  tabIndex={-1}
                  class={`bubble bubble-${m.dir}`}
                  classList={{
                    "bubble-first": !!rows().get(m)?.first,
                    "bubble-pending": !!m.pending,
                    "bubble-failed": !!m.failed,
                    "found-target": isFound("messages", m.mid ?? m.id),
                  }}
                >
                  <BubbleText text={m.text} />
                  <span class="bubble-meta">
                    <time>{clockTime(m.ts)}</time>
                    <Show when={m.dir === "out"}>
                      <Ticks m={m} />
                    </Show>
                    <Show when={m.failed}>
                      <span class="bubble-failmark">
                        <Icon name="alert" size={13} />
                        {t("chat.failed")}
                      </span>
                    </Show>
                  </span>
                  <Show when={m.cut}>
                    <small class="bubble-note">{t("chat.cut")}</small>
                  </Show>
                  <Show when={m.pending && m.via === "queued"}>
                    <small class="bubble-note">{t("chat.queued")}</small>
                  </Show>
                  <span class="bubble-actions">
                    <Show when={m.failed && !m.cut && m.dir === "out"}>
                      <button type="button" class="bubble-act bubble-retry" onClick={() => retry(m)}>
                        <Icon name="refresh" size={14} />
                        {t("chat.retry")}
                      </button>
                    </Show>
                    <button
                      type="button"
                      class="bubble-act bubble-copy"
                      onClick={() => copyBubble(m.text)}
                      aria-label={t("chat.copy")}
                      title={t("chat.copy")}
                    >
                      <Icon name="copy" size={14} />
                      {t("chat.copy")}
                    </button>
                  </span>
                </div>
              </>
            )}
          </For>
        </Show>
      </div>
      <Show when={offline() && thread().length > 0}>
        <p class="chat-offline small">
          <Icon name="clock" size={14} />
          {t("chat.offlineNote")}
        </p>
      </Show>
      <form class="composer" onSubmit={send}>
        <textarea
          maxLength={250000}
          ref={field}
          rows={1}
          placeholder={t("chat.placeholder")}
          value={text()}
          onInput={(e) => {
            setText(e.currentTarget.value);
            grow();
          }}
          onKeyDown={onKey}
          aria-label={t("chat.label")}
        />
        <button class="composer-send" type="submit" disabled={!text().trim()} aria-label={t("chat.send")} title={t("chat.send")}>
          <Icon name="send" size={18} />
        </button>
      </form>
      <p class="chat-hint muted small">{t("chat.hint")}</p>
    </article>
  );
}

export function NotificationsTile(props: { node: string }) {
  // Kept by id as the list is read again, so a half-typed reply stays.
  const [shown, setShown] = createStore<{ groups: NotifGroup[] }>({ groups: [] });
  const groups = () => shown.groups;
  const [prefs, setPrefs] = createSignal<NotifPrefs>({ private_mode: true, only_locked: false });
  const load = () => phoneNotifications(props.node).then((g) => setShown("groups", reconcile(g, { key: "id" })), () => {});
  createEffect(on(() => [props.node, notifTick(props.node)], load));
  onMount(() => phoneNotifPrefs().then(setPrefs, () => {}));
  const change = async (next: NotifPrefs) => {
    try {
      await setPhoneNotifPrefs(next);
      setPrefs(next);
    } catch (e) {
      toast(friendlyError(e), "error");
    }
  };
  return (
    <article class="tile tile-wide">
      <h2>{t("notifications.title")}</h2>
      <Show when={groups().length} fallback={<p class="muted small">{t("notifications.empty")}</p>}>
        <ul class="notif-list">
          <For each={groups()}>{(g) => <NotificationGroup g={g} />}</For>
        </ul>
        <p class="muted small">{t("notifications.hint")}</p>
      </Show>
      <p class="muted small">{t("notifications.allPhones")}</p>
      <label class="set-row switch-row">
        <span class="set-text">
          <span class="set-label">{t("notifications.privateMode")}</span>
          <span class="set-hint">{t("notifications.privateModeHint")}</span>
        </span>
        <input type="checkbox" role="switch" checked={prefs().private_mode} onChange={(e) => change({ ...prefs(), private_mode: e.currentTarget.checked })} />
      </label>
      <label class="set-row switch-row">
        <span class="set-text">
          <span class="set-label">{t("notifications.onlyLocked")}</span>
          <span class="set-hint">{t("notifications.onlyLockedHint")}</span>
        </span>
        <input type="checkbox" role="switch" checked={prefs().only_locked} onChange={(e) => change({ ...prefs(), only_locked: e.currentTarget.checked })} />
      </label>
    </article>
  );
}

/** One conversation (or one notification): its app and sender, the last
 *  messages, any picture, its buttons and a reply box for the newest. */
function NotificationGroup(props: { g: NotifGroup }) {
  const [reply, setReply] = createSignal("");
  const [busy, setBusy] = createSignal(false);
  const name = () => peerName(props.g.from);
  const newest = () => props.g.items[0];
  const actionable = () => !!newest()?.key && !newest()?.handled;
  const appName = () => props.g.app || name();
  const title = () => (props.g.private ? t("notifications.private", { app: appName() }) : props.g.title || appName());
  // The conversation: the newest one's messages, else each one's text.
  const lines = () => {
    const n = newest();
    if (!n) return [];
    if (n.messages.length) return n.messages.map((m) => ({ who: m.sender, text: m.text }));
    return props.g.items
      .slice()
      .reverse()
      .filter((i) => i.body)
      .map((i) => ({ who: props.g.items.length > 1 || props.g.group_chat ? i.sender ?? "" : "", text: i.body }));
  };

  const act = async (index: number, text?: string) => {
    const n = newest();
    if (!n) return;
    setBusy(true);
    try {
      const via = await notificationAction(n, index, text);
      const queued = via === "queued";
      if (text !== undefined) {
        setReply("");
        toast(queued ? t("notifications.replyQueued", { name: name() }) : t("notifications.replied"), "ok");
      } else if (index >= 0) {
        toast(queued ? t("notifications.doneQueued", { name: name() }) : t("notifications.done"), "ok");
      }
    } catch (e) {
      toast(friendlyError(e), "error");
    } finally {
      setBusy(false);
    }
  };

  // Dismiss every notification in it (on the phone too).
  const dismissAll = async () => {
    setBusy(true);
    try {
      for (const n of props.g.items) await notificationAction(n, -1);
    } catch (e) {
      toast(friendlyError(e), "error");
    } finally {
      setBusy(false);
    }
  };

  const mute = async () => {
    try {
      const app = props.g.app;
      if (!app) return;
      await setMutedApps([...(await mutedApps()), app]);
      toast(t("history.muted", { app }), "ok");
    } catch (e) {
      toast(friendlyError(e), "error");
    }
  };

  const send = (e: Event) => {
    e.preventDefault();
    const text = reply().trim();
    const r = newest()?.reply;
    if (text && r) act(r.index, text);
  };

  return (
    <li class="notif" classList={{ "notif-handled": !!newest()?.handled }}>
      <div class="row">
        <Show when={props.g.icon} fallback={<span class="notif-icon"><Icon name="notifications" /></span>}>
          <img class="notif-icon" src={props.g.icon!} alt="" />
        </Show>
        <span class="small muted grow notif-app">{appName()}</span>
        <Show when={newest()?.handled}>
          <span class="small muted">{t("notifications.handled")}</span>
        </Show>
        <Show when={props.g.app}>
          <button class="btn btn-ghost btn-sm" onClick={mute} aria-label={t("history.muteLabel", { app: props.g.app })}>
            <Icon name="volume-low" />
            {t("history.mute")}
          </button>
        </Show>
        <button
          class="btn btn-ghost btn-sm"
          disabled={busy()}
          onClick={dismissAll}
          aria-label={t("notifications.dismissLabel", { title: title() })}
        >
          <Icon name="close" />
          {t("notifications.dismiss")}
        </button>
      </div>
      <div class="row">
        <Show when={props.g.avatar}>
          <img class="notif-avatar" src={props.g.avatar!} alt="" />
        </Show>
        <strong class="notif-title grow">{title()}</strong>
        <Show when={props.g.items.length > 1}>
          <span class="small muted">{tn("notifications.count", props.g.items.length)}</span>
        </Show>
      </div>
      <Show when={!props.g.private}>
        <For each={lines()}>
          {(l) => (
            <p class="notif-body small">
              <Show when={l.who}>
                <strong>{l.who}: </strong>
              </Show>
              {l.text}
            </p>
          )}
        </For>
        <Show when={newest()?.picture}>
          <img class="notif-picture" src={newest()!.picture!} alt={t("notifications.pictureLabel")} />
        </Show>
      </Show>
      <Show when={actionable() && newest()!.buttons.length}>
        <div class="row">
          <For each={newest()!.buttons}>
            {(b) => (
              <button class="btn btn-ghost btn-sm" disabled={busy()} onClick={() => act(b.index)}>
                {b.title}
              </button>
            )}
          </For>
        </div>
      </Show>
      <Show when={actionable() && newest()!.reply}>
        <form class="composer" onSubmit={send}>
          <input
            placeholder={newest()!.reply!.title || t("notifications.replyPlaceholder")}
            value={reply()}
            onInput={(e) => setReply(e.currentTarget.value)}
            aria-label={t("notifications.replyLabel", { title: title() })}
          />
          <button class="btn btn-soft" type="submit" disabled={busy() || !reply().trim()}>
            <Icon name="send" />
            {t("notifications.reply")}
          </button>
        </form>
      </Show>
    </li>
  );
}

function ClipboardTile(props: { node: string }) {
  const [busy, setBusy] = createSignal(false);
  const [sendingPicture, setSendingPicture] = createSignal(false);
  onMount(() => {
    loadClipHistory();
    loadClipKept();
  });
  return (
    <article class="tile">
      <h2>{t("clipboard.title")}</h2>
      <p class="muted small">{t("clipboard.hint")}</p>
      {/* Two inline actions, each with its icon. */}
      <div class="row">
      <button
        class="btn btn-soft btn-sm"
        disabled={busy()}
        onClick={async () => {
          setBusy(true);
          try {
            const text = await pullClipboard(props.node);
            if (text) toast(t("clipboard.copied"), "ok");
            else toast(t("clipboard.nothing", { name: peerName(props.node) }), "info");
          } catch (e) {
            toast(friendlyError(e), "error");
          } finally {
            setBusy(false);
          }
        }}
      >
        <Icon name="get-clip" size={16} />
        {busy() ? t("clipboard.getting") : t("clipboard.get")}
      </button>
      <button class="btn btn-soft btn-sm" onClick={() => quickSendClipboard(props.node)}>
        <Icon name="send-clip" size={16} />
        {t("clipboard.sendText")}
      </button>
      <button
        class="btn btn-soft btn-sm"
        disabled={sendingPicture()}
        onClick={async () => {
          setSendingPicture(true);
          try {
            const r = await commands.sendClipboardImage(props.node);
            if (r.status === "error") toast(friendlyError(r.error), "error");
            else toast(t("clipboard.pictureSent", { name: peerName(props.node) }), "ok");
          } catch (e) {
            toast(friendlyError(e), "error");
          } finally {
            setSendingPicture(false);
          }
        }}
      >
        <Icon name="image-up" size={16} />
        {sendingPicture() ? t("clipboard.sending") : t("clipboard.sendPicture")}
      </button>
      </div>
      <SwitchRow
        label={t("clipboard.sync")}
        hint={t("clipboard.syncAll")}
        checked={state.clipSync}
        onChange={(on) => setClipSync(on)}
      />
      {/* One list: the kept history below has its own; this short one only
          shows while that history is off. */}
      <Show when={!clipKept() && state.clipHistory.length}>
        <div class="row">
          <span class="small grow">{t("clipboard.recent")}</span>
          <button
            class="btn btn-ghost btn-sm btn-icon btn-danger-ghost"
            aria-label={t("clipboard.clearLabel")}
            title={t("clipboard.clearLabel")}
            onClick={async () => {
              if (await askConfirm({ title: t("clipboard.clearTitle"), action: t("clipboard.clear") })) clearClipHistory();
            }}
          >
            <Icon name="remove" size={16} />
          </button>
        </div>
        <ul class="clip-history">
          <For each={state.clipHistory.slice(0, 8)}>
            {(e) => (
              <li class="clip-entry">
                <div class="grow clip-text">
                  <span class="clip-value">{e.text}</span>
                  <span class="muted small">{e.from ? peerName(e.from) : t("clipboard.fromHere")}</span>
                </div>
                <button
                  class="btn btn-ghost btn-sm"
                  aria-label={t("clipboard.copyLabel")}
                  onClick={() =>
                    copyText(e.text)
                      .then(() => toast(t("clipboard.copied"), "ok"))
                      .catch((err) => toast(friendlyError(err), "error"))
                  }
                >
                  <Icon name="clipboard" />
                  {t("clipboard.copy")}
                </button>
              </li>
            )}
          </For>
        </ul>
        <p class="muted small">{t("clipboard.recentHint")}</p>
      </Show>
    </article>
  );
}

/** See the device's screen: watched while it shows (renewed before the 25 s
 *  watch runs out); snapshots arrive as `screen-frame` events and are
 *  drawn on a canvas (never kept). A phone asks its owner first, every time
 *  (Android's own prompt), or offers its screen itself (`screen-offer`:
 *  then this starts by itself). On a computer that takes input, clicks,
 *  scrolls and typing go to it; on a phone, with Control on here and
 *  "Allow control" on at the phone, presses become taps and swipes. */
/** The most a screen picture zooms in (4×). */
const ZOOM_MAX = 4;


/** The WebCodecs codec name ("avc1.PPCCLL") for an H.264 key frame in
 *  Annex B, from its SPS (profile, constraints, level); null without one. */
function avcCodec(b: Uint8Array): string | null {
  for (let i = 0; i + 4 < b.length; i++) {
    if (b[i] === 0 && b[i + 1] === 0 && b[i + 2] === 1 && (b[i + 3] & 0x1f) === 7 && i + 6 < b.length) {
      const hex = (x: number) => x.toString(16).padStart(2, "0");
      return `avc1.${hex(b[i + 4])}${hex(b[i + 5])}${hex(b[i + 6])}`;
    }
  }
  return null;
}

function ScreenTile(props: { node: string }) {
  const [watching, setWatching] = createSignal(false);
  const [hasFrame, setHasFrame] = createSignal(false);
  // No picture for a while: "lost" once there was one, "no answer" before
  // the first. [connecting]: the link is still coming up. [paused]: the
  // window was hidden, so the watch was let go.
  const [stale, setStale] = createSignal(false);
  // The other side said it stopped sharing (not a lost link).
  const [ended, setEnded] = createSignal(false);
  const [noAnswer, setNoAnswer] = createSignal(false);
  const [connecting, setConnecting] = createSignal(false);
  const [paused, setPaused] = createSignal(false);
  // The last picture's time, and when the watch began (both ms).
  let lastFrame = 0;
  let began = 0;
  let watchdog: ReturnType<typeof setInterval> | undefined;
  /** A hint for a few seconds on entering full screen with control. */
  const [fullBanner, setFullBanner] = createSignal(false);
  let bannerTimer: ReturnType<typeof setTimeout> | undefined;
  const [fullOn, setFullOn] = createSignal(false);
  const full = fullOn;
  // Full screen and "Use the full height": the stage moves onto <body>
  // meanwhile (a marker keeps its place), so nothing on the page around it
  // (a card's blur or rising animation, the tab's own box, the page's
  // scroll) can hold it inside the page, cut it or draw over it; it goes
  // back before the page changes it again.
  let stageHome: Comment | undefined;
  let outside: HTMLDivElement | undefined;
  const placeStage = (out: boolean) => {
    if (out && stage && !stageHome && stage.parentNode) {
      stageHome = document.createComment("screen stage");
      stage.parentNode.insertBefore(stageHome, stage);
      document.body.appendChild(stage);
      outside = stage;
    } else if (!out && stageHome) {
      // Back in its place; one the page has already let go of (watching
      // stopped meanwhile) is dropped instead of coming back.
      if (outside && stageHome.parentNode && outside === stage && watching()) stageHome.replaceWith(outside);
      else outside?.remove();
      stageHome.remove();
      stageHome = undefined;
      outside = undefined;
    }
  };
  const tallOut = () => tall() && tallH() > 0 && watching();
  const setFull = (on: boolean) => {
    placeStage(on || tallOut());
    setFullOn(on);
  };
  onCleanup(() => {
    setFullOn(false);
    placeStage(false);
  });
  /** Full screen's floating bar stays out (pinned) or slides away. */
  const [barPinned, setBarPinned] = createSignal(localStorage.getItem("screen.barPinned") === "1");
  createEffect(() => localStorage.setItem("screen.barPinned", barPinned() ? "1" : "0"));
  // "Control" (a phone's screen): kept per device between shares.
  const controlKey = `screen.control.${props.node}`;
  if (import.meta.env.MODE === "mock" && new URLSearchParams(location.search).has("control")) localStorage.setItem(controlKey, "1");
  const [control, setControlNow] = createSignal(localStorage.getItem(controlKey) === "1");
  const setControl = (on: boolean) => {
    setControlNow(on);
    localStorage.setItem(controlKey, on ? "1" : "0");
  };
  // The picture's zoom (1: fits) and whether it's wider than tall (a phone
  // turned sideways, or a computer): wide pictures take the page's width.
  const [zoom, setZoom] = createSignal(1);
  // The picture asked for (the gear): its quality, and how often one comes.
  // Kept between visits, for every device alike.
  const [quality, setQuality] = createSignal(localStorage.getItem("screen.quality") ?? "medium");
  const [speed, setSpeed] = createSignal(localStorage.getItem("screen.speed") ?? "normal");
  const [showPicture, setShowPicture] = createSignal(false);
  const choose = (what: "quality" | "speed", v: string) => {
    (what === "quality" ? setQuality : setSpeed)(v);
    localStorage.setItem(`screen.${what}`, v);
    // Asked for at once, not at the next renewal.
    if (watching()) watch(true).catch(() => {});
  };
  const [landscape, setLandscape] = createSignal(false);
  // "Use the full height": the picture as tall as the page's visible area
  // (below the tools), kept between visits. [tallH]: that height, measured.
  // Mock UI only: `?tall=1` (screenshots).
  if (import.meta.env.MODE === "mock" && new URLSearchParams(location.search).has("tall")) localStorage.setItem("screen.tall", "1");
  const [tall, setTall] = createSignal(localStorage.getItem("screen.tall") === "1");
  const [tallH, setTallH] = createSignal(0);
  // It covers the page's whole area (top of the window to the bottom, the
  // sidebar left in view): [tallLeft] is where that area starts.
  const [tallLeft, setTallLeft] = createSignal(0);
  let tallObserver: ResizeObserver | undefined;
  const measureTall = () => {
    if (!stage) return;
    // The stage may already be on <body>: the page's area is <main>.
    const area = stage.closest("main") ?? document.querySelector<HTMLElement>("main.content") ?? document.documentElement;
    setTallLeft(Math.round(area.getBoundingClientRect().left));
    // Everything above and below the picture (tools, keys, a warning, the
    // stale note...), not just the tools: one left out pushed the picture
    // past the window, and its frame cut the top off.
    let around = 0;
    for (const c of Array.from(stage.children) as HTMLElement[]) {
      if (!c.classList.contains("screen-scroll")) around += c.offsetHeight + 8;
    }
    setTallH(Math.max(240, window.innerHeight - around - 32));
  };
  // Full height on: out onto <body> (as full screen); off: back in its tile.
  createEffect(() => {
    const out = full() || tallOut();
    placeStage(out);
  });
  const toggleTall = () => {
    const on = !tall();
    setTall(on);
    localStorage.setItem("screen.tall", on ? "1" : "0");
    if (on) measureTall();
  };
  {
    const onResize = () => tall() && measureTall();
    window.addEventListener("resize", onResize);
    // The sidebar collapsing or expanding moves the page's left edge.
    tallObserver = new ResizeObserver(onResize);
    const onKey = (e: KeyboardEvent) => {
      // Not an Esc the picture already used (Back on a phone or TV).
      if (e.key === "Escape" && !e.defaultPrevented && tall() && !full()) toggleTall();
    };
    window.addEventListener("keydown", onKey);
    onCleanup(() => {
      window.removeEventListener("resize", onResize);
      window.removeEventListener("keydown", onKey);
      tallObserver?.disconnect();
    });
  }
  let canvas: HTMLCanvasElement | undefined;
  let scroller: HTMLDivElement | undefined;
  /** The picture's width at zoom 1, measured as it leaves 1. */
  let fitWidth = 0;
  // Full screen covers the page: Tab stays inside it, the Exit button takes
  // focus, and focus goes back to "Full screen" (or Show/Stop) after.
  let stage: HTMLDivElement | undefined;
  let exitFullButton: HTMLButtonElement | undefined;
  let toggleButton: HTMLButtonElement | undefined;
  let restoreFull: (() => void) | undefined;
  const enterFull = () => {
    restoreFull = rememberFocus();
    setFull(true);
    // Controlling: keys go on to the computer (Shift+Esc leaves).
    focusSoon(() => (controls() || phoneControl() ? canvas : exitFullButton));
    // Say once how to get the keyboard back and where the tools are.
    if (controls()) {
      setFullBanner(true);
      clearTimeout(bannerTimer);
      bannerTimer = setTimeout(() => setFullBanner(false), 5000);
    }
  };
  const exitFull = () => {
    setFull(false);
    restoreFull?.();
    restoreFull = undefined;
  };
  let renew: ReturnType<typeof setInterval> | undefined;
  let poll: ReturnType<typeof setInterval> | undefined;
  let unlisten: (() => void)[] = [];

  const st = () => state.status[props.node];
  const isPhone = () => st()?.platform === "android";
  // A computer that takes input: clicks, scrolls and typing on the picture
  // go to it.
  const controls = () => !isPhone() && (st()?.actions.includes("input") ?? false);
  // A phone that takes taps: its helper is on and its owner allows control
  // from here (while it shares); and Control is on here.
  const phoneCanControl = () => isPhone() && !!st()?.screenSend && !!st()?.helper && !!st()?.screenControl;
  const phoneControl = () => phoneCanControl() && control();


  // One message after another, in order (each goes on its own thread
  // there otherwise).
  let sending: Promise<unknown> = Promise.resolve();
  const send = (events: object[]) =>
    (sending = sending.then(() =>
      commands.sendInput(props.node, JSON.stringify(events)).then((r) => {
        if (r.status === "error") toast(friendlyError(r.error), "error");
      }),
    ));
  const spot = (v: number, size: number) => Math.max(0, Math.min(10000, Math.round((v / Math.max(1, size)) * 10000)));
  // Drag and hover: a device whose status lists "pointer" takes a button
  // going down and up with the pointer's spots in between. Older ones get
  // whole clicks (and a phone, taps and swipes).
  const takesPointer = () => st()?.actions.includes("pointer") ?? false;
  const clickAt = (e: MouseEvent, button: "left" | "right") => {
    if (!controls() || takesPointer() || stale()) return;
    // The end of a drag that moved the picture, not a click.
    if (panned) {
      panned = false;
      return;
    }
    e.preventDefault();
    const el = e.currentTarget as HTMLCanvasElement;
    el.focus();
    lone = undefined;
    // With the keys held here (Ctrl+click, Shift+click).
    const mods = held.map(code);
    send([
      { kind: "point", x: spot(e.offsetX, el.clientWidth), y: spot(e.offsetY, el.clientHeight) },
      ...mods.map((c) => ({ kind: "key_code", code: c, down: true })),
      { kind: "click", button },
      ...[...mods].reverse().map((c) => ({ kind: "key_code", code: c, down: false })),
    ]);
  };
  // A phone has no wheel: a burst of wheel or trackpad movement becomes one
  // swipe from under the pointer, the other way (scrolling down drags the
  // page up), sent once it pauses.
  let wheelAcc = { dx: 0, dy: 0, x: 5000, y: 5000 };
  let wheelTimer: ReturnType<typeof setTimeout> | undefined;
  const flushWheel = () => {
    wheelTimer = undefined;
    const { dx, dy, x, y } = wheelAcc;
    if (!canvas || !phoneControl()) return;
    const along = (v: number, size: number) => (v / Math.max(1, size)) * 10000 * 1.2;
    const clamp = (v: number) => Math.max(0, Math.min(10000, Math.round(v)));
    const toX = clamp(x - along(dx, canvas.clientWidth));
    const toY = clamp(y - along(dy, canvas.clientHeight));
    // Past the phone's tap slop (PRESS_SLOP), so it lands as a swipe.
    // (Kept until then, so a slow scroll adds up.)
    if (Math.abs(toX - x) <= 200 && Math.abs(toY - y) <= 200) return;
    wheelAcc = { dx: 0, dy: 0, x, y };
    commands.phoneTouch(props.node, x, y, toX, toY, 250).then((r) => {
      if (r.status === "error") toast(friendlyError(r.error), "error");
    });
  };
  // Zoom: the point under the pointer (or the middle) stays put.
  const zoomTo = (next: number, at?: { x: number; y: number }) => {
    const z0 = zoom();
    const z1 = Math.max(1, Math.min(ZOOM_MAX, Math.round(next * 100) / 100));
    if (!canvas || !scroller || z1 === z0) return;
    if (z0 === 1) fitWidth = canvas.clientWidth;
    const box = scroller.getBoundingClientRect();
    const px = at ? at.x - box.left : box.width / 2;
    const py = at ? at.y - box.top : box.height / 2;
    const cx = scroller.scrollLeft + px;
    const cy = scroller.scrollTop + py;
    setZoom(z1);
    const el = scroller;
    requestAnimationFrame(() => {
      el.scrollLeft = (cx * z1) / z0 - px;
      el.scrollTop = (cy * z1) / z0 - py;
    });
  };
  const zoomStep = (dir: 1 | -1) => zoomTo(dir > 0 ? zoom() * 1.25 : zoom() / 1.25);
  createEffect(() => {
    if (!watching()) setZoom(1);
  });
  // Zoomed in: dragging moves the picture. While controlling, a plain
  // drag goes to the device, so it's a drag with Space held, or with the
  // middle button.
  let pan: { x: number; y: number; left: number; top: number } | undefined;
  let spaceHeld = false;
  let panned = false;
  const panning = (e: PointerEvent) =>
    zoom() > 1 &&
    (e.button === 1 || (e.button === 0 && (spaceHeld || (!controls() && !phoneControl()))));
  const panDown = (e: PointerEvent) => {
    panned = false;
    if (!scroller || !panning(e)) return;
    e.preventDefault();
    (e.currentTarget as HTMLElement).setPointerCapture(e.pointerId);
    pan = { x: e.clientX, y: e.clientY, left: scroller.scrollLeft, top: scroller.scrollTop };
    panned = true;
  };
  const panMove = (e: PointerEvent) => {
    if (!pan || !scroller) return;
    scroller.scrollLeft = pan.left - (e.clientX - pan.x);
    scroller.scrollTop = pan.top - (e.clientY - pan.y);
  };
  // Turn the phone sideways, or back upright (its screen_settings action;
  // it needs "Modify system settings", which the phone asks for).
  const canRotate = () => isPhone() && (st()?.actions.includes("screen_settings") ?? false);
  const rotate = () => {
    if (st()?.writeSettings === false) toast(t("phoneScreen.rotateNeedsAllow", { name: peerName(props.node) }), "info");
    runAction(props.node, "screen_settings", { orientation: landscape() ? "portrait" : "landscape" })
      .then(() => requestStatus(props.node).catch(() => {}))
      .catch((err) => {
        if (st()?.writeSettings !== false) toast(friendlyError(err), "error");
      });
  };

  let scrollAcc = { dx: 0, dy: 0 };
  let scrollTimer: ReturnType<typeof setTimeout> | undefined;
  const wheel = (e: WheelEvent) => {
    lone = undefined;
    // A trackpad pinch (or Ctrl + wheel) zooms the picture.
    if (e.ctrlKey) {
      e.preventDefault();
      const unit = e.deltaMode === 1 ? 40 : 1;
      zoomTo(zoom() * Math.exp((-e.deltaY * unit) / 100), { x: e.clientX, y: e.clientY });
      return;
    }
    // Zoomed in, Shift + scroll moves the picture (also while controlling).
    if (e.shiftKey && zoom() > 1 && scroller) {
      e.preventDefault();
      const unit = e.deltaMode === 1 ? 40 : 1;
      // Shift turns a mouse wheel's vertical scroll sideways on some systems.
      scroller.scrollLeft += (e.deltaX || 0) * unit;
      scroller.scrollTop += (e.deltaX ? 0 : e.deltaY) * unit;
      return;
    }
    if (phoneControl()) {
      e.preventDefault();
      const el = e.currentTarget as HTMLCanvasElement;
      // Lines (a mouse wheel on some systems) count as about 40 pixels.
      const unit = e.deltaMode === 1 ? 40 : 1;
      if (!wheelTimer) {
        // Away from the edges, where a swipe is the phone's own gesture
        // (notifications, Home, Back).
        const inner = (v: number) => Math.max(1000, Math.min(9000, v));
        wheelAcc.x = inner(spot(e.offsetX, el.clientWidth));
        wheelAcc.y = inner(spot(e.offsetY, el.clientHeight));
      }
      wheelAcc.dx += e.deltaX * unit;
      wheelAcc.dy += e.deltaY * unit;
      // Not put off by more events: a long scroll moves as it goes.
      wheelTimer ??= setTimeout(flushWheel, 250);
      return;
    }
    if (!controls()) return;
    e.preventDefault();
    // Wheel events come faster than the other side needs: one message per 8 ms.
    scrollAcc.dx += e.deltaX;
    scrollAcc.dy += e.deltaY;
    scrollTimer ??= setTimeout(() => {
      scrollTimer = undefined;
      const dx = Math.round(scrollAcc.dx);
      const dy = Math.round(scrollAcc.dy);
      scrollAcc = { dx: 0, dy: 0 };
      if (dx || dy) send([{ kind: "scroll", dx, dy }]);
    }, 8);
  };
  // This keyboard, all of it, on the other computer: every key as its HID
  // code, each press whole in one message (the modifiers held down, the key
  // down and up, the modifiers up), so nothing stays held there and a held
  // key repeats. Plain typing (nothing but Shift held) goes as text, so the
  // letters come out the same whatever the two keyboard layouts.
  const held: number[] = [];
  let lone: number | undefined; // a modifier pressed with no other key yet
  let swapMods = true;
  // Read again each time the picture takes the keyboard (the setting may
  // have changed meanwhile).
  const readSwap = () => commands.kvmSettings().then((s) => (swapMods = s.swap_mods), () => {});
  readSwap();
  const toMac = () => st()?.platform === "macos";
  const code = (hid: number) => mapped(hid, HERE_MAC, toMac(), swapMods);
  const pressKey = (hid: number) => {
    const mods = held.map(code);
    send([
      ...mods.map((c) => ({ kind: "key_code", code: c, down: true })),
      ...(hid ? [{ kind: "key_code", code: code(hid), down: true }, { kind: "key_code", code: code(hid), down: false }] : []),
      ...mods.reverse().map((c) => ({ kind: "key_code", code: c, down: false })),
    ]);
  };
  // A phone or TV under control, the way scrcpy does it: typing goes into
  // its focused box (as text, so any layout works), Backspace, Enter, Esc
  // (Back) and the arrows as keys, and ⌘ (Ctrl elsewhere) shortcuts for its
  // buttons: H Home, B Back, S recent apps, N notifications, ↑ ↓ volume,
  // V pastes this computer's clipboard there.
  let pasted = false;
  // Only while its picture is live here: a share stopped, or one with
  // another computer, leaves this page's keys alone.
  const phoneKeys = () => phoneControl() && watching() && hasFrame() && !stale();
  const phoneKeyDown = (e: KeyboardEvent) => {
    if (e.isComposing || e.key === "Dead" || e.key === "Process") return;
    // AltGr (Windows and Linux layouts report Ctrl+Alt): a character, typed.
    const altGr = e.getModifierState("AltGraph");
    const mod = !altGr && (HERE_MAC ? e.metaKey : e.ctrlKey);
    if (mod && !e.altKey) {
      const k = e.key.toLowerCase();
      if (k === "v") {
        // The paste event brings the text (no prompt); if this window has
        // none to give, ask for the clipboard directly.
        pasted = false;
        setTimeout(() => {
          if (pasted) return;
          navigator.clipboard?.readText().then(pasteText, () => {});
        }, 150);
        return;
      }
      const btn: Record<string, string> = { h: "home", b: "back", s: "recents", n: "notifications" };
      if (btn[k]) {
        e.preventDefault();
        flushTyped();
        const key = btn[k];
        sending = sending.then(() => runAction(props.node, "key", { key }).catch((err) => toast(friendlyError(err), "error")));
        return;
      }
      if (e.key === "ArrowUp" || e.key === "ArrowDown") {
        e.preventDefault();
        const step = e.key === "ArrowUp" ? 1 : -1;
        sending = sending.then(() => runAction(props.node, "volume", { step }).catch(() => {}));
        return;
      }
      // Other shortcuts stay this window's (⌘W, ⌘Q, ⌘Tab...).
      return;
    }
    if (!altGr && (e.ctrlKey || e.metaKey)) return;
    const keys: Record<string, string> = {
      Enter: "enter", NumpadEnter: "enter", Backspace: "backspace", Escape: "esc",
      ArrowLeft: "left", ArrowRight: "right", ArrowUp: "up", ArrowDown: "down",
    };
    // Shift+Esc lets go of the keyboard (and leaves full screen), as for a computer.
    if (e.code === "Escape" && e.shiftKey) {
      e.preventDefault();
      e.stopPropagation();
      flushTyped();
      if (full()) exitFull();
      else canvas?.blur();
      keysHere = false;
      return;
    }
    const key = keys[e.code];
    if (key) {
      // Taken here (Esc is Back there: it doesn't also leave full screen).
      e.preventDefault();
      e.stopPropagation();
      flushTyped();
      send([{ kind: "key", key }]);
      return;
    }
    if (e.key.length === 1 || [...e.key].length === 1) {
      e.preventDefault();
      typed += e.key;
      // Typed fast, letters go together (one message, in order).
      typedTimer ??= setTimeout(flushTyped, 30);
    }
  };
  let typed = "";
  let typedTimer: ReturnType<typeof setTimeout> | undefined;
  /** Send the letters still waiting (before any key, paste, shortcut or tap). */
  const flushTyped = () => {
    clearTimeout(typedTimer);
    typedTimer = undefined;
    const text = typed;
    typed = "";
    if (text) send([{ kind: "text", text }]);
  };
  const pasteText = (text: string) => {
    pasted = true;
    flushTyped();
    const clean = text.replace(/\r\n?/g, "\n");
    if (!clean) return;
    // Lines as text with Enter between them, 500 characters an event (whole
    // characters: an emoji isn't cut in two), 64 events a message.
    const events: object[] = [];
    clean.split("\n").forEach((line, i) => {
      if (i) events.push({ kind: "key", key: "enter" });
      const chars = [...line];
      for (let at = 0; at < chars.length; at += 500) events.push({ kind: "text", text: chars.slice(at, at + 500).join("") });
    });
    for (let at = 0; at < events.length; at += 64) send(events.slice(at, at + 64));
  };
  const phonePaste = (e: ClipboardEvent) => {
    if (!phoneKeys()) return;
    e.preventDefault();
    pasteText(e.clipboardData?.getData("text/plain") ?? "");
  };

  // Under control, the TV or phone has the keyboard from the start (no
  // click on the picture first), and keeps it while you use the buttons
  // around it; a text box here keeps its own typing, and Shift+Esc lets go.
  let keysHere = true;
  createEffect(
    on(phoneKeys, (on) => {
      if (!on) return;
      keysHere = true;
      queueMicrotask(() => canvas?.focus({ preventScroll: true }));
    }),
  );
  const editable = (el: Element | null) =>
    !!el && (el instanceof HTMLInputElement || el instanceof HTMLTextAreaElement || el instanceof HTMLSelectElement || (el as HTMLElement).isContentEditable);
  const pageKeyDown = (e: KeyboardEvent) => {
    if (!phoneKeys() || !keysHere || e.defaultPrevented) return;
    const at = document.activeElement;
    // The picture's own handler has it; text boxes and other dialogs keep
    // theirs (the full-screen stage is this one's).
    if (at === canvas || editable(at)) return;
    const dlg = at?.closest("dialog, [role=dialog]");
    if (dlg && dlg !== stage) return;
    // A focused button keeps Enter, Space and Tab (it's what pressing it means).
    if (at instanceof HTMLButtonElement && (e.key === "Enter" || e.key === " " || e.key === "Tab")) return;
    phoneKeyDown(e);
  };
  window.addEventListener("keydown", pageKeyDown);
  onCleanup(() => {
    window.removeEventListener("keydown", pageKeyDown);
    clearTimeout(typedTimer);
  });

  const keyDown = (e: KeyboardEvent) => {
    if (phoneControl()) {
      if (!phoneKeys()) return;
      keysHere = true;
      return phoneKeyDown(e);
    }
    if (!controls()) return;
    const media = MEDIA[e.code];
    if (media) {
      e.preventDefault();
      runAction(props.node, "media", { key: media }).catch(() => {});
      return;
    }
    // Shift+Esc is kept here: it leaves full screen and lets go of the
    // keyboard (everything else, Esc and Tab too, goes to the computer).
    if (e.code === "Escape" && e.shiftKey && !e.ctrlKey && !e.altKey && !e.metaKey) {
      e.preventDefault();
      e.stopPropagation();
      keysLost();
      if (full()) exitFull();
      else (e.currentTarget as HTMLElement).blur();
      return;
    }
    // A dead key or an input method composing: the letter it makes comes
    // with the next key, as text.
    if (e.isComposing || e.key === "Dead" || e.key === "Process") {
      lone = undefined;
      return;
    }
    const hid = hidOf(e.code);
    if (hid === undefined) {
      lone = undefined;
      return;
    }
    // Taken here: not this window's shortcuts, Tab or leaving full screen.
    e.preventDefault();
    e.stopPropagation();
    if (isModifier(hid)) {
      if (!held.includes(hid)) held.push(hid);
      if (!e.repeat) lone = hid;
      return;
    }
    lone = undefined;
    // A character typed with AltGr (Windows and Linux layouts: @, €, {) or
    // Option on a Mac (é, ñ, and @ on many layouts) is text too; Alt with
    // a plain letter or digit stays a shortcut.
    const altTyped =
      e.getModifierState("AltGraph") || (HERE_MAC && e.altKey && !e.ctrlKey && !/^[a-z0-9]$/i.test(e.key));
    const plain = !e.ctrlKey && !e.metaKey && !e.altKey;
    const typing = (plain || (altTyped && !e.metaKey)) && e.key.length === 1 && !e.code.startsWith("Numpad");
    if (typing) send([{ kind: "text", text: e.key }]);
    else pressKey(hid);
  };
  const keyUp = (e: KeyboardEvent) => {
    if (!controls()) return;
    const hid = hidOf(e.code);
    if (hid === undefined || !isModifier(hid)) return;
    e.preventDefault();
    const i = held.indexOf(hid);
    if (i >= 0) held.splice(i, 1);
    // A modifier on its own (the Windows key opens Start).
    if (lone === hid) {
      lone = undefined;
      const c = code(hid);
      send([{ kind: "key_code", code: c, down: true }, { kind: "key_code", code: c, down: false }]);
    }
  };
  const keysLost = () => {
    held.length = 0;
    lone = undefined;
  };

  /** A phone: where a press went down (not yet a drag). */
  let press: { x: number; y: number; at: number } | undefined;
  type Spot = { x: number; y: number };
  type MouseName = "left" | "right" | "middle";
  const spotAt = (e: PointerEvent): Spot => {
    const el = e.currentTarget as HTMLCanvasElement;
    return { x: spot(e.offsetX, el.clientWidth), y: spot(e.offsetY, el.clientHeight) };
  };
  // Spots are lossy: only the newest one waiting goes, and in order with
  // the button messages (which carry their own spot).
  let nextSpot: Spot | undefined;
  const sendSpot = (s: Spot) => {
    const queued = nextSpot !== undefined;
    nextSpot = s;
    if (queued) return;
    sending = sending.then(async () => {
      const p = nextSpot;
      nextSpot = undefined;
      // A lost spot isn't worth a toast; the next one follows.
      if (p) await commands.sendPointer(props.node, p.x, p.y).catch(() => {});
    });
  };
  let lastSpot: Spot = { x: 0, y: 0 };
  let spotSentAt = 0;
  let settleTimer: ReturnType<typeof setTimeout> | undefined;
  // The newest spot may be the one throttled away or lost: once the pointer
  // rests, it goes again.
  const settle = (times: number) => {
    settleTimer = setTimeout(() => {
      sendSpot(lastSpot);
      if (times > 1) settle(times - 1);
    }, 30);
  };
  /** When this window last moved the pointer (echoes of it are older). */
  let movedAt = 0;
  const pointTo = (s: Spot) => {
    lastSpot = s;
    // Drawn here at once, not when the computer says where it went.
    if (controls() && pointer) {
      pointer = s;
      movedAt = performance.now();
      schedulePointer();
    }
    if (performance.now() - spotSentAt >= 16) {
      spotSentAt = performance.now();
      sendSpot(s);
    }
    clearTimeout(settleTimer);
    settle(2);
  };
  /** The button held on the other device (a drag), with the keys held. */
  let holding: { button: MouseName; mods: number[] } | undefined;
  let keepHeld: ReturnType<typeof setInterval> | undefined;
  const holdDown = (button: MouseName, at: Spot) => {
    const mods = controls() ? held.map(code) : [];
    holding = { button, mods };
    lone = undefined;
    lastSpot = at;
    nextSpot = undefined;
    send([
      { kind: "point", ...at },
      ...mods.map((c) => ({ kind: "key_code", code: c, down: true })),
      { kind: "button", button, down: true },
    ]);
    // The other side lets go by itself if it hears nothing for a while.
    keepHeld = setInterval(() => sendSpot(lastSpot), 1000);
  };
  // A phone's press still waiting to become a drag (or a tap).
  let holdTimer: ReturnType<typeof setTimeout> | undefined;
  const releaseHeld = () => {
    clearTimeout(holdTimer);
    clearTimeout(settleTimer);
    press = undefined;
    const h = holding;
    if (!h) return;
    holding = undefined;
    clearInterval(keepHeld);
    nextSpot = undefined;
    const events = [
      { kind: "point", ...lastSpot },
      { kind: "button", button: h.button, down: false },
      ...[...h.mods].reverse().map((c) => ({ kind: "key_code", code: c, down: false })),
    ];
    // Quietly: with the link gone the other side has let go already.
    sending = sending.then(() => commands.sendInput(props.node, JSON.stringify(events)).catch(() => {}));
  };
  const BUTTON_BIT: Record<MouseName, number> = { left: 1, right: 2, middle: 4 };
  const mouseDown = (e: PointerEvent) => {
    if (!controls() || !takesPointer() || stale() || panning(e) || holding) return;
    // Ctrl+click on a Mac is a right-click.
    const button: MouseName | undefined =
      e.button === 2 || (HERE_MAC && e.ctrlKey && e.button === 0)
        ? "right"
        : (["left", "middle"] as const)[e.button];
    if (!button) return;
    e.preventDefault();
    const el = e.currentTarget as HTMLCanvasElement;
    el.focus({ preventScroll: true });
    el.setPointerCapture(e.pointerId);
    holdDown(button, spotAt(e));
    pointTo(lastSpot);
  };
  /** A phone's press that moved or stayed: a finger down there, dragging. */
  const startDrag = () => {
    if (!press || holding || !phoneControl()) return;
    clearTimeout(holdTimer);
    flushTyped();
    holdDown("left", press);
  };
  const dragMove = (e: PointerEvent) => {
    if (holding) {
      // Let go outside the window, or another button still down.
      const bit = controls() ? BUTTON_BIT[holding.button] : 1;
      // (Ctrl+click reports the left button for a right one.)
      if (!(e.buttons & bit) && !(HERE_MAC && e.ctrlKey && e.buttons & 1)) return releaseHeld();
      return pointTo(spotAt(e));
    }
    if (press) {
      if (!takesPointer()) return;
      const at = spotAt(e);
      // Past the phone's tap slop (PRESS_SLOP): a drag, not a tap.
      if (Math.abs(at.x - press.x) <= 150 && Math.abs(at.y - press.y) <= 150) return;
      startDrag();
      return pointTo(at);
    }
    // Hover.
    if (controls() && takesPointer() && !stale() && !pan && !spaceHeld && !e.buttons) pointTo(spotAt(e));
  };
  const dragUp = (e: PointerEvent) => {
    if (!holding) return pressUp(e);
    lastSpot = spotAt(e);
    releaseHeld();
  };
  // Nothing stays held when this window or the control goes away.
  window.addEventListener("blur", releaseHeld);
  onCleanup(() => window.removeEventListener("blur", releaseHeld));
  createEffect(() => {
    if (stale() || !(controls() || phoneControl())) releaseHeld();
  });

  // A phone: where a press went down; it becomes a tap, long press or
  // swipe when it comes up (the backend decides which), unless it turns
  // into a drag first.
  const pressDown = (e: PointerEvent) => {
    lone = undefined;
    // Ctrl+click on a Mac is a right-click (Back), not also a tap.
    if (!phoneControl() || e.button !== 0 || (HERE_MAC && e.ctrlKey) || (spaceHeld && zoom() > 1)) return;
    e.preventDefault();
    const el = e.currentTarget as HTMLCanvasElement;
    // It takes the keyboard from here on (typing goes to the phone).
    el.focus({ preventScroll: true });
    el.setPointerCapture(e.pointerId);
    press = { ...spotAt(e), at: performance.now() };
    // Held still this long (LONG_PRESS_MS): the finger goes down there.
    clearTimeout(holdTimer);
    if (takesPointer()) holdTimer = setTimeout(startDrag, 500);
  };
  const pressUp = (e: PointerEvent) => {
    clearTimeout(holdTimer);
    const p = press;
    press = undefined;
    if (!p || !phoneControl()) return;
    const el = e.currentTarget as HTMLCanvasElement;
    const ms = Math.round(performance.now() - p.at);
    const x2 = spot(e.offsetX, el.clientWidth);
    const y2 = spot(e.offsetY, el.clientHeight);
    // After any letters still waiting, in order.
    flushTyped();
    sending = sending.then(() =>
      commands.phoneTouch(props.node, p.x, p.y, x2, y2, ms).then((r) => {
        if (r.status === "error") toast(friendlyError(r.error), "error");
      }),
    );
  };
  const phoneKey = (key: "back" | "home" | "recents") =>
    runAction(props.node, "key", { key }).catch((err) => toast(friendlyError(err), "error"));

  // What is drawn next: the newest picture or video frame only (one that
  // arrives before the next display frame replaces it, and is let go), drawn
  // once per display frame.
  let latest = 0;
  let pending: ImageBitmap | VideoFrame | undefined;
  let raf = 0;
  const release = (pic: ImageBitmap | VideoFrame | undefined) => pic?.close();
  const stats = videoStats(props.node);
  onCleanup(() => stats.stop());
  const flush = () => {
    raf = 0;
    const pic = pending;
    pending = undefined;
    if (!pic) return;
    const w = pic instanceof VideoFrame ? pic.displayWidth : pic.width;
    const h = pic instanceof VideoFrame ? pic.displayHeight : pic.height;
    if (!canvas) return release(pic);
    if (canvas.width !== w || canvas.height !== h) {
      // Turned: zoom starts again from fitting.
      const turned = canvas.width > canvas.height !== w > h;
      canvas.width = w;
      canvas.height = h;
      setLandscape(w > h);
      if (turned) setZoom(1);
    }
    canvas.getContext("2d")?.drawImage(pic, 0, 0);
    // A video frame carries its send time as its timestamp (µs).
    if (pic instanceof VideoFrame) stats.drawn(pic.timestamp / 1000);
    release(pic);
    rebuilt = false;
    undrawnSince = 0;
    lastFrame = Date.now();
    if (stale()) setStale(false);
    if (ended()) setEnded(false);
    if (!hasFrame()) setHasFrame(true);
    placePointer();
  };
  /** Show a picture or a video frame (the one waiting, if any, is let go). */
  const show = (pic: ImageBitmap | VideoFrame) => {
    if (pending instanceof VideoFrame) stats.replaced();
    release(pending);
    pending = pic;
    if (!raf) raf = requestAnimationFrame(flush);
  };
  // The computer's pointer: the pictures leave it out and say where it is
  // apart (`screen-cursor`, many times a second); an element over the
  // picture, moved without drawing the picture again.
  let pointer: { x: number; y: number } | undefined;
  let pointerEl: HTMLDivElement | undefined;
  let pointerRaf = 0;
  const placePointer = () => {
    pointerRaf = 0;
    if (!pointerEl) return;
    if (!pointer || !canvas || !canvas.width) {
      pointerEl.style.display = "none";
      return;
    }
    // Canvas pixels to the picture's size on screen.
    const k = canvas.clientWidth / canvas.width;
    const size = Math.max(14, canvas.width / 70) * k * 1.2;
    pointerEl.style.display = "block";
    pointerEl.style.width = `${size}px`;
    pointerEl.style.height = `${size}px`;
    pointerEl.style.transform = `translate(${canvas.offsetLeft + (pointer.x / 10000) * canvas.clientWidth}px, ${
      canvas.offsetTop + (pointer.y / 10000) * canvas.clientHeight
    }px)`;
  };
  const schedulePointer = () => {
    if (!pointerRaf) pointerRaf = requestAnimationFrame(placePointer);
  };
  // Zooming or resizing moves the picture under the pointer.
  createEffect(() => {
    zoom();
    schedulePointer();
  });
  // The canvas comes and goes with the watch.
  const ro = typeof ResizeObserver === "undefined" ? undefined : new ResizeObserver(schedulePointer);
  onCleanup(() => ro?.disconnect());
  const setCanvas = (el: HTMLCanvasElement) => {
    canvas = el;
    ro?.observe(el);
  };
  const draw = (jpeg: Uint8Array) => {
    const n = ++latest;
    createImageBitmap(new Blob([jpeg as BlobPart], { type: "image/jpeg" })).then(
      (bmp) => (n !== latest || !watching() ? bmp.close() : show(bmp)),
      () => {},
    );
  };

  // A phone's (or a Linux computer's) screen as video (H.264), decoded by the system's own decoder
  // (WebCodecs). Each frame builds on the one before: after a gap, or
  // before the first key frame, wait for a key frame and ask for one.
  // Claimed only when this system's decoder takes H.264 (WebKitGTK and
  // some Windows systems have WebCodecs but no H.264); after decoding fails
  // again and again with no picture, snapshots instead.
  let videoBroken = false;
  let videoErrors = 0;
  let decodedAny = false;
  const playsVideo = () => !videoBroken && H264_OK();
  let decoder: VideoDecoder | undefined;
  let decoderCodec = "";
  let lastSeq = -1;
  let needKey = true;
  let askedKeyAt = 0;
  let askStreak = 0;
  const askKey = () => {
    const now = Date.now();
    // Asking again after 500 ms, then 1 s, then 2 s while key frames don't
    // come: faster asking only makes the sender's frames bigger.
    const wait = askStreak >= 4 ? 2000 : askStreak >= 2 ? 1000 : 500;
    if (now - askedKeyAt < wait) return;
    askedKeyAt = now;
    askStreak++;
    stats.keyAsked();
    commands.screenAskKeyFrame(props.node).catch(() => {});
  };
  const closeDecoder = () => {
    if (decoder && decoder.state !== "closed") decoder.close();
    decoder = undefined;
    decoderCodec = "";
    needKey = true;
    lastSeq = -1;
    askStreak = 0;
  };
  // When video last arrived, and whether the decoder was already rebuilt for
  // the picture that stopped.
  let videoAt = 0;
  // Since when frames have arrived with none drawn (0: the last one was). Not
  // the last drawn picture's time: a still screen sends nothing for minutes.
  let undrawnSince = 0;
  let rebuilt = false;
  // Frames arrive but none is drawn: a key frame at 2 s, a new decoder at 6 s
  // (at 8 s the watchdog says the picture is lost, as the camera does).
  const unstick = (now: number) => {
    const quiet = now - undrawnSince;
    if (!undrawnSince || now - videoAt > 2000 || quiet < 2000) return;
    if (quiet >= 6000 && !rebuilt) {
      rebuilt = true;
      closeDecoder();
    }
    askKey();
  };
  const playVideo = (f: { seq: number; key: boolean; sentAt: number; data: Uint8Array }) => {
    const now = Date.now();
    if (!undrawnSince || now - videoAt > 2000) undrawnSince = now;
    videoAt = now;
    stats.arrived(f.sentAt);
    // Late or repeated (seq counts mod 2^32): already past it. A key frame
    // always goes through (a new share starts counting again).
    if (!f.key && lastSeq >= 0 && (f.seq === lastSeq || ((f.seq - lastSeq) | 0) < 0)) return;
    if (f.key) askStreak = 0;
    const gap = lastSeq >= 0 && f.seq !== ((lastSeq + 1) >>> 0);
    if (gap) stats.lost(Math.max(0, ((f.seq - lastSeq) | 0) - 1));
    lastSeq = f.seq;
    if (gap) needKey = true;
    if (videoBroken) return;
    if (needKey && !f.key) {
      stats.skipped();
      return askKey();
    }
    // Behind: a delta now only adds delay. Skip to the next key frame.
    if (!f.key && decoder && decoder.decodeQueueSize > 2) {
      needKey = true;
      stats.skipped();
      return askKey();
    }
    if (f.key) {
      const codec = avcCodec(f.data);
      if (!codec) return askKey();
      if (!decoder || decoder.state === "closed" || codec !== decoderCodec) {
        if (decoder && decoder.state !== "closed") decoder.close();
        decoder = new VideoDecoder({
          output: (frame) => {
            if (!watching()) return frame.close();
            decodedAny = true;
            videoErrors = 0;
            stats.decoded();
            show(frame);
          },
          error: () => {
            decoder = undefined;
            needKey = true;
            if (++videoErrors >= 3 && !decodedAny) {
              videoBroken = true;
              if (watching()) watch(true).catch(() => {});
              return;
            }
            askKey();
          },
        });
        // Annex B as it comes (no description), and frames as soon as decoded.
        decoder.configure({ codec, optimizeForLatency: true, hardwareAcceleration: "prefer-hardware" });
        decoderCodec = codec;
      }
    }
    if (!decoder || decoder.state !== "configured") return askKey();
    try {
      decoder.decode(new EncodedVideoChunk({ type: f.key ? "key" : "delta", timestamp: f.sentAt * 1000, data: f.data }));
      needKey = false;
    } catch {
      needKey = true;
      askKey();
    }
  };

  const watch = async (on: boolean) => {
    const r = on
      ? await commands.screenWatchWith(props.node, on, quality(), speed(), playsVideo())
      : await commands.screenWatch(props.node, on);
    if (r.status === "error") throw new Error(r.error);
  };
  const stop = () => {
    releaseHeld();
    if (renew) clearInterval(renew);
    renew = undefined;
    if (poll) clearInterval(poll);
    poll = undefined;
    if (watchdog) clearInterval(watchdog);
    watchdog = undefined;
    clearTimeout(bannerTimer);
    setFullBanner(false);
    setStale(false);
    setNoAnswer(false);
    setConnecting(false);
    setPaused(false);
    unlisten.forEach((f) => f());
    unlisten = [];
    if (watching()) watch(false).catch(() => {});
    const wasFull = full();
    // Back in the page before it leaves the page.
    setFull(false);
    setWatching(false);
    setHasFrame(false);
    restoreFull = undefined;
    if (wasFull) focusSoon(() => toggleButton);
    latest++;
    stats.stop();
    videoAt = undrawnSince = 0;
    closeDecoder();
    release(pending);
    pending = undefined;
    if (raf) cancelAnimationFrame(raf);
    raf = 0;
    pointer = undefined;
    placePointer();
  };
  // The phone locks while its screen is watched: the watch ends (a lock
  // screen is nothing to watch, and going on would keep asking to unlock).
  createEffect(
    on(
      () => isPhone() && !!st()?.locked,
      (locked, was) => {
        if (locked && was === false && untrack(watching)) stop();
      },
    ),
  );
  /** The picture as it is now, onto the clipboard (to paste anywhere). */
  const copyPicture = () => {
    if (!canvas) return;
    canvas.toBlob(async (blob) => {
      try {
        if (!blob) throw new Error("no picture");
        await navigator.clipboard.write([new ClipboardItem({ "image/png": blob })]);
        toast(t("screen.shotSaved"), "ok");
      } catch {
        toast(t("screen.shotFailed"), "error");
      }
    }, "image/png");
  };
  /** Why this computer can't be watched, in plain words (if it says so). */
  const screenNeedsText = () => {
    const why = !isPhone() ? st()?.screenNeeds : undefined;
    if (!why) return undefined;
    const key = `screen.needs.${["screen_recording", "gst_pipewire", "portal", "imagemagick"].includes(why) ? why : "unsupported"}`;
    return t(key as "screen.needs.unsupported", { name: peerName(props.node) });
  };
  /** Why controlling it won't work yet (a computer being controlled). */
  const inputNeedsText = () => {
    const why = controls() ? st()?.inputNeeds : undefined;
    if (!why) return undefined;
    const key = `screen.inputNeeds.${["accessibility", "display", "wayland_input"].includes(why) ? why : "display"}`;
    return t(key as "screen.inputNeeds.display", { name: peerName(props.node) });
  };
  const start = async () => {
    if (watching()) return;
    try {
      unlisten.push(
        subscribeMedia((f) => {
          if (f.from !== props.node) return;
          if (f.kind === 1) {
            // Back to pictures (someone else watching doesn't play video).
            if (decoder) closeDecoder();
            videoAt = undrawnSince = 0;
            draw(f.data);
          } else if (f.kind === 2 || f.kind === 3) {
            playVideo({ seq: f.seq, key: f.kind === 3, sentAt: f.sentAt, data: f.data });
          }
        }),
        await listen<{ from: string; x: number; y: number }>("screen-cursor", (e) => {
          if (e.payload.from !== props.node) return;
          // Where it was a moment ago, while it's being moved from here.
          if (performance.now() - movedAt < 250) return;
          pointer = { x: e.payload.x, y: e.payload.y };
          schedulePointer();
        }),
        // The phone stopped sharing (its Stop, its screen went off, ...).
        await listen<{ from: string; on: boolean }>("screen-offer", (e) => {
          if (e.payload.from === props.node && !e.payload.on && watching()) {
            const wasPaused = paused();
            stop();
            if (!wasPaused) toast(t("phoneScreen.stopped", { name: peerName(props.node) }), "info");
          }
        }),
      );
      // Shown as "waiting" at once; the first press after a quiet while
      // finds no link yet (it's being made), so try again for a while.
      began = Date.now();
      lastFrame = 0;
      stats.start();
      setWatching(true);
      for (;;) {
        try {
          await watch(true);
          break;
        } catch (e) {
          const msg = String((e as Error)?.message ?? e);
          const linkComing = /not connected|connecting|no link/i.test(msg);
          // Stopped meanwhile: nothing more to do.
          if (!watching()) return;
          if (!linkComing || Date.now() - began > 15_000) throw e;
          setConnecting(true);
          await new Promise((r) => setTimeout(r, 1500));
          if (!watching()) return;
        }
      }
      setConnecting(false);
      if (!watching()) return;
      renew = setInterval(() => watch(true).catch(() => {}), 10_000);
      // Pictures stopped (link lost, or the other side said no): say so.
      watchdog = setInterval(() => {
        // Hidden, nothing is drawn: no telling whether pictures come.
        if (paused() || document.hidden) return;
        const now = Date.now();
        if (videoAt) unstick(now);
        // Video that never showed counts as lost too, not as no answer.
        const lost = hasFrame() ? now - lastFrame > 8000 : undrawnSince > 0 && now - undrawnSince > 8000;
        if (lost && !stale()) {
          setStale(true);
          // Ask again at once, and for a fresh key frame.
          watch(true).catch(() => {});
        } else if (!hasFrame() && !videoAt && now - began > 30_000 && !noAnswer()) {
          setNoAnswer(true);
        }
      }, 1000);
      // A phone's status says whether its owner allows control now (it
      // isn't pushed): ask again every few seconds while it shows.
      if (isPhone()) {
        requestStatus(props.node).catch(() => {});
        poll = setInterval(() => requestStatus(props.node).catch(() => {}), 10_000);
      }
    } catch (err) {
      stop();
      toast(friendlyError(err), "error");
    }
  };
  // Mock UI only: `?screen=1` starts watching (screenshots).
  if (import.meta.env.MODE === "mock" && new URLSearchParams(location.search).has("screen")) onMount(() => void start());
  // The phone stopped sharing (its screen went off, or Stop there): say
  // that at once, instead of "lost the picture" 8 s later.
  createEffect(
    on(
      () => state.screenEnds[props.node],
      (at) => {
        if (!at || !watching() || Date.now() - at > 10_000) return;
        setEnded(true);
        if (hasFrame()) setStale(true);
      },
      { defer: true },
    ),
  );
  // The phone offered its screen (now, or just before this page opened):
  // watch it, once per offer.
  createEffect(() => {
    const at = state.screenOffers[props.node];
    if (!at) return;
    setState("screenOffers", props.node, undefined!);
    if (Date.now() - at < 60_000) start();
  });
  const leaveFull = (e: KeyboardEvent) => {
    if (e.key === "Escape" && !e.defaultPrevented && full()) exitFull();
  };
  window.addEventListener("keydown", leaveFull);
  // The window hidden (tray, minimized): a computer stops sending pictures
  // nobody sees (battery, data); they come back when it shows. A phone or TV
  // ends its share at a stop and asks its owner again, so it is watched
  // until the view closes.
  const onVisibility = () => {
    if (document.hidden) releaseHeld();
    if (!watching()) return;
    // Nothing was drawn while hidden: that's no stuck decoder.
    undrawnSince = 0;
    if (isPhone()) {
      if (!document.hidden) lastFrame = began = Date.now();
      return;
    }
    if (document.hidden && !paused()) {
      setPaused(true);
      if (renew) clearInterval(renew);
      renew = undefined;
      watch(false).catch(() => {});
      closeDecoder();
    } else if (!document.hidden && paused()) {
      setPaused(false);
      lastFrame = Date.now();
      began = Date.now();
      watch(true).catch(() => {});
      renew = setInterval(() => watch(true).catch(() => {}), 10_000);
    }
  };
  document.addEventListener("visibilitychange", onVisibility);
  onCleanup(() => document.removeEventListener("visibilitychange", onVisibility));
  // Space held over a zoomed picture: drag to move it (not typed into the
  // device; a computer being controlled gets no space while it's held).
  const spaceDown = (e: KeyboardEvent) => {
    // A computer being controlled types its spaces: it pans with the
    // middle button or Shift + scroll.
    if (e.code !== "Space" || zoom() === 1 || !watching() || controls() || phoneControl()) return;
    const tag = (e.target as HTMLElement | null)?.tagName;
    if (tag === "INPUT" || tag === "TEXTAREA" || (e.target as HTMLElement | null)?.isContentEditable) return;
    if (!scroller?.matches(":hover") && document.activeElement !== canvas) return;
    e.preventDefault();
    e.stopPropagation();
    spaceHeld = true;
    scroller?.classList.add("screen-space-pan");
  };
  const spaceUp = (e: KeyboardEvent) => {
    if (e.code !== "Space" || !spaceHeld) return;
    spaceHeld = false;
    scroller?.classList.remove("screen-space-pan");
    e.preventDefault();
  };
  window.addEventListener("keydown", spaceDown, true);
  window.addEventListener("keyup", spaceUp, true);
  onCleanup(() => {
    window.removeEventListener("keydown", leaveFull);
    window.removeEventListener("keydown", spaceDown, true);
    window.removeEventListener("keyup", spaceUp, true);
    clearTimeout(wheelTimer);
    stop();
  });

  /** A TV (Android too) is called a TV, not a phone. */
  const isTv = () => state.kinds[props.node]?.form === "tv";
  const title = () =>
    isPhone() ? t(isTv() ? "tvScreen.title" : "phoneScreen.title") : controls() ? t("screen.titleControl") : t("screen.title");
  /** Zoom, fit, full screen, rotate and the picture gear: over the picture,
   *  or in the floating bar at full screen. */
  const toolbar = () => (
    <>
            <div class="row screen-tools">
              <span class="screen-mode" classList={{ "screen-mode-on": controls() || phoneControl() }}>
                <Icon name={controls() || phoneControl() ? "remote" : "eye"} size={16} />
                {controls() || phoneControl() ? t("screen.modeControl") : t("screen.modeView")}
              </span>
              <button
                class="btn btn-ghost btn-sm btn-icon"
                aria-label={t("phoneScreen.zoomOut")}
                title={t("phoneScreen.zoomOut")}
                disabled={zoom() <= 1}
                onClick={() => zoomStep(-1)}
              >
                <Icon name="zoom-out" size={18} />
              </button>
              <button
                class="btn btn-ghost btn-sm screen-zoom-level"
                aria-label={t("phoneScreen.zoomFit", { pct: Math.round(zoom() * 100) })}
                title={t("phoneScreen.zoomFit", { pct: Math.round(zoom() * 100) })}
                disabled={zoom() === 1}
                onClick={() => zoomTo(1)}
              >
                {Math.round(zoom() * 100)}%
              </button>
              <button
                class="btn btn-ghost btn-sm btn-icon"
                aria-label={t("phoneScreen.zoomIn")}
                title={t("phoneScreen.zoomIn")}
                disabled={zoom() >= ZOOM_MAX}
                onClick={() => zoomStep(1)}
              >
                <Icon name="zoom-in" size={18} />
              </button>
              <Show when={!full()}>
                <button
                  class="btn btn-ghost btn-sm btn-icon"
                  aria-label={t(tall() ? "phoneScreen.tallOff" : "phoneScreen.tall")}
                  title={t(tall() ? "phoneScreen.tallOff" : "phoneScreen.tall")}
                  aria-pressed={tall()}
                  onClick={toggleTall}
                >
                  <Icon name={tall() ? "fit-tile" : "fit-height"} size={18} />
                </button>
                <button
                  class="btn btn-ghost btn-sm"
                  aria-label={t("phoneScreen.full")}
                  title={t("phoneScreen.full")}
                  onClick={enterFull}
                >
                  <Icon name="fullscreen" size={18} />
                  <span class="screen-tool-label">{t("screen.fullLabel")}</span>
                </button>
              </Show>
              <Show when={canRotate()}>
                <button
                  class="btn btn-ghost btn-sm"
                  aria-label={t("phoneScreen.rotate")}
                  title={t("phoneScreen.rotateHint")}
                  onClick={rotate}
                >
                  <Icon name="rotate" size={18} />
                  <span class="screen-tool-label">{t("phoneScreen.rotateShort")}</span>
                </button>
              </Show>
              <button
                class="btn btn-ghost btn-sm"
                aria-label={t("screen.picture")}
                title={t("screen.picture")}
                aria-expanded={showPicture()}
                onClick={() => setShowPicture(!showPicture())}
              >
                <Icon name="settings" size={18} />
                <span class="screen-tool-label">{t("screen.pictureLabel")}</span>
              </button>
              <button
                class="btn btn-ghost btn-sm btn-icon"
                aria-label={t("screen.shot")}
                title={t("screen.shot")}
                onClick={copyPicture}
              >
                <Icon name="copy" size={18} />
              </button>
              <Show when={!full()}>
                <span class="grow" />
                <button ref={toggleButton} class="btn btn-danger-soft btn-sm" onClick={stop}>
                  <Icon name="close" />
                  {t("screen.stop")}
                </button>
              </Show>
            </div>
            <Show when={showPicture()}>
              <div class="screen-picture">
                <div class="row screen-picture-row">
                  <span class="muted small">{t("screen.quality")}</span>
                  <For each={["low", "medium", "high"]}>
                    {(v) => (
                      <button class="filter-chip" aria-pressed={quality() === v} onClick={() => choose("quality", v)}>
                        {t(`screen.q.${v}` as "screen.q.low")}
                      </button>
                    )}
                  </For>
                </div>
                <div class="row screen-picture-row">
                  <span class="muted small">{t("screen.speed")}</span>
                  <For each={["slow", "normal", "fast"]}>
                    {(v) => (
                      <button class="filter-chip" aria-pressed={speed() === v} onClick={() => choose("speed", v)}>
                        {t(`screen.s.${v}` as "screen.s.slow")}
                      </button>
                    )}
                  </For>
                </div>
                <p class="muted small">{t("screen.pictureHint")}</p>
              </div>
            </Show>
    </>
  );
  return (
    <article class="tile" classList={{ "tile-wide": watching() && (landscape() || zoom() > 1) }}>
      <div class="tile-head">
        <h2>{title()}</h2>
        <Show when={isPhone()}>
          <PhoneAdbInfo />
        </Show>
      </div>
      <Show when={!watching()}>
        <p class="muted small">
          {isPhone() ? t(isTv() ? "tvScreen.hint" : "phoneScreen.hint") : controls() ? t("screen.hintControl") : t("screen.hint")}
        </p>
      </Show>
      {/* Locked: unlock it from here first (also while watching). */}
      <Show when={isPhone() && st()?.locked && st()?.actions.includes("unlock")}>
        <PhoneUnlock node={props.node} />
      </Show>
      <Show when={watching()}>
        <NearbyBadge node={props.node} />
        {/* The stage moves onto <body> while enlarged; this box stays put, so Solid
            keeps adding the badge and hints here, not next to the moved stage. */}
        <div class="screen-stage-slot">
        <div
          class="screen-stage"
          classList={{ "screen-stage-full": full(), "screen-stage-tall": tall() && !full() && tallH() > 0 }}
          style={
            tall() && !full() && tallH() > 0
              ? { "--screen-tall-h": `${tallH()}px`, "--screen-tall-left": `${tallLeft()}px` }
              : undefined
          }
          ref={(el) => {
            stage = el;
            requestAnimationFrame(() => {
              const area = el.closest("main");
              if (area) tallObserver?.observe(area);
              if (tall()) measureTall();
            });
          }}
          role={full() ? "dialog" : undefined}
          aria-modal={full() ? "true" : undefined}
          aria-label={full() ? title() : undefined}
          onKeyDown={(e) => full() && trapTab(e, stage)}
        >
          <Show when={full()}>
            <div class="screen-stage-bar" classList={{ pinned: barPinned() }}>
              <strong class="screen-bar-title">{peerName(props.node)}</strong>
              <Show when={controls()}>
                <span class="screen-full-keys">
                  <Icon name="keyboard" size={14} />
                  {t("screen.fullKeysHint")}
                </span>
              </Show>
              <Show when={hasFrame()}>{toolbar()}</Show>
              <button
                class="btn btn-ghost btn-sm btn-icon"
                aria-label={t(barPinned() ? "screen.barUnpin" : "screen.barPin")}
                title={t(barPinned() ? "screen.barUnpin" : "screen.barPin")}
                aria-pressed={barPinned()}
                onClick={() => setBarPinned(!barPinned())}
              >
                <Icon name={barPinned() ? "pin-off" : "pin"} size={18} />
              </button>
              <button class="btn btn-ghost btn-sm" ref={exitFullButton} onClick={exitFull}>
                <Icon name="zoom-out" />
                {t("phoneScreen.exitFull")}
              </button>
              <button class="btn btn-ghost btn-sm" onClick={stop}>
                <Icon name="close" />
                {t("screen.stop")}
              </button>
            </div>
          </Show>
          <Show when={fullBanner() && full()}>
            <div class="screen-banner" role="status">
              <Icon name="keyboard" size={16} />
              {t("screen.fullHint")}
            </div>
          </Show>
          <Show when={!hasFrame() && !stale()}>
            <div class="screen-wait" role="status">
              <Show when={screenNeedsText()} fallback={
                <Show
                  when={noAnswer()}
                  fallback={
                    <p class="muted small">
                      {paused()
                        ? t("screen.paused")
                        : connecting()
                          ? t("screen.connecting", { name: peerName(props.node) })
                          : isPhone()
                            ? t(isTv() ? "tvScreen.waiting" : "phoneScreen.waiting")
                            : t("screen.waiting")}
                    </p>
                  }
                >
                  <p class="small screen-warn">
                    <Icon name="alert" size={16} />
                    {t("screen.noAnswer", { name: peerName(props.node) })}
                  </p>
                  <button
                    class="btn btn-soft btn-sm"
                    onClick={() => {
                      began = Date.now();
                      setNoAnswer(false);
                      watch(true).catch(() => {});
                    }}
                  >
                    <Icon name="refresh" />
                    {t("screen.watchAgain")}
                  </button>
                </Show>
              }>
                {(why) => (
                  <p class="small screen-warn">
                    <Icon name="alert" size={16} />
                    {why()}
                  </p>
                )}
              </Show>
            </div>
          </Show>
          <Show when={statsOverlay() && videoReports[props.node]}>
            {(r) => (
              <p class="muted small mono" aria-hidden="true">
                {t("dev.videoLine", {
                  p50: r().p50 ?? "–",
                  p95: r().p95 ?? "–",
                  fps: r().fps,
                  drops: r().lost + r().skipped + r().replaced,
                  asks: r().keyAsks,
                })}
              </p>
            )}
          </Show>
          <Show when={stale()}>
            <div class="screen-wait screen-lost" role="status">
              <p class="small screen-warn">
                <Icon name="alert" size={16} />
                {ended() ? t("screen.endedThere", { name: peerName(props.node) }) : t("screen.lost")}
              </p>
              <button
                class="btn btn-soft btn-sm"
                onClick={() => {
                  lastFrame = began = Date.now();
                  setStale(false);
                  setEnded(false);
                  closeDecoder();
                  undrawnSince = 0;
                  rebuilt = false;
                  watch(true).catch(() => {});
                }}
              >
                <Icon name="refresh" />
                {t("screen.watchAgain")}
              </button>
            </div>
          </Show>
          <Show when={inputNeedsText()}>
            {(why) => (
              <p class="small screen-warn">
                <Icon name="alert" size={16} />
                {why()}
              </p>
            )}
          </Show>
          <Show when={hasFrame() && !full()}>{toolbar()}</Show>
          <div
            class="screen-scroll"
            classList={{ "screen-zoomed": zoom() > 1, "screen-hidden": !hasFrame() }}
            ref={scroller}
          >
          <canvas
            ref={setCanvas}
            class="screen-view"
            style={zoom() > 1 && fitWidth > 0 ? { width: `${Math.round(fitWidth * zoom())}px` } : undefined}
            classList={{ "screen-stale": stale(), "screen-control": controls() || phoneControl(), "screen-pan": zoom() > 1 && !controls() && !phoneControl() }}
            onMouseDown={(e) => {
              // The middle button pans here, not the browser's autoscroll.
              if (e.button === 1 && zoom() > 1) e.preventDefault();
            }}
            // Taking input, it passes keys through to the other computer
            // (application); otherwise it's a picture with a name.
            role={controls() || phoneControl() ? "application" : "img"}
            aria-label={t(controls() || phoneControl() ? "a11y.screenOf" : "a11y.screenView", { name: peerName(props.node) })}
            aria-describedby={controls() || phoneControl() ? `screen-hint-${props.node}` : undefined}
            tabIndex={controls() || phoneControl() ? 0 : undefined}
            onClick={(e) => clickAt(e, "left")}
            onContextMenu={(e) => {
              // A phone or TV (as scrcpy): right-click is Back.
              if (controls() && takesPointer()) return e.preventDefault();
              if (phoneControl()) {
                e.preventDefault();
                phoneKey("back");
                return;
              }
              clickAt(e, "right");
            }}
            onAuxClick={(e) => {
              if (!phoneControl()) return;
              // …the middle button is Home (unless it pans a zoomed picture),
              // a mouse's side Back button is Back.
              if (e.button === 1 && zoom() <= 1) {
                e.preventDefault();
                phoneKey("home");
              } else if (e.button === 3) {
                e.preventDefault();
                phoneKey("back");
              }
            }}
            onPaste={phonePaste}
            onWheel={wheel}
            onKeyDown={keyDown}
            onKeyUp={keyUp}
            onFocus={readSwap}
            onBlur={() => {
              keysLost();
              releaseHeld();
            }}
            onPointerDown={(e) => {
              pressDown(e);
              mouseDown(e);
              panDown(e);
            }}
            onPointerMove={(e) => {
              panMove(e);
              dragMove(e);
            }}
            onPointerUp={(e) => {
              pan = undefined;
              dragUp(e);
            }}
            onPointerCancel={() => {
              releaseHeld();
              pan = undefined;
            }}
            onLostPointerCapture={() => holding && releaseHeld()}
          />
          <div class="screen-pointer" ref={pointerEl} aria-hidden="true">
            <svg viewBox="0 0 12 18" width="100%" height="100%">
              <path d="M0 0 V14 L3.4 10.4 L5.8 16 L8 15 L5.6 9.6 H10 Z" fill="#fff" stroke="#000" stroke-width="1" />
            </svg>
          </div>
          </div>
          <Show when={phoneControl()}>
            <div class="row screen-keys">
              <button
                class="btn btn-ghost btn-sm"
                aria-label={t("phoneScreen.back")}
                title={t("phoneScreen.back")}
                onClick={() => phoneKey("back")}
              >
                <Icon name="arrow-left" size={18} />
                <span class="screen-tool-label">{t("phoneScreen.back")}</span>
              </button>
              <button
                class="btn btn-ghost btn-sm"
                aria-label={t("phoneScreen.home")}
                title={t("phoneScreen.home")}
                onClick={() => phoneKey("home")}
              >
                <Icon name="circle-dot" size={18} />
                <span class="screen-tool-label">{t("phoneScreen.home")}</span>
              </button>
              <button
                class="btn btn-ghost btn-sm"
                aria-label={t("phoneScreen.recents")}
                title={t("phoneScreen.recents")}
                onClick={() => phoneKey("recents")}
              >
                <Icon name="square" size={18} />
                <span class="screen-tool-label">{t("phoneScreen.recents")}</span>
              </button>
            </div>
          </Show>
        </div>
        </div>
        <Show when={controls()}>
          <p class="muted small screen-hint" id={`screen-hint-${props.node}`}>
            <Icon name="keyboard" size={16} />
            <span>{t("screen.controlHint")}</span>
          </p>
        </Show>
        <Show when={phoneControl()}>
          <p class="muted small screen-hint" id={`screen-hint-${props.node}`}>
            <Icon name="keyboard" size={16} />
            <span>{t(HERE_MAC ? "phoneScreen.keysHintMac" : "phoneScreen.keysHint")}</span>
          </p>
        </Show>
        <Show when={isPhone() && st()?.screenSend}>
          <label class="set-row switch-row">
            <span class="set-text">
              <span class="set-label">{t("phoneScreen.control")}</span>
              <span class="set-hint">{st()?.secureMode
              ? t("control.secureMode", { name: peerName(props.node) })
              : !st()?.helper
              ? t("phoneScreen.controlNeedsHelper")
              : !st()?.screenControl
                ? t("phoneScreen.controlNeedsAllow")
                : control()
                  ? t("phoneScreen.controlOn")
                  : t("phoneScreen.controlOff")}</span>
            </span>
            <input
              type="checkbox"
              role="switch"
              checked={phoneControl()}
              disabled={!phoneCanControl()}
              onChange={(e) => setControl(e.currentTarget.checked)}
            />
          </label>
        </Show>
      </Show>
      {/* Waiting for the first picture: the toolbar (and its Stop) isn't up yet. */}
      <Show when={watching() && !hasFrame()}>
        <div class="row">
          <button ref={toggleButton} class="btn btn-ghost btn-sm" onClick={stop}>
            <Icon name="close" />
            {t("screen.stop")}
          </button>
        </div>
      </Show>
      <Show when={!watching()}>
        {/* Nothing showing yet: an empty stage with the one thing to do. */}
        <div class="stage-empty">
          <span class="stage-empty-icon" aria-hidden="true">
            <Icon name="screen" size={28} />
          </span>
          <Show when={screenNeedsText()}>
            {(why) => (
              <p class="small screen-warn">
                <Icon name="alert" size={16} />
                {why()}
              </p>
            )}
          </Show>
          <button
            ref={toggleButton}
            class="btn btn-primary"
            disabled={st()?.screenNeeds === "unsupported" && !isPhone()}
            onClick={start}
          >
            <Icon name="screen" />
            {isPhone() ? t("phoneScreen.ask") : controls() ? t("screen.showControl") : t("screen.show")}
          </button>
        </div>
      </Show>
    </article>
  );
}

/** Overview's Find card: ring it, where it is, lost mode, and
 *  waking or locking it. */
function FindCard(props: { node: string }) {
  const [busy, setBusy] = createSignal(false);
  const name = () => peerName(props.node);
  const st = () => state.status[props.node];
  const has = (x: string) => !!st()?.actions.includes(x);
  const phone = () => pageKind(props.node) === "phone";
  const s = () => linkStateOf(props.node);
  const live = () => s() === "direct" || s() === "relay";

  const ring = async () => {
    setBusy(true);
    try {
      const via = await ringDevice(props.node);
      toast(via === "queued" ? t("control.ringQueued", { name: name() }) : t("control.ringing", { name: name() }), "ok");
    } catch (e) {
      toast(friendlyError(e), "error");
    } finally {
      setBusy(false);
    }
  };
  const lock = () =>
    runAction(props.node, "lock", {})
      .then(() => toast(t("feat.a.locking", { name: name() }), "ok"))
      .catch((e) => toast(friendlyError(e), "error"));

  return (
    <section class="dc-card dc-find control-group" aria-labelledby="dc-find">
      <div class="dash-head">
        <Icon name="find" tone="violet" />
        <h2 id="dc-find">{t("findPower.title")}</h2>
        <HelpLink topic="find" />
      </div>
      <CtlRow icon="ring" label={t("control.ringRow")} hint={t("control.ringHint")}>
        <button class="btn btn-soft btn-sm" disabled={busy()} classList={{ "is-busy": busy() }} onClick={ring}>
          <Icon name="ring" />
          {t("control.ring")}
        </button>
      </CtlRow>
      <Show when={has("locate") && st()}>{(x) => <LocateRow node={props.node} st={x()} phone={phone()} />}</Show>
      <Show when={phone() && has("lost")}>
        <LostModeTile node={props.node} bare />
      </Show>
      <Show when={!live()}>
        <CtlRow icon="power" label={t("findPower.wake")} hint={t("findPower.wakeHint")}>
          <WakeButton node={props.node} class="btn btn-soft btn-sm" />
        </CtlRow>
      </Show>
      <Show when={live() && has("lock") && !phone()}>
        <CtlRow icon="lock" label={t("findPower.lock")} hint={t("findPower.lockHint")}>
          <button class="btn btn-soft btn-sm" onClick={lock}>
            <Icon name="lock" />
            {t("feat.a.lockScreen")}
          </button>
        </CtlRow>
      </Show>
    </section>
  );
}

/** Calling from here, for a phone without Calls & texts' call list. */
function DialTile(props: { node: string }) {
  const st = () => state.status[props.node];
  const has = (x: string) => !!st()?.actions.includes(x);
  return (
    <div class="control-groups ctl-cols ctl-find tile-wide">
      <Group icon="call" tone="green" title={t("control.dial")}>
        <CallDialPad
          name={peerName(props.node)}
          fallback={
            <Show when={has("dial")} fallback={<p class="muted small">{t("calls.dialNeedsLink")}</p>}>
              <DialRow node={props.node} />
            </Show>
          }
        />
      </Group>
    </div>
  );
}

/** A device's settings from here, as one quick panel: a tile for each
 *  switch (radios, flashlight, auto-rotate, keep awake), then sound and the
 *  screen side by side, then its Wi-Fi networks and Bluetooth devices. */
function DeviceSettingsTile(props: { node: string }) {
  const st = () => state.status[props.node];
  const has = (x: string) => !!st()?.actions.includes(x);
  const showSound = () => SOUND_ACTIONS.some(has);
  const showScreen = () => has("screen_settings");
  const showWifi = () => (has("radio") && st()?.radios.wifi !== undefined) || has("wifi");
  const showBt = () => (has("radio") && st()?.radios.bluetooth !== undefined) || has("bt_connect");
  return (
    <Show when={st()}>
      {(s) => (
        <div class="control-groups ctl-cols ctl-one tile-wide settings-stack">
          <Group icon="sliders" tone="blue" title={t("control.group.quick")}>
            <QuickTiles node={props.node} st={s()} />
            <Show when={showSound() || showScreen()}>
              <div class="net-cols">
                <Show when={showSound()}>
                  <div class="net-col">
                    <div class="net-head">
                      <Icon name="speaker" tone="green" size={16} />
                      <span>{t("control.group.sound")}</span>
                    </div>
                    <SoundControls node={props.node} st={s()} />
                  </div>
                </Show>
                <Show when={showScreen()}>
                  <div class="net-col">
                    <div class="net-head">
                      <Icon name="screen" tone="amber" size={16} />
                      <span>{t("control.group.display")}</span>
                    </div>
                    <ScreenSettingsRow node={props.node} st={s()} noRotate />
                  </div>
                </Show>
              </div>
            </Show>
            <Show when={showWifi() || showBt()}>
              <div class="net-cols">
                <Show when={showWifi()}>
                  <div class="net-col">
                    <div class="net-head">
                      <Icon name="wifi" tone="blue" size={16} />
                      <span>{t("control.radio.wifi")}</span>
                    </div>
                    <Show when={has("wifi")} fallback={<p class="ctl-note">{s().wifiSsid ?? ""}</p>}>
                      <WifiList node={props.node} st={s()} />
                    </Show>
                  </div>
                </Show>
                <Show when={showBt()}>
                  <div class="net-col">
                    <div class="net-head">
                      <Icon name="bluetooth" tone="blue" size={16} />
                      <span>{t("bt.title")}</span>
                    </div>
                    <Show when={has("bt_connect")}>
                      <BtList node={props.node} st={s()} />
                    </Show>
                  </div>
                </Show>
              </div>
            </Show>
          </Group>
        </div>
      )}
    </Show>
  );
}

/** How long a quick tile spins without the status showing the change. */
const QUICK_WAIT_MS = 15_000;

/** The quick panel's tiles: one tap switches it. A tile spins until the
 *  device's status shows the change (it pushes its status when it does). */
function QuickTiles(props: { node: string; st: DeviceStatus }) {
  const has = (x: string) => props.st.actions.includes(x);
  const name = () => peerName(props.node);
  // Tile key → the state asked for.
  const [waiting, setWaiting] = createSignal<Record<string, boolean>>({});
  type TileDef = { key: string; icon: IconName; label: string; on: () => boolean | undefined; sub?: () => string | undefined; flip: (on: boolean) => Promise<unknown> };
  const radio = (r: Radio): TileDef => ({
    key: r,
    icon: RADIO_ICONS[r],
    label: t(`control.radio.${r}` as const),
    on: () => props.st.radios[r],
    sub: r === "wifi" ? () => props.st.wifiSsid : r === "bluetooth" ? () => props.st.btDevices.find((d) => d.connected)?.name : undefined,
    flip: (on) =>
      runAction(props.node, "radio", { what: r, on }).then(() => {
        if (!props.st.radioDirect.includes(r)) toast(t("control.radioAsked", { name: name(), radio: t(`control.radio.${r}` as const) }));
      }),
  });
  const awakeLeft = () => (props.st.awakeUntil ? minutesLeft(props.st.awakeUntil) : 0);
  const tiles = (): TileDef[] => {
    const out: TileDef[] = [];
    if (has("radio")) for (const r of RADIOS) if (props.st.radios[r] !== undefined) out.push(radio(r));
    if (has("flashlight"))
      out.push({ key: "torch", icon: "flashlight", label: t("control.torch"), on: () => !!props.st.torch, flip: (on) => runAction(props.node, "flashlight", { on }) });
    if (has("screen_settings") && props.st.autoRotate !== undefined && props.st.writeSettings !== false)
      out.push({ key: "rotate", icon: "rotate", label: t("screenSettings.rotate"), on: () => props.st.autoRotate, flip: (on) => runAction(props.node, "screen_settings", { rotate: on }) });
    if (has("keep_awake"))
      out.push({
        key: "awake",
        icon: "coffee",
        label: t("keepAwake.label"),
        on: () => awakeLeft() > 0,
        sub: () => (awakeLeft() > 0 ? t("keepAwake.until", { mins: awakeLeft() }) : undefined),
        flip: (on) => runAction(props.node, "keep_awake", { minutes: on ? 60 : 0 }),
      });
    return out;
  };
  // Done waiting once the status shows it (tracks both the waits and the
  // tiles' states, so it runs again on each status push).
  createEffect(() => {
    const w = waiting();
    const now = Object.fromEntries(tiles().map((d) => [d.key, d.on()]));
    const keys = Object.keys(w);
    if (!keys.length) return;
    const done = keys.filter((k) => now[k] === w[k]);
    if (done.length) setWaiting((m) => Object.fromEntries(Object.entries(m).filter(([k]) => !done.includes(k))));
  });
  const stop = (key: string) => setWaiting((m) => Object.fromEntries(Object.entries(m).filter(([k]) => k !== key)));
  const tap = (d: TileDef) => {
    const want = !d.on();
    setWaiting((m) => ({ ...m, [d.key]: want }));
    d.flip(want).catch((e) => {
      stop(d.key);
      toast(friendlyError(e), "error");
    });
    setTimeout(() => setWaiting((m) => (m[d.key] === want ? Object.fromEntries(Object.entries(m).filter(([k]) => k !== d.key)) : m)), QUICK_WAIT_MS);
  };
  // The tiles by key: a status push makes new definitions, but the same
  // keys keep their buttons (and keyboard focus).
  const keys = createMemo(() => tiles().map((d) => d.key), undefined, { equals: (a, b) => a.join() === b.join() });
  const def = (key: string) => tiles().find((d) => d.key === key);
  return (
    <Show when={keys().length}>
      <div class="qs-tiles" role="group" aria-label={t("control.group.quick")}>
        <For each={keys()}>
          {(key) => {
            const d = () => def(key)!;
            const busy = () => waiting()[key] !== undefined;
            const on = () => (busy() ? waiting()[key] : !!def(key)?.on());
            const sub = () => def(key)?.sub?.() ?? t(on() ? "control.on" : "control.off");
            return (
              <button
                class="qs-tile"
                classList={{ on: on(), busy: busy() }}
                aria-pressed={on()}
                aria-busy={busy()}
                disabled={busy()}
                title={`${d().label}: ${sub()}`}
                onClick={() => tap(d())}
              >
                <span class="qs-icon" classList={{ "is-busy": busy() }}>
                  <Icon name={d().icon} size={18} />
                </span>
                <span class="qs-text">
                  <span class="qs-label">{d().label}</span>
                  <span class="qs-sub">{sub()}</span>
                </span>
              </button>
            );
          }}
        </For>
      </div>
      <Show when={has("radio") && props.st.radioDirect.length === 0}>
        <p class="ctl-note">{t("control.radioPanelHint")}</p>
      </Show>
    </Show>
  );
}

const RADIO_ICONS: Record<Radio, IconName> = {
  wifi: "wifi",
  bluetooth: "bluetooth",
  data: "signal",
  hotspot: "hotspot",
  location: "locate",
  airplane: "plane",
};

/** Open a link there (a web page, a map, a phone number). */
function OpenLinkTile(props: { node: string }) {
  const [url, setUrl] = createSignal("");
  const [busy, setBusy] = createSignal(false);
  const name = () => peerName(props.node);
  const send = async (e: Event) => {
    e.preventDefault();
    let link = url().trim();
    if (!link) return;
    // "example.com" means the web page.
    if (!/^[a-z][a-z0-9+.-]*:/i.test(link)) link = `https://${link}`;
    setBusy(true);
    try {
      const via = await openUrlOn(props.node, link);
      toast(via === "queued" ? t("control.linkQueued", { name: name() }) : t("control.linkSent", { name: name() }), "ok");
      setUrl("");
    } catch (err) {
      toast(friendlyError(err), "error");
    } finally {
      setBusy(false);
    }
  };
  return (
    <section class="tile control-group open-link-tile">
      <div class="dash-head">
        <Icon name="connect" tone="cyan" />
        <h3>{t("control.openLink")}</h3>
      </div>
      <form class="stack" onSubmit={send}>
        <div class="composer">
          <input
            type="text"
            inputMode="url"
            placeholder={t("control.linkPlaceholder")}
            value={url()}
            onInput={(e) => setUrl(e.currentTarget.value)}
            aria-label={t("control.linkLabel")}
          />
          <button class="btn btn-primary" type="submit" disabled={busy() || !url().trim()}>
            <Icon name="send" />
            {t("control.send")}
          </button>
        </div>
      </form>
    </section>
  );
}

/** A small icon-only button; [label] is its tooltip and what a screen
 *  reader says. */
function IconBtn(props: { icon: IconName; label: string; busy?: boolean; onClick: () => void }) {
  return (
    <button
      class="btn btn-ghost btn-sm btn-icon"
      classList={{ "is-busy": !!props.busy }}
      disabled={props.busy}
      aria-busy={props.busy}
      aria-label={props.label}
      title={props.label}
      onClick={props.onClick}
    >
      <Icon name={props.icon} size={18} />
    </button>
  );
}

/** One card of Find & control: an icon, a title, its controls. */
function Group(props: { icon: IconName; tone: Tone; title: string; help?: string; children: JSX.Element }) {
  return (
    <section class="tile control-group">
      <div class="dash-head">
        <Icon name={props.icon} tone={props.tone} />
        <h3>{props.title}</h3>
        <Show when={props.help}>{(h) => <HelpLink topic={h()} />}</Show>
      </div>
      {props.children}
    </section>
  );
}

/** Send a notification to this device only (it's this device's page). */
function NotifyTile(props: { node: string }) {
  const [title, setTitle] = createSignal("");
  const [body, setBody] = createSignal("");
  const [sending, setSending] = createSignal(false);
  const name = () => peerName(props.node);
  return (
    <article class="tile">
      <h2>{t("notify.title")}</h2>
      <form
        class="stack"
        onSubmit={async (e) => {
          e.preventDefault();
          if (!title().trim() || sending()) return;
          setSending(true);
          try {
            await sendNotificationTo(props.node, title().trim(), body().trim());
            setTitle("");
            setBody("");
            toast(t("notify.sentTo", { name: name() }), "ok");
          } catch (err) {
            toast(friendlyError(err), "error");
          } finally {
            setSending(false);
          }
        }}
      >
        <input placeholder={t("notify.titleField")} value={title()} onInput={(e) => setTitle(e.currentTarget.value)} aria-label={t("notify.titleField")} />
        <input placeholder={t("notify.bodyField")} value={body()} onInput={(e) => setBody(e.currentTarget.value)} aria-label={t("notify.bodyLabel")} />
        <div class="row tile-actions">
          <button class="btn btn-primary" type="submit" disabled={!title().trim() || sending()}>
            <Icon name="send" />
            {t("notify.sendTo", { name: name() })}
          </button>
        </div>
      </form>
    </article>
  );
}

export function AppsTile(props: { node: string }) {
  const [q, setQ] = createSignal("");
  const data = () => state.apps[props.node];
  const name = () => peerName(props.node);
  // Opening an app needs the device to say it can (`launch` in its status).
  const canLaunch = () => !!state.status[props.node]?.actions.includes("launch");
  const shown = () =>
    (data()?.apps ?? []).filter((a) => a.label.toLowerCase().includes(q().toLowerCase())).slice(0, 50);
  return (
    <article class="tile tile-wide">
      <h2>{t("apps.title")}</h2>
      <p class="muted small">{t("apps.hint")}</p>
      <Show
        when={data()}
        fallback={
          <button class="btn btn-soft" onClick={() => requestApps(props.node).catch((e) => toast(friendlyError(e), "error"))}>
            <Icon name="apps" />
            {t("apps.show")}
          </button>
        }
      >
        <input placeholder={t("apps.search")} value={q()} onInput={(e) => setQ(e.currentTarget.value)} aria-label={t("apps.search")} />
        <ul class="app-list">
          <For each={shown()} fallback={<li class="muted small">{t("apps.none")}</li>}>
            {(a) => (
              <li class="app-row">
                <label class="switch-row grow">
                  <span>{a.label}</span>
                  <input
                    type="checkbox"
                    role="switch"
                    checked={data()!.subscribed.includes(a.pkg)}
                    onChange={() => toggleApp(props.node, a.pkg).catch((e) => toast(friendlyError(e), "error"))}
                    aria-label={t("apps.notifyLabel", { app: a.label })}
                  />
                </label>
                <Show when={canLaunch()}>
                  <button
                    class="btn btn-ghost btn-sm"
                    onClick={() =>
                      runAction(props.node, "launch", { pkg: a.pkg })
                        .then((via) =>
                          toast(
                            via === "queued"
                              ? t("apps.openQueued", { app: a.label, name: name() })
                              : t("apps.opening", { app: a.label, name: name() }),
                            "ok",
                          ),
                        )
                        .catch((e) => toast(friendlyError(e), "error"))
                    }
                  >
                    <Icon name="app-window" />
                    {t("apps.open")}
                  </button>
                </Show>
              </li>
            )}
          </For>
        </ul>
      </Show>
    </article>
  );
}

function FilesTile(props: { node: string }) {
  const [busy, setBusy] = createSignal(false);
  const name = () => peerName(props.node);
  const list = () =>
    Object.values(state.transfers)
      .filter((x) => x.node === props.node)
      .sort((a, b) => b.ts - a.ts);

  const pick = async () => {
    setBusy(true);
    try {
      if (await pickAndSendFile(props.node)) toast(tn("files.started", 1, { name: name() }), "ok");
    } catch (e) {
      toast(friendlyError(e), "error");
    } finally {
      setBusy(false);
    }
  };

  const pickFolder = async () => {
    setBusy(true);
    try {
      const sent = await pickAndSendFolder(props.node);
      if (sent) toast(tn("files.started", sent, { name: name() }), "ok");
    } catch (e) {
      toast(friendlyError(e), "error");
    } finally {
      setBusy(false);
    }
  };

  return (
    <article class="tile">
      <h2>{t("files.title")}</h2>
      <p class="muted small">{t("files.hint")}</p>
      <div class="row">
        <button class="btn btn-soft grow" disabled={busy()} onClick={pick}>
          <Icon name="send-file" />
          {busy() ? t("files.choosing") : t("files.send")}
        </button>
        <button class="btn btn-soft grow" disabled={busy()} onClick={pickFolder}>
          <Icon name="send-folder" />
          {t("files.sendFolder")}
        </button>
      </div>
      <Show when={list().length} fallback={<p class="muted small">{t("files.empty")}</p>}>
        <ul class="transfers">
          <For each={list()}>{(x) => <TransferRow x={x} device={name()} />}</For>
        </ul>
      </Show>
    </article>
  );
}

function TransferRow(props: { x: Transfer; device: string }) {
  const active = () => ["waiting", "sending", "receiving"].includes(props.x.state);
  const pct = () => (props.x.total ? Math.min(100, (props.x.done / props.x.total) * 100) : 0);
  const line = () => {
    const x = props.x;
    const done = humanSize(x.done);
    const total = humanSize(x.total);
    switch (x.state) {
      case "waiting":
        return t("files.waiting", { name: props.device });
      case "sending":
        return t("files.sending", { done, total });
      case "receiving":
        return t("files.receiving", { done, total });
      case "sent":
        return t("files.sent", { size: total });
      case "saved":
        return t("files.saved", { size: total });
      default:
        return t("files.failed", { reason: fileFailReason(x.reason, x.incoming) });
    }
  };
  const run = (f: () => Promise<void>) => () => f().catch((e) => toast(friendlyError(e), "error"));
  return (
    <li class="transfer">
      <div class="transfer-head">
        <strong class="transfer-name">{props.x.name}</strong>
        <Show when={active()}>
          <button
            class="btn btn-ghost btn-sm"
            onClick={run(() => cancelFile(props.x.id))}
            aria-label={t("files.cancelLabel", { name: props.x.name })}
          >
            <Icon name="close" />
            {t("files.cancel")}
          </button>
        </Show>
      </div>
      <Show when={active()}>
        <div
          class="progress"
          role="progressbar"
          aria-label={t("a11y.transferProgress", { name: props.x.name })}
          aria-valuemin={0}
          aria-valuemax={100}
          aria-valuenow={Math.round(pct())}
          aria-valuetext={line()}
        >
          <span style={{ width: `${pct()}%` }} />
        </div>
      </Show>
      <p class="muted small" classList={{ "text-error": props.x.state === "failed" }}>
        {line()}
      </p>
      <Show when={props.x.state === "saved" && props.x.path}>
        <div class="row">
          <button class="btn btn-ghost btn-sm" onClick={run(() => openFile(props.x.path!))}>
            <Icon name="file" />
            {t("files.open")}
          </button>
          <button class="btn btn-ghost btn-sm" onClick={run(() => revealFile(props.x.path!))}>
            <Icon name="folder-open" />
            {t("files.show")}
          </button>
        </div>
      </Show>
    </li>
  );
}

/** Buttons for the actions a device listed in its status. */
/** Volume, mute, play/pause and the ringer mode. */
function SoundControls(props: { node: string; st: DeviceStatus }) {
  const has = (a: string) => props.st.actions.includes(a);
  const run = (name: string, args: Record<string, unknown>) => () =>
    runAction(props.node, name, args).catch((e) => toast(friendlyError(e), "error"));
  // The mode asked for: lit at once, spinning until the phone says so.
  const [ringWant, setRingWant] = createSignal<string | null>(null);
  let ringTimer: ReturnType<typeof setTimeout> | undefined;
  onCleanup(() => clearTimeout(ringTimer));
  createEffect(() => {
    if (ringWant() && props.st.ringer === ringWant()) {
      clearTimeout(ringTimer);
      setRingWant(null);
    }
  });
  const setRinger = (mode: string) => {
    if (mode === props.st.ringer) return;
    setRingWant(mode);
    clearTimeout(ringTimer);
    ringTimer = setTimeout(() => setRingWant(null), 10_000);
    runAction(props.node, "ringer", { mode }).catch((e) => {
      setRingWant(null);
      toast(friendlyError(e), "error");
    });
  };
  const ringers = [
    ["normal", "control.ringerNormal", "ring"],
    ["vibrate", "control.ringerVibrate", "vibrate"],
    ["silent", "control.ringerSilent", "bell-off"],
  ] as const;
  return (
    <>
      <Show when={has("volume") || has("mute")}>
        <CtlRow
          icon={props.st.muted ? "volume-x" : "speaker"}
          label={props.st.volume !== undefined ? t("control.volumeLevel", { level: props.st.volume }) : t("control.volume")}
        >
          <div class="seg" role="group" aria-label={t("control.volume")}>
            <Show when={has("volume")}>
              <button class="seg-btn" aria-label={t("control.quieter")} title={t("control.quieter")} onClick={run("volume", { step: -1 })}>
                <Icon name="volume-low" />
              </button>
              <button class="seg-btn" aria-label={t("control.louder")} title={t("control.louder")} onClick={run("volume", { step: 1 })}>
                <Icon name="speaker" />
              </button>
            </Show>
            <Show when={has("mute")}>
              <button
                class="seg-btn"
                aria-pressed={!!props.st.muted}
                aria-label={t("control.mute")}
                title={props.st.muted ? t("control.unmute") : t("control.mute")}
                onClick={run("mute", { on: !props.st.muted })}
              >
                <Icon name="volume-x" />
              </button>
            </Show>
          </div>
        </CtlRow>
        <Show when={props.st.audioBlocked}>
          <p class="muted small ctl-note">
            <Icon name="alert" size={14} /> {t("control.volumeBlocked")}
          </p>
        </Show>
      </Show>
      <Show when={props.st.volumeFixed}>
        <CtlRow icon="speaker" label={t("control.volume")} hint={t("control.volumeFixed")} />
      </Show>
      {/* Now playing has these keys (and more) when this device takes media controls. */}
      <Show when={has("media") && !props.st.mediaCtl}>
        <CtlRow icon="music" label={t("control.media")}>
          <div class="seg" role="group" aria-label={t("control.media")}>
            <button class="seg-btn" aria-label={t("control.previous")} title={t("control.previous")} onClick={run("media", { key: "previous" })}>
              <Icon name="skip-back" />
            </button>
            <button class="seg-btn" aria-label={t("control.playPause")} title={t("control.playPause")} onClick={run("media", { key: "play_pause" })}>
              <Icon name="play" />
            </button>
            <button class="seg-btn" aria-label={t("control.next")} title={t("control.next")} onClick={run("media", { key: "next" })}>
              <Icon name="skip-forward" />
            </button>
          </div>
        </CtlRow>
      </Show>
      <Show when={has("ringer")}>
        <CtlRow icon="notifications" label={t("control.ringerLabel")}>
          <div class="seg" role="group" aria-label={t("control.ringerLabel")}>
            <For each={ringers}>
              {([mode, label, icon]) => (
                <button
                  class="seg-btn seg-text"
                  classList={{ "is-busy": ringWant() === mode }}
                  aria-pressed={(ringWant() ?? props.st.ringer) === mode}
                  aria-busy={ringWant() === mode}
                  onClick={() => setRinger(mode)}
                >
                  <Icon name={icon} size={16} />
                  {t(label)}
                </button>
              )}
            </For>
          </div>
        </CtlRow>
      </Show>
    </>
  );
}

/** Wi-Fi, Bluetooth, mobile data, hotspot, airplane mode: what the phone
 *  reported, and a tap to switch one. Android lets an app switch few of
 *  them itself, so the phone usually opens the switch for you to tap. */
const SOUND_ACTIONS = ["volume", "mute", "media", "ringer"];

/** How long a connect or disconnect waits for the device's status to show
 *  it (the device pushes its status when it changes). */
const BT_WAIT_MS = 20_000;

/** A device's paired Bluetooth devices: connected first, each with Connect
 *  or Disconnect, spinning until its status says it changed. */
function BtList(props: { node: string; st: DeviceStatus }) {
  // Asked to change: id → wanted state.
  const [waiting, setWaiting] = createSignal<Record<string, boolean>>({});
  createEffect(() => {
    const w = untrack(waiting);
    const done = props.st.btDevices.filter((d) => w[d.id] === d.connected).map((d) => d.id);
    if (done.length) setWaiting((m) => Object.fromEntries(Object.entries(m).filter(([id]) => !done.includes(id))));
  });
  const stopWaiting = (id: string, want: boolean) =>
    setWaiting((m) => (m[id] === want ? Object.fromEntries(Object.entries(m).filter(([k]) => k !== id)) : m));
  const list = () =>
    [...props.st.btDevices].sort((a, b) => Number(b.connected) - Number(a.connected) || a.name.localeCompare(b.name));
  const icon = (kind: string): IconName =>
    kind === "audio" ? "headphones" : kind === "phone" ? "smartphone" : kind === "computer" ? "laptop" : kind === "input" ? "keyboard" : kind === "wearable" ? "watch" : "bluetooth";
  const off = () => props.st.radios.bluetooth === false;
  const toggle = (id: string, want: boolean) => {
    setWaiting((m) => ({ ...m, [id]: want }));
    runAction(props.node, want ? "bt_connect" : "bt_disconnect", { id }).catch((e) => {
      stopWaiting(id, want);
      toast(friendlyError(e), "error");
    });
    setTimeout(() => stopWaiting(id, want), BT_WAIT_MS);
  };
  return (
    <div class="bt-list">
      <Show when={props.st.btDevices.length === 0}>
        <p class="ctl-note">{t("bt.none")}</p>
      </Show>
      <Show when={off() && props.st.btDevices.length > 0}>
        <p class="ctl-note">{t("bt.offHint")}</p>
      </Show>
      <For each={list()}>
        {(d) => (
          <div class="bt-row" classList={{ on: d.connected }}>
            <Icon name={icon(d.kind)} size={18} />
            <div class="bt-name">
              <strong>{d.name}</strong>
              <span class="muted small">{t(d.connected ? "bt.connected" : "bt.notConnected")}</span>
            </div>
            <Show when={d.connected || !off()}>
              <IconBtn
                icon={d.connected ? "bluetooth-off" : "bluetooth-connected"}
                label={`${t(d.connected ? "bt.disconnect" : "bt.connect")} ${d.name}`}
                busy={waiting()[d.id] !== undefined}
                onClick={() => toggle(d.id, !d.connected)}
              />
            </Show>
          </div>
        )}
      </For>
    </div>
  );
}

/** Where the phone is (its owner allows it on the phone, and sees a
 *  notification each time). */
function LocateRow(props: { node: string; st: DeviceStatus; phone: boolean }) {
  const loc = () => props.st.location;
  const name = () => peerName(props.node);
  const off = () =>
    props.st.locationSharing ? undefined : t(props.phone ? "locate.offOn" : "locate.offOnComputer", { name: name() });
  // Waiting for a new position: until it changes, or 40 seconds pass.
  const [waiting, setWaiting] = createSignal(false);
  let before = 0;
  let timer: ReturnType<typeof setTimeout> | undefined;
  onCleanup(() => clearTimeout(timer));
  createEffect(() => {
    const at = loc()?.at ?? 0;
    if (waiting() && at !== before) {
      clearTimeout(timer);
      setWaiting(false);
    }
  });
  const stale = () => !!loc() && minutesSince(loc()!.at) >= STALE_MINUTES;
  const hint = () => {
    if (waiting()) return t("locate.waiting");
    const l = loc();
    if (!l) return off();
    return stale()
      ? t("locate.stale", { ago: agoText(l.at) })
      : t("locate.when", { ago: agoText(l.at), acc: Math.round(l.acc) });
  };
  const locate = () => {
    before = loc()?.at ?? 0;
    runAction(props.node, "locate", {})
      .then((via) => {
        if (via === "queued") {
          toast(t("locate.queued", { name: name() }), "ok");
          return;
        }
        toast(t("locate.asking"));
        setWaiting(true);
        clearTimeout(timer);
        timer = setTimeout(() => {
          if (waiting()) {
            setWaiting(false);
            toast(t("locate.noAnswer", { name: name() }), "error");
          }
        }, 40_000);
      })
      .catch((e) => toast(friendlyError(e), "error"));
  };
  return (
    <CtlRow icon="locate" label={t("locate.title")} hint={<span classList={{ "ctl-stale": stale() && !waiting() }}>{hint()}</span>}>
      <Show when={loc()}>
        {(l) => (
          <button
            class="btn btn-ghost btn-sm"
            title={`${l().lat.toFixed(4)}, ${l().lon.toFixed(4)}`}
            onClick={async () => {
              const r = await commands.openMap(l().lat, l().lon);
              if (r.status === "error") toast(friendlyError(r.error), "error");
            }}
          >
            <Icon name="map" size={16} />
            {t("locate.map")}
          </button>
        )}
      </Show>
      <Gate reason={off()}>
        <button class="btn btn-soft btn-sm" disabled={!!off() || waiting()} aria-busy={waiting()} onClick={locate}>
          <Icon name="locate" />
          {t("locate.locate")}
        </button>
      </Gate>
    </CtlRow>
  );
}

/** How long a Wi-Fi button spins without the status showing it done. */
const WIFI_WAIT_MS = 15_000;

/** The phone's nearby Wi-Fi networks: scan, join one (a password for a
 *  new secured network), leave or rejoin the current one. */
function WifiList(props: { node: string; st: DeviceStatus }) {
  const [asking, setAsking] = createSignal<string | null>(null);
  const [password, setPassword] = createSignal("");
  // This computer's own Wi-Fi, to hand to the phone (its password is read
  // and sent in Rust: it never comes to this page).
  const [mine, setMine] = createSignal<string | null>(null);
  onMount(() => commands.currentWifiName().then(setMine, () => {}));
  const name = () => peerName(props.node);
  const shareMine = () =>
    unwrap(commands.shareWifiTo(props.node)).then(
      (ssid) => toast(t("wifi.shareSent", { ssid, name: name() }), "ok"),
      (e) => toast(friendlyError(e), "error"),
    );
  // What's running there, spinning its button until the status shows it
  // done: "scan" (a new list), "leave"/"rejoin" (the network changed), or
  // the network being joined. Gives up after WIFI_WAIT_MS.
  const [pending, setPending] = createSignal<string | null>(null);
  let pendingFrom = "";
  let pendingTimer: ReturnType<typeof setTimeout> | undefined;
  onCleanup(() => clearTimeout(pendingTimer));
  const netsKey = () => JSON.stringify(props.st.wifiNetworks ?? null);
  const startPending = (what: string) => {
    pendingFrom = what === "scan" ? netsKey() : props.st.wifiSsid ?? "";
    setPending(what);
    clearTimeout(pendingTimer);
    pendingTimer = setTimeout(() => setPending(null), WIFI_WAIT_MS);
  };
  createEffect(() => {
    const p = pending();
    if (!p) return;
    const done = p === "scan" ? netsKey() !== pendingFrom : (props.st.wifiSsid ?? "") !== pendingFrom;
    if (done) {
      clearTimeout(pendingTimer);
      setPending(null);
    }
  });
  const wifi = (args: Record<string, unknown>, what?: string) => {
    if (what) startPending(what);
    return runAction(props.node, "wifi", args).catch((e) => {
      setPending(null);
      toast(friendlyError(e), "error");
    });
  };
  const join = (n: WifiNetwork) => {
    if (n.secure && !n.saved) {
      setPassword("");
      setAsking(n.ssid);
    } else {
      wifi({ op: "connect", ssid: n.ssid }, n.ssid);
    }
  };
  const sendPassword = (e: Event) => {
    e.preventDefault();
    const ssid = asking();
    if (!ssid || password().length < 8) return;
    wifi({ op: "connect", ssid, password: password() }, ssid);
    setAsking(null);
  };
  return (
    <div class="stack">
      <CtlRow
        icon="wifi"
        label={props.st.wifiSsid ? t("wifi.on", { ssid: props.st.wifiSsid }) : t("wifi.title")}
      >
        <IconBtn icon="refresh" label={props.st.wifiNetworks ? t("wifi.rescan") : t("wifi.scan")} busy={pending() === "scan"} onClick={() => wifi({ op: "scan" }, "scan")} />
        <Show when={props.st.wifiSsid}>
          <IconBtn icon="wifi-off" label={t("wifi.disconnect")} busy={pending() === "leave"} onClick={() => wifi({ op: "disconnect" }, "leave")} />
        </Show>
        <Show when={!props.st.wifiSsid && props.st.radios.wifi}>
          <IconBtn icon="wifi" label={t("wifi.reconnect")} busy={pending() === "rejoin"} onClick={() => wifi({ op: "reconnect" }, "rejoin")} />
        </Show>
      </CtlRow>
      <Show when={mine()}>
        {(ssid) => (
          <button class="btn btn-soft btn-sm wifi-share" title={t("wifi.shareHint", { name: name() })} onClick={shareMine}>
            <Icon name="send" />
            {t("wifi.share", { ssid: ssid(), name: name() })}
          </button>
        )}
      </Show>
      <Show when={props.st.wifiScanNeeds}>
        <p class="ctl-note">
          {props.st.wifiScanNeeds === "location"
            ? t("wifi.needsLocation")
            : props.st.wifiScanNeeds === "background"
              ? t("wifi.needsBackground")
              : t("wifi.needsPermission")}
        </p>
      </Show>
      <Show when={props.st.wifiNetworks}>
        {(nets) => (
          <ul class="wifi-list">
            <For each={nets()} fallback={<li class="muted small">{t("wifi.none")}</li>}>
              {(n) => (
                <li class="row">
                  <span class="grow">
                    {n.ssid}
                    <span class="muted small">
                      {" "}
                      {/* Bars and a padlock to see; words to hear. */}
                      <span aria-hidden="true">
                        {"▂▄▆█".slice(0, Math.max(1, n.signal))}
                        {n.secure ? " 🔒" : ""}
                      </span>
                      <span class="sr-only">
                        {t("a11y.wifiSignal", { n: Math.max(1, Math.min(4, n.signal)) })}
                        {n.secure ? `, ${t("a11y.wifiSecure")}` : ""}
                      </span>
                      {n.current ? ` · ${t("wifi.connected")}` : n.saved ? ` · ${t("wifi.saved")}` : ""}
                    </span>
                  </span>

                  <Show when={!n.current}>
                    <IconBtn icon="wifi" label={`${t("wifi.join")} ${n.ssid}`} busy={pending() === n.ssid} onClick={() => join(n)} />
                  </Show>
                </li>
              )}
            </For>
          </ul>
        )}
      </Show>
      <Show when={asking()}>
        {(ssid) => (
          <form class="row" onSubmit={sendPassword}>
            <input
              class="grow"
              type="password"
              placeholder={t("wifi.password", { ssid: ssid() })}
              aria-label={t("wifi.password", { ssid: ssid() })}
              value={password()}
              onInput={(e) => setPassword(e.currentTarget.value)}
            />
            <button class="btn btn-soft btn-sm" type="submit" disabled={password().length < 8}>
              <Icon name="wifi" />
              {t("wifi.join")}
            </button>
            <button class="btn btn-ghost btn-sm" type="button" onClick={() => setAsking(null)}>
              <Icon name="close" />
              {t("wifi.cancel")}
            </button>
          </form>
        )}
      </Show>
    </div>
  );
}

/** Back, Home, recent apps, notifications, Quick Settings, Lock on the
 *  phone (its Accessibility service presses them). */
function KeyRow(props: { node: string; st: DeviceStatus }) {
  const off = () =>
    props.st.secureMode
      ? t("control.secureMode", { name: peerName(props.node) })
      : props.st.helper === false
        ? t("control.keysOff", { name: peerName(props.node) })
        : undefined;
  const keys = [
    ["back", "control.key.back", "arrow-left"],
    ["home", "control.key.home", "circle-dot"],
    ["recents", "control.key.recents", "square"],
    ["notifications", "control.key.notifications", "notifications"],
    ["quick_settings", "control.key.quickSettings", "control"],
    ["lock", "control.key.lock", "lock"],
  ] as const;
  const press = (key: string) => () =>
    runAction(props.node, "key", { key }).catch((e) => toast(friendlyError(e), "error"));
  return (
    <>
      <div class="key-grid" role="group" aria-label={t("control.keyLabel")}>
        <For each={keys}>
          {([key, label, icon]) => (
            <Gate reason={off()}>
              {/* The phone's own navigation symbols; the name on hover and
                  for screen readers. */}
              <button class="key-btn" title={t(label)} disabled={!!off()} onClick={press(key)}>
                <Icon name={icon} size={18} />
                <span>{t(label)}</span>
              </button>
            </Gate>
          )}
        </For>
      </div>
      {/* The phone helper is off on purpose (banking apps): say so. */}
      <Show when={props.st.secureMode}>
        <p class="ctl-note">{t("control.helperSecure")}</p>
      </Show>
    </>
  );
}

/** Type a number; the phone opens its dialer with it (it doesn't call). */
function DialRow(props: { node: string }) {
  const [number, setNumber] = createSignal("");
  const name = () => peerName(props.node);
  const send = (e: Event) => {
    e.preventDefault();
    const n = number().replace(/[^0-9+*#]/g, "");
    if (!n) return;
    runAction(props.node, "dial", { number: n })
      .then((via) => {
        toast(via === "queued" ? t("control.dialQueued", { name: name() }) : t("control.dialSent", { name: name() }), "ok");
        setNumber("");
      })
      .catch((err) => toast(friendlyError(err), "error"));
  };
  return (
    <form class="composer" onSubmit={send}>
      <input
        type="tel"
        placeholder={t("control.dialPlaceholder")}
        value={number()}
        onInput={(e) => setNumber(e.currentTarget.value)}
        aria-label={t("control.dialLabel")}
      />
      <button class="btn btn-primary" type="submit" disabled={!number().trim()}>
        <Icon name="call" />
        {t("control.dial")}
      </button>
    </form>
  );
}

/** Connect to `node` for a feature, unless it's connected or already being
 *  woken; once it is, ask what it offers (its status fills the tabs). */
export function connectFor(node: string) {
  const ask = () => void requestStatus(node).catch(() => {});
  if (isOnlineNow(node)) {
    if (!state.status[node]) ask();
    return;
  }
  if (!isWaking(node)) void wake(node, ask);
}

/** A tab whose features wait for the device: connecting, or a Connect. */
function TabWaiting(props: { node: string }) {
  const name = () => peerName(props.node);
  const busy = () => isWaking(props.node) || isOnlineNow(props.node);
  return (
    <div class="tab-waiting">
      <Icon name={busy() ? "link-connecting" : "link-offline"} class={busy() ? "feat-spin" : undefined} />
      <strong>{busy() ? t("device.tabConnecting", { name: name() }) : t("device.tabOffline", { name: name() })}</strong>
      <p class="muted small">{t("device.tabWaiting", { name: name() })}</p>
      <Show when={!busy()}>
        <button class="btn btn-primary" onClick={() => connectFor(props.node)}>
          <Icon name="connect" />
          {t("device.tabConnect")}
        </button>
      </Show>
    </div>
  );
}
