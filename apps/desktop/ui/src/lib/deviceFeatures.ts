// What a device can do, in one list (the capability registry): the Overview's
// pinned actions, its "All features" directory, the command palette and its
// synonyms all come from it. Each feature says
//   - which group it is in (the directory's six, or hidden "settings"),
//   - how it opens (`interaction`: at once, a popover, a dialog, a drawer or a
//     workspace page; `panel` names the popover or drawer),
//   - which devices offer it (`offered`, from the device's status),
//   - what it needs (online, unlocked) and what may be off there.
// featureState turns that and the device's status into one state:
//   ok          ready, runs at once
//   offline     the device isn't reachable: the row stays, says why, doesn't act
//   locked      a locked phone: fix "Unlock" (when it can be unlocked from here)
//   permission  something on the device is off or not allowed (its Accessibility
//               helper, Screen Recording): the reason says what and where
//   disabled    its owner switched it off there (location sharing, no shared
//               folders): the reason says so
//   unsupported the device can't do it: left out of the directory
//
// Where each state's data comes from (the device's status, `state.status[node]`,
// is what the device last pushed: lib/core.ts ← Tauri event `device-status-event`
// ← crates/mdcore; a missing field means "it didn't say", which counts as off):
//   actions[]      what it takes (screen, input, run, dial, key, volume, lock...)
//   phoneData      a phone that shares texts, calls, contacts with devices allowed "phone"
//   helper         phone's Accessibility helper on; false = off (secureMode: on purpose)
//   locked         phone locked behind a PIN/pattern/password
//   locationSharing  its own switch for "let your computers see where I am"
//   screenNeeds    why a computer can't be watched (screen_recording, ...; "unsupported")
//   sharedFolders  how many folders it lets you browse (absent: older app)
//   link state     (ui.tsx linkStateOf ← presence/links) direct|relay = reachable

import { peerName, runAction, state } from "./core";
import { pageKind } from "./pageLayout";
import { quickGetClipboard, quickRing, quickSendClipboard, quickSendFile, quickSendFolder } from "./quickActions";
import { isOnlineNow, wake } from "./wake";
import { canUnlock, openUnlock, phoneLocked } from "./unlockGate";
import { toast } from "../components/ui";
import { friendlyError } from "./words";
import type { IconName, Tone } from "../components/Icon";
import { t, type Key } from "../i18n";

export type FeatureGroup = "screen" | "files" | "camera" | "talk" | "media" | "find" | "automation" | "settings";
export const GROUPS: { id: FeatureGroup; icon: IconName; label: Key }[] = [
  { id: "screen", icon: "screen", label: "feat.group.screen" },
  { id: "files", icon: "files", label: "feat.group.files" },
  { id: "camera", icon: "camera", label: "feat.group.camera" },
  { id: "talk", icon: "chat", label: "feat.group.talk" },
  { id: "media", icon: "music", label: "feat.group.media" },
  { id: "find", icon: "locate", label: "feat.group.find" },
  { id: "automation", icon: "workflow", label: "feat.group.automation" },
  { id: "settings", icon: "settings", label: "feat.group.settings" },
];
/** The groups "All features" shows (settings features live in the header menu and Details drawer). */
export const DIRECTORY_GROUPS: FeatureGroup[] = ["screen", "files", "camera", "automation", "talk", "media", "find"];

export type FeatureStateKind = "ok" | "offline" | "locked" | "permission" | "disabled" | "unsupported";
export type FeatureFix = { label: string; run: () => unknown };
export type FeatureState = { kind: FeatureStateKind; reason?: string; fix?: FeatureFix };
export type Interaction = "instant" | "popover" | "dialog" | "drawer" | "workspace";
export type PanelId = "volume" | "media" | "dialpad" | "permissions" | "details" | "health";

