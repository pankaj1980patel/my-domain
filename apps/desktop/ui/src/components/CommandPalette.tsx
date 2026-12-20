// The command palette: Cmd+K (Ctrl+K elsewhere) anywhere in the window
// opens a search box over everything you can do. For each paired device:
// open its page, ring it, send it the clipboard or a file, and the actions it
// lists in its status (the device page's buttons); this computer's own
// actions; your notes ("New note", and each note by its title); Read later
// ("Save copied link to Read later", and each unread link to open); and the
// app's places (Settings and its sections, Help and each of its topics).
//
// Actions that need more from you (a number to call, a lost-mode message)
// open the device's page instead of running blind. Ones that can't run now
// show greyed with the reason. The last few run come first.
//
// Below the actions, what you typed is also searched across what this
// computer keeps (lib/search.ts): messages, notes, clipboard, notifications, files,
// synced folders, Help and more, a few per group, with the words marked.
// Enter on one opens it where it lives; the last option opens the Search
// screen with every result.

import { createEffect, createMemo, createSignal, For, on, onCleanup, onMount, Show } from "solid-js";
import { listen } from "@tauri-apps/api/event";
import { commands, type LocalActions } from "../bindings";
import {
  askInsert,
  mediaCommand,
  peerName,
  pickAndSendFile,
  pickAndSendFolder,
  pullClipboard,
  requestStatus,
  ringDevice,
  runAction,
  runLocalAction,
  sendClipboardTo,
  state,
  unwrap,
  RADIOS,
  type DeviceStatus,
  type Radio,
} from "../lib/core";
import { DEVICE_PRESETS, LOCAL_PRESETS, offeredPresets, type Preset } from "../lib/presets";
import { sortedNotes } from "../lib/notes";
import { openLink, saveCopiedLink, sortedReadLater } from "../lib/readLater";
import { copiedLink, openDownloadPicker, requestDownload } from "../lib/remoteDownload";
import { friendlyError } from "../lib/words";
import { toast } from "./ui";
import { TOPICS } from "../help/topics";
import { KIND_LABEL, queryWords, searchAll, type Found, type FoundGroup } from "../lib/search";
import { FoundText } from "./Found";
import { t, tn, type Key } from "../i18n";
import { Icon, type IconName } from "./Icon";
import { actionsFor, activate, namedDevice, score, wordsOf } from "../lib/paletteActions";
import "../styles/palette.css";

/** A row's icon from what it does (its id), so rows read at a glance. */
function cmdIcon(id: string): IconName {
  const head = id.split(":")[0];
  if (head.startsWith("place.settings")) return "settings";
  if (head.startsWith("place.help")) return "help";
  if (head.startsWith("note.") || head === "note" || head === "place.notes") return "notes";
  if (head.startsWith("readLater") || head === "place.readLater" || head === "download.copied") return "readLater";
  switch (head) {
    case "open":
      return "devices";
    case "ring":
      return "ring";
    case "clip":
    case "getclip":
      return "send-clip";
    case "file":
    case "folder":
      return "send-file";
    case "lock":
      return "lock";
    case "locate":
      return "locate";
    case "link":
    case "place.linksMap":
      return "connect";
    case "place.home":
      return "devices";
    case "place.timers":
      return "timers";
    case "place.activity":
      return "activity";
    case "place.transfers":
      return "files";
    case "place.search":
      return "search";
    case "download":
      return "files";
    default:
      return head.startsWith("place.") ? "control" : "control";
  }
}

const FOUND_ICON: Partial<Record<string, IconName>> = {
  devices: "devices",
  messages: "chat",
  notes: "notes",
  read_later: "readLater",
  clipboard: "clipboard",
  notifications: "notifications",
  transfers: "files",
  settings: "settings",
  help: "help",
};

export type Place = "home" | "linksMap" | "notes" | "timers" | "readLater" | "activity" | "transfers" | "settings" | "help";

type Cmd = {
  /** Stable across openings: the recents list keeps these. */
  id: string;
  label: string;
  /** Where it acts: a device's name, "This computer" or "Go to". */
  group: string;
  /** Why it can't run now (shown greyed with this). */
  disabled?: string;
  /** Other words it's found by ("mirror" for the screen). */
  keywords?: string;
  run: () => unknown;
  /** From the device page's feature list (lib/paletteActions.ts). */
  node?: string;
  icon?: IconName;
  /** Its feature group ("Screen & control"), and why it can't run. */
  sub?: string;
  state?: { kind: string; label: string };
  /** A heading above this row (the first of a section). */
  heading?: string;
  /** In the device-scoped section: the device is named by the heading. */
  scoped?: boolean;
};