export type Feature = {
  id: string;
  icon: IconName;
  tone: Tone;
  group: FeatureGroup;
  label: (node: string) => string;
  /** Words people search for it by (other than its name). */
  keywords: Key;
  /** How it opens: at once, a popover, a dialog, a drawer or a workspace page. */
  interaction: Interaction;
  /** The popover or drawer it opens (interaction popover/drawer). */
  panel?: PanelId;
  /** Offered by this device (its status). */
  offered: (node: string) => boolean;
  /** Where it is on the page (the workspace, or the tile a drawer falls back to). */
  go?: (node: string) => { tab: string; tile?: string };
  run?: (node: string) => unknown;
  online?: boolean;
  unlock?: boolean;
  /** Something on the device it needs that isn't allowed or on (the reason). */
  blocked?: (node: string) => string | undefined;
  /** Its owner switched it off there (the reason). */
  disabled?: (node: string) => string | undefined;
};

const st = (n: string) => state.status[n];
const has = (n: string, a: string) => !!st(n)?.actions.includes(a);
const android = (n: string) => st(n)?.platform === "android";
const helperOff = (n: string) =>
  st(n)?.secureMode ? t("control.secureMode", { name: peerName(n) }) : st(n)?.helper === false ? t("control.keysOff", { name: peerName(n) }) : undefined;
const isTv = (n: string) => state.kinds[n]?.form === "tv";
const fail = (e: unknown) => toast(friendlyError(e), "error");
const lockNow = (n: string) =>
  runAction(n, "lock", {}).then(() => toast(t("feat.a.locking", { name: peerName(n) }), "ok"), fail);
/** Why a computer's screen can't be shared yet, in words ("unsupported" is not a reason: it is hidden). */
const screenBlocked = (n: string) => {
  const why = st(n)?.screenNeeds;
  if (!why || why === "unsupported" || android(n)) return undefined;
  const key = ["screen_recording", "gst_pipewire", "portal", "imagemagick"].includes(why) ? why : undefined;
  return key ? t(`screen.needs.${key}` as "screen.needs.portal", { name: peerName(n) }) : undefined;
};