/** Palette commands the device-page registry now covers (the registry's
 *  action shows instead, with its state): legacy id -> feature id. */
const COVERED: Record<string, string> = {
  ring: "ring",
  clip: "send-clip",
  file: "send-file",
  screen: "screen",
  camera: "camera",
  dial: "call",
  lost: "lost",
  gallery: "photos",
  locate: "locate",
};
/** Device-scoped actions shown before anything is typed. */
const SCOPED_IDLE = 10;
const STATE_LABEL: Record<string, Key> = {
  offline: "feat.state.offline",
  locked: "feat.state.locked",
  permission: "feat.state.permission",
  disabled: "palette.state.disabled",
};

/** The words a device's command is also found by: its feature's, from the
 *  device page's feature list (deviceFeatures.ts). */
const CMD_KEYWORDS: Record<string, Key> = {
  ring: "feat.kw.ring",
  clip: "feat.kw.clipboard",
  getclip: "feat.kw.clipboard",
  file: "feat.kw.sendFile",
  folder: "feat.kw.sendFile",
  link: "feat.kw.link",
  torch: "feat.kw.radios",
  louder: "feat.kw.sound",
  quieter: "feat.kw.sound",
  mute: "feat.kw.sound",
  media: "feat.kw.media",
  "media-play-pause": "feat.kw.media",
  "media-next": "feat.kw.media",
  "media-previous": "feat.kw.media",
  locate: "feat.kw.locate",
  radio: "feat.kw.radios",
  key: "feat.kw.keys",
  run: "feat.kw.commands",
  dial: "feat.kw.call",
  lost: "feat.kw.lost",
  screen: "feat.kw.screen",
  camera: "feat.kw.camera",
  "insert-photo": "feat.kw.insert",
  "insert-scan": "feat.kw.insert",
  screen_settings: "feat.kw.radios",
  gallery: "feat.kw.photos",
  wifi: "feat.kw.radios",
  download: "feat.kw.browse",
};
const keywordsFor = (id: string) => {
  const k = CMD_KEYWORDS[id] ?? CMD_KEYWORDS[id.split(".")[0]];
  return k ? t(k) : undefined;
};

const RECENT_KEY = "palette.recent";
const MAX_RECENT = 8;
const MAX_SHOWN = 60;
/** Search results per group in the palette (the Search screen has more). */
const FOUND_PER_GROUP = 3;
/** How long typing must pause before searching. */
const SEARCH_DELAY = 120;

/** One row of the list: an action, a search result, or "see all". */
type Entry = { type: "cmd"; cmd: Cmd } | { type: "hit"; hit: Found } | { type: "all" };

/** The palette action a result would repeat (devices, notes, Help,
 *  Settings). */
function sameAs(f: Found): string | null {
  if (f.kind === "devices") return `open:${f.id}`;
  if (f.kind === "notes") return `note.${f.id}`;
  if (f.kind === "read_later") return `readLater.${f.id}`;
  if (f.kind === "help") return `place.help.${f.id}`;
  if (f.kind === "settings") return `place.settings.${f.id}`;
  return null;
}

function loadRecent(): string[] {
  try {
    const v = JSON.parse(localStorage.getItem(RECENT_KEY) ?? "[]");
    return Array.isArray(v) ? v.filter((x): x is string => typeof x === "string").slice(0, MAX_RECENT) : [];
  } catch {
    return [];
  }
}

function saveRecent(list: string[]) {
  try {
    localStorage.setItem(RECENT_KEY, JSON.stringify(list.slice(0, MAX_RECENT)));
  } catch {
    // Storage full or off: recents just aren't kept.
  }
}

/** Every typed word is in the label, the group (device name) or the
 *  words it's also found by. */
export function matches(c: { label: string; group: string; keywords?: string }, query: string): boolean {
  const hay = `${c.label} ${c.group} ${c.keywords ?? ""}`.toLowerCase();
  return query
    .toLowerCase()
    .split(/\s+/)
    .filter(Boolean)
    .every((w) => hay.includes(w));
}

const isMac = () => /mac/i.test(navigator.platform || navigator.userAgent);

/** Report how a sent action went: on its way, or waiting for the device. */
const report = (what: string, name: string) => (via: string) =>
  toast(via === "queued" ? t("palette.queued", { what, name }) : t("palette.sent", { what, name }), "ok");

const fail = (e: unknown) => toast(friendlyError(e), "error");