export const FEATURES: Feature[] = [
  // Screen & control
  {
    id: "screen", icon: "screen", tone: "cyan", group: "screen", keywords: "feat.kw.screen", interaction: "workspace",
    label: (n) => (pageKind(n) === "phone" ? t("quick.viewScreen") : has(n, "input") ? t("screen.titleControl") : t("quick.viewScreen")),
    offered: (n) => has(n, "screen") && st(n)?.screenNeeds !== "unsupported", go: () => ({ tab: "remote", tile: "screen" }), online: true, unlock: true, blocked: screenBlocked,
  },
  {
    id: "camera", icon: "camera", tone: "cyan", group: "camera", keywords: "feat.kw.camera", interaction: "workspace", label: () => t("camera.title"),
    offered: (n) => !!st(n)?.cameraView && android(n), go: () => ({ tab: "camera", tile: "camera" }), online: true, unlock: true,
  },
  {
    id: "tv-remote", icon: "remote", tone: "violet", group: "screen", keywords: "feat.kw.tvRemote", interaction: "workspace", label: () => t("feat.a.tvRemote"),
    offered: (n) => isTv(n) && has(n, "key"), go: () => ({ tab: "remote", tile: "keys" }), online: true, blocked: helperOff,
  },
  {
    id: "keys", icon: "keyboard", tone: "violet", group: "screen", keywords: "feat.kw.keys", interaction: "workspace", label: () => t("control.group.keys"),
    offered: (n) => has(n, "key") && !isTv(n), go: () => ({ tab: "remote", tile: "keys" }), online: true, unlock: true, blocked: helperOff,
  },
  {
    id: "launch-app", icon: "apps", tone: "blue", group: "screen", keywords: "feat.kw.launchApp", interaction: "workspace", label: () => t("feat.a.launchApp"),
    offered: (n) => has(n, "launch"), go: () => ({ tab: "talk", tile: "notify" }), online: true, unlock: true,
  },
  // Files (the clipboard is under Screen & clipboard, the camera on Camera)
  { id: "send-file", icon: "send-file", tone: "blue", group: "files", keywords: "feat.kw.sendFile", interaction: "instant", label: () => t("quick.sendFile"), offered: () => true, run: quickSendFile },
  { id: "send-folder", icon: "send-folder", tone: "blue", group: "files", keywords: "feat.kw.sendFolder", interaction: "instant", label: () => t("feat.a.sendFolder"), offered: () => true, run: quickSendFolder },
  { id: "send-clip", icon: "send-clip", tone: "cyan", group: "screen", keywords: "feat.kw.clipboard", interaction: "instant", label: () => t("quick.sendClipboard"), offered: () => true, run: quickSendClipboard },
  { id: "get-clip", icon: "get-clip", tone: "cyan", group: "screen", keywords: "feat.kw.clipboard", interaction: "instant", label: () => t("quick.getClipboard"), offered: () => true, run: quickGetClipboard, online: true },
  {
    id: "browse", icon: "folder-open", tone: "blue", group: "files", keywords: "feat.kw.browse", interaction: "workspace", label: () => t("browse.title"), offered: () => true,
    go: () => ({ tab: "files", tile: "browse" }), online: true, unlock: true,
    disabled: (n) => (st(n)?.sharedFolders === 0 ? t("feat.a.noFolders", { name: peerName(n) }) : undefined),
  },
  { id: "photos", icon: "image", tone: "violet", group: "files", keywords: "feat.kw.photos", interaction: "workspace", label: () => t("photos.title"), offered: (n) => has(n, "gallery"), go: () => ({ tab: "files", tile: "photos" }), online: true, unlock: true },
  { id: "sync", icon: "folder-sync", tone: "green", group: "files", keywords: "feat.kw.sync", interaction: "dialog", label: () => t("sync.title"), offered: () => true, go: () => ({ tab: "files", tile: "sync" }) },
  {
    id: "insert", icon: "scan", tone: "amber", group: "camera", keywords: "feat.kw.insert", interaction: "workspace", label: () => t("insert.title"),
    offered: (n) => !!st(n)?.insertCapture && android(n), go: () => ({ tab: "camera", tile: "insert" }), online: true, unlock: true,
  },
  { id: "open-link", icon: "connect", tone: "cyan", group: "files", keywords: "feat.kw.link", interaction: "workspace", label: () => t("control.openLink"), offered: () => true, go: () => ({ tab: "find", tile: "open-link" }) },
  // Messages & calls
  { id: "chat", icon: "chat", tone: "blue", group: "talk", keywords: "feat.kw.chat", interaction: "workspace", label: () => t("chat.title"), offered: () => true, go: () => ({ tab: "talk", tile: "chat" }) },
  { id: "notifications", icon: "notifications", tone: "amber", group: "talk", keywords: "feat.kw.notifications", interaction: "workspace", label: () => t("notifications.title"), offered: () => true, go: () => ({ tab: "talk", tile: "notifications" }) },
  {
    id: "call", icon: "call", tone: "green", group: "talk", keywords: "feat.kw.call", interaction: "drawer", panel: "dialpad", label: () => t("control.dial"),
    offered: (n) => has(n, "dial") || !!st(n)?.phoneData,
    go: (n) => (st(n)?.phoneData ? { tab: "talk", tile: "phone-call" } : { tab: "talk", tile: "dial" }), online: true, unlock: true,
  },
  { id: "texts", icon: "sms", tone: "green", group: "talk", keywords: "feat.kw.texts", interaction: "workspace", label: () => t("feat.texts"), offered: (n) => !!st(n)?.phoneData, go: () => ({ tab: "talk", tile: "phone-sms" }), online: true, unlock: true },
  { id: "contacts", icon: "contact", tone: "green", group: "talk", keywords: "feat.kw.contacts", interaction: "workspace", label: () => t("feat.contacts"), offered: (n) => !!st(n)?.phoneData, go: () => ({ tab: "talk", tile: "phone-contacts" }), online: true, unlock: true },
  // Media & audio
  { id: "now-playing", icon: "music", tone: "violet", group: "media", keywords: "feat.kw.media", interaction: "popover", panel: "media", label: () => t("media.title"), offered: (n) => !!st(n)?.mediaCtl || !!state.playing[n], go: () => ({ tab: "media", tile: "now-playing" }), online: true },
  {
    id: "volume", icon: "speaker", tone: "green", group: "media", keywords: "feat.kw.sound", interaction: "popover", panel: "volume", label: () => t("feat.a.volume"),
    offered: (n) => ["volume", "mute", "ringer"].some((a) => has(n, a)), go: () => ({ tab: "find", tile: "phone-settings" }), online: true,
  },
  { id: "phone-audio", icon: "mic", tone: "violet", group: "media", keywords: "feat.kw.phoneAudio", interaction: "workspace", label: () => t("phoneAudio.title"), offered: (n) => !!st(n)?.audioSource && android(n), go: () => ({ tab: "media", tile: "phone-audio" }), online: true },
  { id: "computer-audio", icon: "speaker", tone: "violet", group: "media", keywords: "feat.kw.computerAudio", interaction: "workspace", label: () => t("computerAudio.title"), offered: (n) => !!st(n)?.audioSink && android(n), go: () => ({ tab: "media", tile: "computer-audio" }), online: true },
  // Find (ring, where it is, waking, locking)
  { id: "ring", icon: "ring", tone: "amber", group: "find", keywords: "feat.kw.ring", interaction: "instant", label: () => t("control.ring"), offered: () => true, run: quickRing },
  {
    id: "locate", icon: "find", tone: "violet", group: "find", keywords: "feat.kw.locate", interaction: "instant", label: () => t("quick.find"),
    offered: (n) => has(n, "locate"), online: true,
    run: (n) => runAction(n, "locate", {}).then(() => toast(t("locate.asking"))).catch(fail),
    disabled: (n) => (st(n)?.locationSharing ? undefined : t("locate.offOn", { name: peerName(n) })),
  },
  {
    id: "wake", icon: "power", tone: "green", group: "find", keywords: "feat.kw.wake", interaction: "instant", label: () => t("feat.a.wake"),
    offered: () => true, run: (n) => wake(n),
    disabled: (n) => (isOnlineNow(n) ? t("feat.a.alreadyOnline", { name: peerName(n) }) : undefined),
  },
  { id: "lock-screen", icon: "lock", tone: "red", group: "find", keywords: "feat.kw.lockScreen", interaction: "instant", label: () => t("feat.a.lockScreen"), offered: (n) => has(n, "lock") && !android(n), run: lockNow, online: true },
  { id: "lost", icon: "lock", tone: "red", group: "find", keywords: "feat.kw.lost", interaction: "workspace", label: () => t("palette.lost"), offered: (n) => has(n, "lost") && android(n), go: () => ({ tab: "overview" }), online: true },
  { id: "keep-awake", icon: "clock", tone: "amber", group: "find", keywords: "feat.kw.keepAwake", interaction: "workspace", label: () => t("keepAwake.label"), offered: (n) => has(n, "keep_awake"), go: () => ({ tab: "find", tile: "phone-settings" }), online: true },
  {
    id: "radios", icon: "wifi", tone: "blue", group: "find", keywords: "feat.kw.radios", interaction: "workspace", label: () => t("control.group.radios"),
    offered: (n) => has(n, "radio") || has(n, "wifi"), go: () => ({ tab: "find", tile: "phone-settings" }), online: true, unlock: true,
  },
  // Automation
  { id: "commands", icon: "terminal", tone: "violet", group: "automation", keywords: "feat.kw.commands", interaction: "drawer", label: () => t("run.title"), offered: (n) => has(n, "run"), go: () => ({ tab: "remote", tile: "commands" }), online: true },
  { id: "schedules", icon: "calendar", tone: "amber", group: "automation", keywords: "feat.kw.schedules", interaction: "workspace", label: () => t("schedule.title"), offered: () => true, go: () => ({ tab: "find", tile: "schedules" }) },
  // Device management (header menu and Details drawer, not the directory)
  { id: "permissions", icon: "shield", tone: "green", group: "settings", keywords: "feat.kw.permissions", interaction: "drawer", panel: "permissions", label: () => t("perm.title"), offered: () => true, go: () => ({ tab: "find", tile: "permissions" }) },
  { id: "details", icon: "info", tone: "blue", group: "settings", keywords: "feat.kw.details", interaction: "drawer", panel: "details", label: () => t("quick.details"), offered: () => true },
  { id: "health", icon: "health", tone: "green", group: "settings", keywords: "feat.kw.health", interaction: "drawer", panel: "health", label: () => t("health.title"), offered: () => true },
];

/** Old ids (a saved pin, a link) that moved to another feature. */
const ALIAS: Record<string, string> = { sound: "volume" };

export const featureById = (id: string) => FEATURES.find((f) => f.id === (ALIAS[id] ?? id));

/** The features this device offers (with no status yet: the ones every
 *  device has, so the list doesn't jump when it comes). */
export const offeredFeatures = (node: string) => FEATURES.filter((f) => f.offered(node));

/** Open a panel (the global host, components/panels). Loaded on use: the panels import this registry. */
const openPanelLater = (id: PanelId, node: string) => import("../components/panels").then((m) => m.openPanel(id, node));

/** Its state now (see the top of this file for what each comes from). */
export function featureState(f: Feature, node: string): FeatureState {
  if (!f.offered(node)) return { kind: "unsupported" };
  if (f.online && !isOnlineNow(node)) return { kind: "offline", reason: t("feat.state.offlineHint", { name: peerName(node) }) };
  const why = f.blocked?.(node);
  if (why) return { kind: "permission", reason: why, fix: { label: t("feat.a.fixReview"), run: () => openPanelLater("permissions", node) } };
  if (f.unlock && phoneLocked(node)) {
    return {
      kind: "locked",
      reason: t("unlock.needed", { name: peerName(node) }),
      fix: canUnlock(node) ? { label: t("feat.a.fixUnlock"), run: () => openUnlock(node) } : undefined,
    };
  }
  const off = f.disabled?.(node);
  if (off) return { kind: "disabled", reason: off };
  return { kind: "ok" };
}