/** The commands for one paired device. */
function deviceCommands(node: string, name: string, onDevice: (node: string) => void): Cmd[] {
  const live = !!state.links[node];
  const st: DeviceStatus | undefined = state.status[node];
  const has = (a: string) => !!st?.actions.includes(a);
  const out: Cmd[] = [];
  const add = (id: string, label: string, run: () => unknown, disabled?: string) =>
    out.push({ id: `${id}:${node}`, label, group: name, run, disabled, keywords: keywordsFor(id) });
  /** An action sent the way the device page's buttons send it. */
  const act = (id: string, label: string, action: string, args: Record<string, unknown>, disabled?: string) =>
    add(id, label, () => runAction(node, action, args).then(report(label, name), fail), disabled);
  /** Needs more from you: opens the device's page. */
  const page = (id: string, label: string) => add(id, label, () => onDevice(node));

  add("open", t("palette.open", { name }), () => onDevice(node));
  add("ring", t("palette.ring", { name }), () =>
    ringDevice(node).then(
      (via) => toast(via === "queued" ? t("control.ringQueued", { name }) : t("control.ringing", { name }), "ok"),
      fail,
    ),
  );
  add("clip", t("palette.sendClipboard", { name }), () =>
    sendClipboardTo(node).then(
      // "cancelled": it looked like a password and you said not to send it.
      (via) =>
        via !== "cancelled" &&
        toast(via === "queued" ? t("palette.clipQueued", { name }) : t("palette.clipSent", { name }), "ok"),
      fail,
    ),
  );
  // Asked of the device and answered at once: only over a live link.
  add(
    "getclip",
    t("palette.getClipboard", { name }),
    () =>
      pullClipboard(node).then(
        (text) => toast(text ? t("clipboard.copied") : t("clipboard.nothing", { name }), text ? "ok" : "info"),
        fail,
      ),
    live ? undefined : t("palette.offline", { name }),
  );
  // The copied link, downloaded by the device itself (only one that can).
  if (st?.remoteDownload) {
    add("download", t("palette.downloadOn", { name }), () =>
      copiedLink().then((url) =>
        url
          ? requestDownload(node, url).then(() => toast(t("download.asked", { device: name }), "ok"), fail)
          : openDownloadPicker(null),
      ),
    );
  }
  add("file", t("palette.sendFile", { name }), () =>
    pickAndSendFile(node).then((sent) => sent && toast(tn("files.started", 1, { name }), "ok"), fail),
  );
  add("folder", t("palette.sendFolder", { name }), () =>
    pickAndSendFolder(node).then((sent) => sent && toast(tn("files.started", sent, { name }), "ok"), fail),
  );
  page("link", t("palette.openLink"));

  if (!st) return out;

  // The presets schedules use, where the device lists them (Ring is above).
  const presets = offeredPresets(DEVICE_PRESETS, st.actions).filter((p) => p.action !== "ring");
  const preset = (p: Preset) => act(`preset.${p.id}`, t(p.label), p.action, p.args);
  for (const p of presets) if (p.id !== "torch_off" && p.id !== "media") preset(p);

  if (has("flashlight")) {
    if (st.torch) act("torch", t("schedule.preset.torchOff"), "flashlight", { on: false });
    else act("torch", t("palette.torchOn"), "flashlight", { on: true });
  }
  if (has("volume")) {
    act("louder", t("palette.louder"), "volume", { step: 1 });
    act("quieter", t("palette.quieter"), "volume", { step: -1 });
  }
  if (has("mute")) {
    if (st.muted) act("mute", t("palette.unmute"), "mute", { on: false });
    else act("mute", t("palette.mute"), "mute", { on: true });
  }
  if (has("media")) {
    act("media", t("schedule.preset.media"), "media", { key: "play_pause" });
    act("media.next", t("palette.next"), "media", { key: "next" });
    act("media.previous", t("palette.previous"), "media", { key: "previous" });
  }
  if (has("locate")) {
    const off = st.locationSharing ? undefined : t("locate.offOn", { name });
    add("locate", t("palette.locate"), () => runAction(node, "locate", {}).then(() => toast(t("locate.asking")), fail), off);
  }
  if (has("radio")) {
    for (const r of RADIOS.filter((r) => st.radios[r] !== undefined)) {
      const radio = t(`control.radio.${r}` as Key);
      const on = !st.radios[r];
      const direct = st.radioDirect.includes(r as Radio);
      add(`radio.${r}`, t(on ? "palette.radioOn" : "palette.radioOff", { radio }), () =>
        runAction(node, "radio", { what: r, on }).then(
          () => toast(t(direct ? "control.radioSwitching" : "control.radioAsked", { name, radio })),
          fail,
        ),
      );
    }
  }
  if (has("key")) {
    const off = st.secureMode
      ? t("control.secureMode", { name })
      : st.helper === false
        ? t("control.keysOff", { name })
        : undefined;
    const keys = [
      ["back", "control.key.back"],
      ["home", "control.key.home"],
      ["recents", "control.key.recents"],
      ["notifications", "control.key.notifications"],
      ["quick_settings", "control.key.quickSettings"],
      ["lock", "control.key.lock"],
    ] as const;
    for (const [key, label] of keys) {
      const what = t("palette.key", { key: t(label) });
      act(`key.${key}`, what, "key", { key }, off);
    }
  }
  if (has("run")) {
    for (const c of st.commands ?? []) {
      add(`run.${c.id}`, t("palette.run", { what: c.name }), () =>
        runAction(node, "run", { id: c.id }).then(
          (via) => toast(via === "queued" ? t("run.queued", { name }) : t("run.asked", { name, what: c.name })),
          fail,
        ),
      );
    }
  }
  // These take something from you: the device's page has the form.
  if (has("dial")) page("dial", t("palette.dial"));
  if (has("lost")) page("lost", t("palette.lost"));
  if (has("screen")) page("screen", t("palette.screen"));
  if (st?.cameraView && st.platform === "android") page("camera", t("palette.camera"));
  if (st?.insertCapture && st.platform === "android") {
    add("insert-photo", t("palette.insertPhoto", { name }), () => askInsert(node, "photo"));
    add("insert-scan", t("palette.insertScan", { name }), () => askInsert(node, "scan"));
  }
  // Media controls on what plays there (media_ctl).
  if (st?.mediaCtl) {
    add("media-play-pause", t("palette.mediaPlayPause", { name }), () => mediaCommand(node, "play_pause"));
    add("media-next", t("palette.mediaNext", { name }), () => mediaCommand(node, "next"));
    add("media-previous", t("palette.mediaPrevious", { name }), () => mediaCommand(node, "previous"));
  }
  if (has("screen_settings")) page("screen_settings", t("palette.screenSettings"));
  if (has("gallery")) page("gallery", t("palette.photos"));
  if (has("wifi")) page("wifi", t("palette.wifi"));
  if (has("launch")) page("launch", t("palette.apps"));
  return out;
}

let opener: (() => void) | null = null;
/** Open the palette (the top bar's search field; same as Cmd/Ctrl+K). */
export function openPalette() {
  opener?.();
}

export default function CommandPalette(props: {
  onDevice: (node: string) => void;
  onPlace: (place: Place, section?: string) => void;
  /** Open a search result where it lives. */
  onFound: (f: Found) => void;
  /** The Search screen, with this query. */
  onSearch: (query: string) => void;
  /** Open a note (`id` null: a new one). */
  onNote: (id: string | null) => void;
  /** The device whose page is open (its actions come first). */
  device?: () => string | null;
  /** Open a device's tab (and tile): a workspace feature's place. */
  onTab?: (node: string, tab: string, tile?: string) => void;
}) {
  const [open, setOpen] = createSignal(false);
  const [query, setQuery] = createSignal("");
  const [active, setActive] = createSignal(0);
  const [recent, setRecent] = createSignal<string[]>(loadRecent());
  const [local, setLocal] = createSignal<LocalActions>();
  const [found, setFound] = createSignal<FoundGroup[]>([]);
  /** A search is under way (or waiting out the typing pause). */
  const [searching, setSearching] = createSignal(false);
  let input: HTMLInputElement | undefined;
  let dialog: HTMLDivElement | undefined;
  let list: HTMLUListElement | undefined;
  let returnFocus: HTMLElement | null = null;

  const show = () => {
    returnFocus = document.activeElement as HTMLElement | null;
    setQuery("");
    setFound([]);
    setActive(0);
    setOpen(true);
    queueMicrotask(() => input?.focus());
    // This computer's actions change (a command switched on in Settings).
    unwrap(commands.localActions()).then(setLocal, () => {});
    // Fresh action lists from devices already linked (asking one that isn't
    // would wake it by push just for this).
    for (const p of state.peers) if (state.links[p.node_id]) requestStatus(p.node_id).catch(() => {});
  };
  opener = () => (open() ? close() : show());
  const close = () => {
    setOpen(false);
    returnFocus?.focus?.();
    returnFocus = null;
  };

  onMount(() => {
    const onKey = (e: KeyboardEvent) => {
      const mod = isMac() ? e.metaKey && !e.ctrlKey : e.ctrlKey && !e.metaKey;
      if (mod && !e.altKey && !e.shiftKey && e.key.toLowerCase() === "k") {
        e.preventDefault();
        if (open()) close();
        else show();
      } else if (e.key === "Escape" && open()) {
        // Focus somehow left the box: Esc still closes it.
        e.preventDefault();
        close();
      }
    };
    window.addEventListener("keydown", onKey);
    onCleanup(() => window.removeEventListener("keydown", onKey));
    // A keyboard shortcut (Settings) brings the window forward and opens it.
    const off = listen("open-palette", () => {
      if (!open()) show();
    });
    onCleanup(() => {
      off.then((f) => f(), () => {});
    });
  });

  const go = (place: Place, section?: string) => () => props.onPlace(place, section);
  const places = (): Cmd[] => {
    const group = t("palette.goTo");
    const section = (id: string, key: Key) => ({
      id: `place.settings.${id}`,
      label: t("palette.settingsSection", { section: t(key) }),
      group,
      run: go("settings", `settings-${id}`),
    });
    return [
      { id: "place.home", label: t("palette.devices"), group, run: go("home") },
      { id: "place.linksMap", label: t("palette.linksMap"), group, run: go("linksMap") },
      { id: "place.notes", label: t("palette.notes"), group, run: go("notes") },
      { id: "place.timers", label: t("palette.timers"), group, run: go("timers") },
      { id: "place.readLater", label: t("palette.readLater"), group, run: go("readLater") },
      { id: "place.activity", label: t("palette.activity"), group, run: go("activity") },
      { id: "place.transfers", label: t("palette.transfers"), group, run: go("transfers") },
      { id: "place.settings", label: t("palette.settings"), group, run: go("settings") },
      section("account", "settings.account"),
      section("device", "settings.thisDevice"),
      section("calls", "calls.title"),
      section("commands", "commands.title"),
      section("schedules", "schedule.local.title"),
      section("automations", "automation.title"),
      section("webhooks", "webhooks.title"),
      section("shortcuts", "shortcuts.title"),
      section("key", "settings.deviceKey"),
      section("appearance", "settings.appearance"),
      { id: "place.search", label: t("palette.search"), group, run: () => props.onSearch("") },
      { id: "place.help", label: t("palette.help"), group, run: go("help") },
      ...TOPICS.map((topic) => ({
        id: `place.help.${topic.id}`,
        label: t("palette.helpTopic", { topic: topic.title }),
        group,
        run: go("help", topic.id),
      })),
    ];
  };
  const localCommands = (): Cmd[] => {
    const me = local();
    if (!me) return [];
    const group = t("palette.here");
    return offeredPresets(LOCAL_PRESETS, me.actions).map((p) => {
      const what = t(p.label);
      return {
        id: `local.${p.id}`,
        label: what,
        group,
        run: () => runLocalAction(p.action, p.args).then(() => toast(t("palette.doneHere", { what }), "ok"), fail),
      };
    });
  };

  /** "New note", and each note by its title. */
  const noteCommands = (): Cmd[] => {
    const group = t("palette.notesGroup");
    return [
      { id: "note.new", label: t("palette.newNote"), group, run: () => props.onNote(null) },
      ...sortedNotes().map((n) => ({
        id: `note.${n.id}`,
        label: t("palette.note", { title: n.title || t("notes.untitled") }),
        group,
        run: () => props.onNote(n.id),
      })),
    ];
  };

  /** "Save copied link to Read later", and each unread link to open in
   *  the browser. */
  const readLaterCommands = (): Cmd[] => {
    const group = t("palette.readLaterGroup");
    return [
      {
        id: "readLater.saveCopied",
        label: t("palette.saveCopiedLink"),
        group,
        run: () => saveCopiedLink().then((i) => toast(t("readLater.saved", { title: i.title }), "ok"), fail),
      },
      // "Download on <device>": the copied link, on the device picked next.
      {
        id: "download.copied",
        label: t("palette.downloadCopiedLink"),
        group,
        run: () => copiedLink().then(openDownloadPicker),
      },
      ...sortedReadLater()
        .filter((i) => !i.read)
        .map((i) => ({
          id: `readLater.${i.id}`,
          label: t("palette.readLink", { title: i.title || i.host }),
          group,
          run: () => openLink(i.id).catch(fail),
        })),
    ];
  };

  const all = createMemo(() => {
    if (!open()) return [] as Cmd[];
    const devices = state.peers.flatMap((p) => {
      const name = peerName(p.node_id);
      const acts = actionsFor(p.node_id);
      const have = new Set(acts.map((a) => a.feature.id));
      const legacy = deviceCommands(p.node_id, name, props.onDevice).filter((c) => {
        const f = COVERED[c.id.split(":")[0]];
        return !(f && have.has(f));
      });
      return [...actionCommands(p.node_id, name, acts), ...legacy];
    });
    return [...devices, ...localCommands(), ...noteCommands(), ...readLaterCommands(), ...places()];
  });

  /** A device's registry actions as rows, with each one's state. */
  const actionCommands = (node: string, name: string, acts: ReturnType<typeof actionsFor>): Cmd[] =>
    acts.map((a) => {
      const k = a.state.kind;
      return {
        id: `feat.${a.feature.id}:${node}`,
        label: a.label,
        group: name,
        node,
        icon: a.feature.icon,
        keywords: a.haystack.slice(a.label.length),
        sub: a.state.reason ? `${a.group} · ${a.state.reason}` : a.group,
        // Offline stays disabled with its reason; the others run their fix.
        disabled: k === "offline" ? a.state.reason : undefined,
        state: k === "ok" ? undefined : { kind: k, label: t(STATE_LABEL[k] ?? "palette.state.disabled") },
        run: () => activate(a, (n, tab, tile) => (props.onTab ? props.onTab(n, tab, tile) : props.onDevice(n))),
      };
    });

  /** Matches, the recent ones first (newest first), then in list order. */
  const shown = createMemo(() => {
    const q = query();
    const ws = wordsOf(q);
    const peers = state.peers.map((p) => ({ node: p.node_id, name: peerName(p.node_id) }));
    // The device to act on: one the query names ("pixel screen"), else the
    // open device page's.
    const named = namedDevice(peers, ws);
    const scope = named?.node ?? props.device?.() ?? null;
    const scopeWords = named ? named.rest : ws;
    const rank = new Map(recent().map((id, i) => [id, i]));
    const byRecent = (a: Cmd, b: Cmd) => (rank.get(a.id) ?? 1e6) - (rank.get(b.id) ?? 1e6);
    const fit = (c: Cmd, words: string[], group: boolean) =>
      score(c.label, `${c.label} ${group ? c.group : ""} ${c.keywords ?? ""}`.toLowerCase(), words);

    let scoped: Cmd[] = [];
    if (scope) {
      const mine = all().filter((c) => c.node === scope && c.id.startsWith("feat."));
      scoped = scopeWords.length
        ? mine.filter((c) => fit(c, scopeWords, false) > 0).sort((a, b) => fit(b, scopeWords, false) - fit(a, scopeWords, false) || byRecent(a, b))
        : mine.sort(byRecent).slice(0, SCOPED_IDLE);
      const name = peerName(scope);
      scoped = scoped.map((c, i) => ({ ...c, scoped: true, heading: i === 0 ? t("palette.actionsOn", { name }) : undefined }));
    }
    const taken = new Set(scoped.map((c) => c.id));
    const hits = all().filter((c) => !taken.has(c.id) && matches(c, q));
    // Better fits first, then the recent ones, then list order (a stable sort).
    const rest = ws.length
      ? hits.map((c, i) => ({ c, i, s: fit(c, ws, true) })).sort((a, b) => b.s - a.s || byRecent(a.c, b.c) || a.i - b.i).map((x) => x.c)
      : [...hits.filter((c) => rank.has(c.id)).sort(byRecent), ...hits.filter((c) => !rank.has(c.id))];
    if (scoped.length && rest.length) rest[0] = { ...rest[0], heading: t("palette.commands") };
    return [...scoped, ...rest].slice(0, MAX_SHOWN);
  });
  const sectioned = () => shown().some((c) => c.heading);

  // Search what this computer keeps, once typing pauses.
  let asked = 0;
  let timer: number | undefined;
  createEffect(
    on(query, (q) => {
      const mine = ++asked;
      clearTimeout(timer);
      // Results of the old words go at once, so Enter can't open one of them.
      setFound([]);
      if (!queryWords(q).length) {
        setSearching(false);
        return;
      }
      setSearching(true);
      timer = window.setTimeout(() => {
        searchAll(q, { limit: FOUND_PER_GROUP + 2 }).then(
          (groups) => {
            if (mine !== asked) return;
            setSearching(false);
            if (open()) setFound(groups);
          },
          () => mine === asked && setSearching(false),
        );
      }, SEARCH_DELAY);
    }),
  );
  onCleanup(() => clearTimeout(timer));

  /** The search results not already in the actions, a few per group. */
  const groups = createMemo(() => {
    const ids = new Set(shown().map((c) => c.id));
    return found()
      .map((g) => ({ ...g, hits: g.hits.filter((h) => !ids.has(sameAs(h) ?? "")).slice(0, FOUND_PER_GROUP) }))
      .filter((g) => g.hits.length > 0);
  });
  const words = createMemo(() => queryWords(query()));

  /** Every row in order: actions, results by group, then "see all". */
  const entries = createMemo<Entry[]>(() => [
    ...shown().map((cmd): Entry => ({ type: "cmd", cmd })),
    ...groups().flatMap((g) => g.hits.map((hit): Entry => ({ type: "hit", hit }))),
    ...(words().length ? [{ type: "all" } as Entry] : []),
  ]);
  /** Where each group's rows start in `entries`. */
  const groupStart = (gi: number) => shown().length + groups().slice(0, gi).reduce((n, g) => n + g.hits.length, 0);
  const hitCount = () => groups().reduce((n, g) => n + g.hits.length, 0);
  const lastIndex = () => entries().length - 1;

  // A new search starts at the top.
  createEffect(on(query, () => setActive(0), { defer: true }));
  // Keep the highlighted one in view.
  createEffect(
    on(active, (i) => {
      if (!open()) return;
      list?.querySelector(`#palette-opt-${i}`)?.scrollIntoView({ block: "nearest" });
    }),
  );

  const optionId = (i: number) => `palette-opt-${i}`;
  const current = () => entries()[active()];

  const runCmd = (c: Cmd | undefined) => {
    if (!c) return;
    if (c.disabled) {
      toast(c.disabled);
      return;
    }
    const next = [c.id, ...recent().filter((x) => x !== c.id)].slice(0, MAX_RECENT);
    setRecent(next);
    saveRecent(next);
    close();
    try {
      const r = c.run();
      if (r instanceof Promise) r.catch(fail);
    } catch (e) {
      fail(e);
    }
  };

  const runEntry = (e: Entry | undefined) => {
    if (!e) return;
    if (e.type === "cmd") return runCmd(e.cmd);
    const q = query();
    close();
    if (e.type === "hit") props.onFound(e.hit);
    else props.onSearch(q);
  };

  const move = (by: number) => {
    const n = entries().length;
    if (!n) return;
    setActive((i) => (i + by + n) % n);
  };

  const onKeyDown = (e: KeyboardEvent) => {
    switch (e.key) {
      case "ArrowDown":
        e.preventDefault();
        move(1);
        break;
      case "ArrowUp":
        e.preventDefault();
        move(-1);
        break;
      case "Home":
        if (e.ctrlKey || e.metaKey) {
          e.preventDefault();
          setActive(0);
        }
        break;
      case "End":
        if (e.ctrlKey || e.metaKey) {
          e.preventDefault();
          setActive(Math.max(0, lastIndex()));
        }
        break;
      case "Enter":
        e.preventDefault();
        runEntry(current());
        break;
      case "Escape":
        e.preventDefault();
        e.stopPropagation();
        close();
        break;
      case "Tab": {
        // Keep focus inside the dialog.
        const focusable = Array.from(
          dialog?.querySelectorAll<HTMLElement>('input, button, [href], [tabindex]:not([tabindex="-1"])') ?? [],
        ).filter((el) => !el.hasAttribute("disabled"));
        if (!focusable.length) {
          e.preventDefault();
          return;
        }
        const i = focusable.indexOf(document.activeElement as HTMLElement);
        const next = e.shiftKey ? (i <= 0 ? focusable.length - 1 : i - 1) : i === focusable.length - 1 ? 0 : i + 1;
        e.preventDefault();
        focusable[next].focus();
        break;
      }
    }
  };

  return (
    <Show when={open()}>
      <div class="palette-backdrop" onMouseDown={(e) => e.target === e.currentTarget && close()}>
        <div
          class="palette"
          ref={dialog}
          role="dialog"
          aria-modal="true"
          aria-label={t("palette.label")}
          onKeyDown={onKeyDown}
        >
          <input
            ref={input}
            class="palette-input"
            type="text"
            role="combobox"
            aria-expanded="true"
            aria-controls="palette-list"
            aria-autocomplete="list"
            aria-activedescendant={current() ? optionId(active()) : undefined}
            aria-label={t("palette.inputLabel")}
            placeholder={t("palette.placeholder")}
            autocomplete="off"
            spellcheck={false}
            value={query()}
            onInput={(e) => setQuery(e.currentTarget.value)}
          />
          <ul class="palette-list" id="palette-list" role="listbox" aria-label={t("palette.results")} ref={list}>
            <Show when={!shown().length && !hitCount()}>
              <li class="palette-empty muted small" role="presentation">
                {searching() ? t("palette.searching") : t("palette.none", { query: query() })}
              </li>
            </Show>
            <Show when={shown().length > 0 && hitCount() > 0 && !sectioned()}>
              <li class="palette-heading small" role="presentation" aria-hidden="true">
                {t("palette.commands")}
              </li>
            </Show>
            <For each={shown()}>
              {(c, i) => (
                <>
                <Show when={c.heading}>
                  <li class="palette-heading small" role="presentation" aria-hidden="true">
                    {c.heading}
                  </li>
                </Show>
                <li
                  id={optionId(i())}
                  class="palette-option"
                  classList={{ "palette-active": i() === active(), "palette-disabled": !!c.disabled }}
                  role="option"
                  aria-selected={i() === active()}
                  aria-disabled={c.disabled ? "true" : undefined}
                  title={c.disabled}
                  onMouseMove={() => i() !== active() && setActive(i())}
                  onMouseDown={(e) => e.preventDefault()}
                  onClick={() => runCmd(c)}
                >
                  <Icon name={c.icon ?? cmdIcon(c.id)} size={16} class="palette-icon" />
                  <span class="palette-text">
                    <span class="palette-label">{c.label}</span>
                    <Show when={c.sub ?? c.disabled}>
                      <span class="palette-reason small">{c.sub ?? c.disabled}</span>
                    </Show>
                  </span>
                  <Show when={c.state}>
                    <span class={`palette-state palette-state-${c.state!.kind} small`}>{c.state!.label}</span>
                  </Show>
                  <Show when={recent().includes(c.id)}>
                    <span class="palette-tag small">{t("palette.recent")}</span>
                  </Show>
                  <Show when={!c.scoped}>
                    <span class="palette-group small">{c.group}</span>
                  </Show>
                </li>
                </>
              )}
            </For>
            <For each={groups()}>
              {(g, gi) => (
                <li role="group" class="palette-section" aria-labelledby={`palette-group-${g.kind}`}>
                  <div class="palette-heading small" id={`palette-group-${g.kind}`}>
                    {t(KIND_LABEL[g.kind])}
                  </div>
                  <ul class="palette-sublist" role="presentation">
                    <For each={g.hits}>
                      {(h, hi) => {
                        const i = () => groupStart(gi()) + hi();
                        return (
                          <li
                            id={optionId(i())}
                            class="palette-option palette-found"
                            classList={{ "palette-active": i() === active() }}
                            role="option"
                            aria-selected={i() === active()}
                            onMouseMove={() => i() !== active() && setActive(i())}
                            onMouseDown={(e) => e.preventDefault()}
                            onClick={() => runEntry({ type: "hit", hit: h })}
                          >
                            <Icon name={FOUND_ICON[h.kind] ?? "search"} size={16} class="palette-icon" />
                            <FoundText f={h} words={words()} class="palette-text" />
                          </li>
                        );
                      }}
                    </For>
                  </ul>
                </li>
              )}
            </For>
            <Show when={words().length > 0}>
              <li
                id={optionId(lastIndex())}
                class="palette-option palette-all"
                classList={{ "palette-active": lastIndex() === active() }}
                role="option"
                aria-selected={lastIndex() === active()}
                onMouseMove={() => active() !== lastIndex() && setActive(lastIndex())}
                onMouseDown={(e) => e.preventDefault()}
                onClick={() => runEntry({ type: "all" })}
              >
                <Icon name="search" size={16} class="palette-icon" />
                <span class="palette-text">
                  <span class="palette-label">
                    {!shown().length && !hitCount() && !searching()
                      ? t("palette.openSearch")
                      : t("palette.allResults", { query: query().trim() })}
                  </span>
                </span>
                <span class="palette-group small">{t("palette.searchScreen")}</span>
              </li>
            </Show>
          </ul>
          {/* How many match, said after typing (the list itself isn't live). */}
          <p class="sr-only" role="status">
            {hitCount()
              ? `${tn("a11y.paletteCount", shown().length)}, ${tn("a11y.foundCount", hitCount())}`
              : shown().length
                ? tn("a11y.paletteCount", shown().length)
                : searching()
                  ? t("palette.searching")
                  : t("palette.none", { query: query() })}
          </p>
          <p class="palette-hint muted small" aria-hidden="true">

            {t("palette.hint")}
          </p>
        </div>
      </div>
    </Show>
  );
}