/** Does the query match it: every word in its name, group or keywords. */
export function featureMatches(f: Feature, node: string, query: string): boolean {
  const g = GROUPS.find((x) => x.id === f.group)!;
  const hay = `${f.label(node)} ${t(g.label)} ${t(f.keywords)}`.toLowerCase();
  return query.toLowerCase().split(/\s+/).filter(Boolean).every((w) => hay.includes(w));
}

// --- kinds of device and their pinned actions ------------------------------------
export type DeviceClass = "phone" | "computer" | "tv" | "headless";

/** What kind of device: a TV (its form says "tv"), a phone (any handheld), a
 *  headless computer (its status says it can't share a screen: no display),
 *  else a computer. */
export function deviceClass(node: string): DeviceClass {
  if (isTv(node)) return "tv";
  if (pageKind(node) === "phone") return "phone";
  const s = st(node);
  if (s && (s.screenNeeds === "unsupported" || (s.actions.length > 0 && !s.actions.includes("screen")))) return "headless";
  return "computer";
}

// The guide's table, by feature id. Missing there: "Restart" (no restart action exists).
const DEFAULT_PINS: Record<DeviceClass, string[]> = {
  phone: ["screen", "send-file", "call", "ring"],
  computer: ["screen", "send-file", "send-clip", "commands"],
  tv: ["tv-remote", "volume", "launch-app", "now-playing"],
  headless: ["commands", "browse", "details"],
};

/** The pins a device starts with (before it offers anything: filter by `offered`). */
export const defaultPins = (node: string): string[] => DEFAULT_PINS[deviceClass(node)].slice();

// --- pinned actions (per device, this computer only) --------------------------
const PIN_STORE = "md.pins.";
export const MAX_PINS = 8;

/** The pinned features, in their order (only ones it offers, when not saved). */
export function pinsOf(node: string): string[] {
  let ids: string[] | null = null;
  try {
    const v = JSON.parse(localStorage.getItem(PIN_STORE + node) ?? "null");
    if (Array.isArray(v)) ids = v.filter((x): x is string => typeof x === "string");
  } catch {
    /* unreadable: the defaults */
  }
  const list = ids ?? defaultPins(node).filter((id) => featureById(id)?.offered(node)).slice(0, 4);
  return list.map((id) => featureById(id)?.id).filter((id): id is string => !!id);
}

export function savePins(node: string, ids: string[]) {
  try {
    localStorage.setItem(PIN_STORE + node, JSON.stringify(ids.slice(0, MAX_PINS)));
  } catch {
    /* no storage: the defaults next time */
  }
}
