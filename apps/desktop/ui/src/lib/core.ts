// The app's view of the core: one reactive store, kept current by core
// events, plus thin wrappers over the generated commands (bindings.ts).
//
// Screens read `state` and call the functions here; they never talk to Tauri
// directly.

import { isPreview } from "./preview";
import { createSignal, onCleanup } from "solid-js";
import { createStore, produce, reconcile } from "solid-js/store";
import { listen } from "@tauri-apps/api/event";
import { commands, type ChatRecord_Serialize, type ClipPage_Serialize, type ComputerAudioStatus_Serialize, type DeviceKind_Serialize, type DeviceLabel_Serialize, type HistoryPage_Serialize, type Identity_Serialize, type NotifGroup_Serialize, type NotifPrefs, type Peer_Serialize, type Presence, type Quality, type SyncPairView_Serialize, type TransportKind } from "../bindings";
import { t, tn } from "../i18n";
import { startRing, stopRing } from "./ring";
import { onSpeedEvent, type SpeedRun } from "./diag";
import { friendlyError, niceName } from "./words";
import { applyNotesChanged, loadNotes, onReminder, type Note } from "./notes";
import { applyTimersChanged, loadTimers, onTimerRing, type Timer } from "./timers";
import { applyReadLaterChanged, applySaved as applyReadLaterSaved, loadReadLater, type ReadLaterItem } from "./readLater";
import { toast } from "../components/ui";

export type Peer = Peer_Serialize;
/** What you call a device here: nickname, icon, colour (shared with your
 *  other devices while the Settings switch is on). */
export type DeviceLabel = DeviceLabel_Serialize;
export type Identity = Identity_Serialize;
/** A synced folder (`features::folder_sync`). */
export type SyncPair = SyncPairView_Serialize;

export type ChatMessage = {
  id: number;
  node: string;
  dir: "in" | "out";
  text: string;
  ts: number;
  via?: string;
  /** Message id shared with the core; the delivery receipt carries it back. */
  mid?: string;
  /** Sent (or queued) but the device hasn't confirmed receipt yet. */
  pending?: boolean;
  /** Set when the receipt arrives. */
  delivered?: boolean;
  /** Sent from here, and the send failed. */
  failed?: boolean;
  /** The saved copy was cut short (very long text). */
  cut?: boolean;
  /** Kept in the message history (chat_history.rs) too, so search finds it
   *  there: false while "Keep message history" is off. */
  saved?: boolean;
};

export type ActivityItem = {
  id: number;
  ts: number;
  icon: string;
  text: string;
  node?: string;
  tone: "info" | "ok" | "warn" | "error";
};

export type AppEntry = { pkg: string; label: string };

/** A phone's notifications as shown here, by conversation (kept by the
 *  backend, phone_notifs.rs). */
export type NotifGroup = NotifGroup_Serialize;
export type PhoneNotification = NotifGroup["items"][number];
export type { NotifPrefs };

/** What a device reported about itself (answer to requestStatus). */
/** A clipboard value in the history; `from` is the device (none: this one). */
export type ClipEntry = { text: string; from?: string; ts: number };

export type DeviceStatus = {
  battery?: number;
  charging?: boolean;
  platform?: string;
  /** Actions it takes (flashlight, volume, mute, media, ringer) and their state. */
  actions: string[];
  torch?: boolean;
  volume?: number;
  muted?: boolean;
  ringer?: string;
  /** Radios it reported, on or off: wifi, bluetooth, airplane, data, hotspot. */
  radios: Partial<Record<Radio, boolean>>;
  /** Its paired Bluetooth devices (`bt_devices`): connect or disconnect
   *  them from here (`bt_connect` / `bt_disconnect {id}`). */
  btDevices: BtDevice[];
  /** Radios it switches with no tap on it (Accessibility or Shizuku). */
  radioDirect: Radio[];
  /** Its Wi-Fi network now, if connected. */
  wifiSsid?: string;
  /** Nearby Wi-Fi networks from its last scan (none until asked). */
  wifiNetworks?: WifiNetwork[];
  /** What stops it scanning: "permission" or "location". */
  wifiScanNeeds?: string;
  /** It lets your computers see where it is (its own switch). */
  locationSharing: boolean;
  /** Its Accessibility helper is on (phone keys, no-tap radios). */
  helper?: boolean;
  /** Its helper is off on purpose: Secure mode, so banking apps work
   *  (`secure_mode`). Turned off on the phone only. */
  secureMode?: boolean;
  /** A phone that can share its screen from the phone and take taps and
   *  swipes on it (`screen_send`). */
  screenSend?: boolean;
  /** Its owner allows control from the computers it shares its screen
   *  with now (`screen_control`, phones). */
  screenControl?: boolean;
  /** Why this computer can't be watched (`screen_needs`: screen_recording,
   *  imagemagick, gst_pipewire, portal, unsupported) or controlled
   *  (`input_needs`: accessibility, display, wayland_input). */
  screenNeeds?: string;
  inputNeeds?: string;
  /** A phone that reads its texts, calls and contacts for devices allowed "phone". */
  phoneData?: boolean;
  /** A phone locked behind a PIN, pattern or password (`locked`): Unlock
   *  is offered on its screen tile. */
  locked?: boolean;
  /** Android 17 drops this app's volume changes (CONTROL_AUDIO not allowed). */
  audioBlocked?: boolean;
  /** The phone ignores every app's volume change (vivo OriginOS 7): no
   *  volume buttons, a note instead. */
  volumeFixed?: boolean;
  /** A phone that can play its media audio on this computer
   *  (`audio_source`: Android 10 or later, an up-to-date app). */
  audioSource?: boolean;
  /** A phone that can play this computer's sound (`audio_sink`; the
   *  first phone apps with audio only sent theirs). */
  audioSink?: boolean;
  /** It knows the camera messages (`camera_view`): a phone that can show
   *  its camera here. */
  cameraView?: boolean;
  /** It knows insert from phone (`insert_capture`): a phone that can take
   *  a photo or scan documents for this computer. */
  insertCapture?: boolean;
  /** It downloads links for your other devices (`remote_download`). */
  remoteDownload?: boolean;
  /** It takes media commands (`media_ctl`): play, pause, skip, seek and
   *  volume from here. */
  mediaCtl?: boolean;
  /** Screen settings (ScreenSettings on Android): brightness 0-100, auto
   *  brightness, screen timeout in seconds, auto-rotate. */
  brightness?: number;
  autoBrightness?: boolean;
  screenTimeoutS?: number;
  autoRotate?: boolean;
  /** It may change those (Android's "Modify system settings"). */
  writeSettings?: boolean;
  /** Lost mode is on there (its message shows on its lock screen). */
  lost?: boolean;
  /** What it says on its lock screen while lost mode is on (`lost_message`). */
  lostMessage?: string;
  /** It is being kept awake until then (`awake_until`, unix seconds). */
  awakeUntil?: number;
  /** It's on Do Not Disturb (phones; absent: it didn't say). */
  dnd?: boolean;
  /** A phone saving battery: its folder sync and photo backup wait. */
  saving?: boolean;
  /** Where it last said it was (after a Locate). */
  location?: { lat: number; lon: number; acc: number; at: number };
  /** How many folders it lets you browse (absent: it can't be browsed). */
  sharedFolders?: number;
  /** It shares its whole storage ("All files access" on a phone); false:
   *  only some folders (absent: it didn't say). */
  storageFull?: boolean;
  /** Free and total bytes of its disk and memory. */
  storage?: Space;
  ram?: Space;
  /** Percent of its processor in use lately, 0-100 (computers only). */
  cpu?: number;
  /** Seconds since it started, when it answered (at `ts`). */
  uptimeS?: number;
  /** Commands its owner lets your devices run there (the `run` action). */
  commands?: { id: string; name: string }[];
  /** Its app can sync folders (`sync` in its status). */
  sync?: boolean;
  /** How the last command run there went. */
  lastRun?: LastRun;
  ts: number;
};

/** A command run on a computer: exit code (none if stopped), the end of its
 *  output, or why it was refused; `at` in unix seconds. */
export type LastRun = { id: string; name: string; code?: number; output: string; timedOut: boolean; error?: string; at: number };

function commandsOf(v: unknown): DeviceStatus["commands"] {
  if (!Array.isArray(v)) return undefined;
  return v
    .filter((c): c is { id: string; name: string } => !!c && typeof c.id === "string" && typeof c.name === "string")
    .map((c) => ({ id: c.id, name: c.name }));
}

function lastRunOf(v: unknown): LastRun | undefined {
  const r = v as Record<string, unknown> | undefined;
  if (!r || typeof r.id !== "string" || typeof r.at !== "number") return undefined;
  return {
    id: r.id,
    name: typeof r.name === "string" ? r.name : "",
    code: typeof r.code === "number" ? r.code : undefined,
    output: typeof r.output === "string" ? r.output : "",
    timedOut: r.timed_out === true,
    error: typeof r.error === "string" ? r.error : undefined,
    at: r.at,
  };
}

export type Space = { free: number; total: number };

function spaceOf(v: unknown): Space | undefined {
  const s = v as { free?: unknown; total?: unknown } | undefined;
  if (typeof s?.free !== "number" || typeof s?.total !== "number" || s.total <= 0) return undefined;
  return { free: Math.min(s.free, s.total), total: s.total };
}

export type WifiNetwork = { ssid: string; signal: number; secure: boolean; saved: boolean; current: boolean };

function wifiNetworksOf(v: unknown): WifiNetwork[] | undefined {
  if (!Array.isArray(v)) return undefined;
  return v
    .filter((n): n is Record<string, unknown> => !!n && typeof n === "object" && typeof n.ssid === "string")
    .map((n) => ({
      ssid: n.ssid as string,
      signal: typeof n.signal === "number" ? n.signal : 0,
      secure: n.secure === true,
      saved: n.saved === true,
      current: n.current === true,
    }));
}

function locationOf(v: unknown): DeviceStatus["location"] {
  const l = v as Record<string, unknown> | undefined;
  if (!l || typeof l.lat !== "number" || typeof l.lon !== "number") return undefined;
  return {
    lat: l.lat,
    lon: l.lon,
    acc: typeof l.acc === "number" ? l.acc : 0,
    at: typeof l.at === "number" ? l.at : 0,
  };
}

export const RADIOS = ["wifi", "bluetooth", "data", "hotspot", "location", "airplane"] as const;
export type Radio = (typeof RADIOS)[number];

/** A device paired with another of yours: `id` is its Bluetooth address;
 *  `kind`: audio, phone, computer, input, wearable or other. */
export type BtDevice = { id: string; name: string; kind: string; connected: boolean };

function btDevicesOf(v: unknown): BtDevice[] {
  if (!Array.isArray(v)) return [];
  return v.flatMap((d) => {
    const o = d as Record<string, unknown>;
    if (typeof o?.id !== "string" || !o.id) return [];
    return [{ id: o.id, name: typeof o.name === "string" && o.name ? o.name : o.id, kind: typeof o.kind === "string" ? o.kind : "other", connected: o.connected === true }];
  });
}

/** The radios in a device's status (Wi-Fi is an object, mobile data is
 *  `mobile_data`). */
function radiosOf(status: Record<string, unknown>): Partial<Record<Radio, boolean>> {
  const wifi = status?.wifi as { on?: unknown } | undefined;
  const raw: Record<Radio, unknown> = {
    wifi: wifi?.on,
    bluetooth: status?.bluetooth,
    data: status?.mobile_data,
    hotspot: status?.hotspot,
    location: status?.location_on,
    airplane: status?.airplane,
  };
  const out: Partial<Record<Radio, boolean>> = {};
  for (const r of RADIOS) if (typeof raw[r] === "boolean") out[r] = raw[r] as boolean;
  return out;
}

/** A file going to or coming from a device. `waiting`: offered, the device
 *  hasn't started taking it yet (or isn't reachable). */
export type TransferState = "waiting" | "sending" | "receiving" | "sent" | "saved" | "failed";
export type Transfer = {
  id: string;
  /** The other device. */
  node: string;
  name: string;
  done: number;
  total: number;
  incoming: boolean;
  state: TransferState;
  /** Why it failed (the core's words; see fileFailReason). */
  reason?: string;
  /** Where a received file was saved. */
  path?: string;
  ts: number;
  /** Measured speed in bytes a second (smoothed), while it moves. */
  rate?: number;
  /** When `done` last moved (ms), for `rate`. */
  movedAt?: number;
  /** It carried on from a partial file: the bytes it resumed at. */
  resumedFrom?: number;
  /** One file of a batch (a folder, or files sent together). */
  batch?: string;
  /** The user paused it (here or on the other device). */
  paused?: boolean;
};

/** A batch as the core's `transfer-batch` event carries it (mdcore
 *  `model::BatchItem`). */
export type BatchItem = {
  id: string;
  node_id: string;
  incoming: boolean;
  /** The folder's name, or the first file's. */
  name: string;
  /** "folder" or "files". */
  kind: string;
  count: number;
  files_done: number;
  files_failed: number;
  done: number;
  total: number;
  /** "active", "paused", "done", "failed" or "cancelled". */
  state: string;
  error?: string;
  /** A received folder: where it is. */
  path?: string;
  started_at: number;
};

/** Several files sent together, as the core reports them
 *  (`transfer-batch`), with the speed measured here. */
export type Batch = BatchItem & { rate?: number; movedAt?: number };

/** Raw event log for the Developer screen. */
export type DevEvent = { ts: number; name: string; payload: unknown };

type State = {
  me: Identity | null;
  account: { username: string; server: string };
  peers: Peer[];
  /** node_id -> live link transport */
  links: Record<string, TransportKind>;
  /** node_id -> latest connect-ladder stage */
  progress: Record<string, string>;
  /** node_id -> measured link quality (live links only) */
  quality: Record<string, Quality>;
  /** node_id -> measured round trip in ms (live links only) */
  rtt: Record<string, number>;
  messages: ChatMessage[];
  activity: ActivityItem[];
  apps: Record<string, { apps: AppEntry[]; subscribed: string[] }>;
  clipSync: boolean;
  /** Recent clipboard values from all your devices, newest first. */
  clipHistory: ClipEntry[];
  /** node_id -> latest reported battery/charging */
  status: Record<string, DeviceStatus>;
  /** Set while another device is ringing this one (find my device). */
  ringing: { from: string } | null;
  /** Your phones on Do Not Disturb that keep this computer's pop-ups held
   *  ("Stay quiet while my phone is on Do Not Disturb"); empty: none. */
  quietPhones: string[];
  /** transfer id -> file transfer (both ways) */
  transfers: Record<string, Transfer>;
  batches: Record<string, Batch>;
  /** node_id -> how transfers with it go now ("wifi_direct", "hotspot");
   *  absent or "": over the link. */
  wifiDirect: Record<string, string>;
  /** node_id -> the nickname, icon and colour you gave it here. */
  labels: Record<string, DeviceLabel>;
  /** What kind each device is (its automatic icon), by node id. */
  kinds: Record<string, DeviceKind_Serialize>;
  /** Each device at a glance, from the core: state, route, last seen and
   *  icon (the same on every app). */
  presence: Record<string, Presence>;
  /** This computer's own icon. */
  ownIcon: string;
  /** node_id -> when a phone offered to share its screen with this
   *  computer (`screen-offer`); its screen tile starts watching and clears it. */
  screenOffers: Record<string, number>;
  /** When a device last said it stopped sharing its screen (its screen went
   *  off, or the share was stopped there). */
  screenEnds: Record<string, number>;
  /** node_id -> when this computer asked that phone's camera for a photo;
   *  the photo that arrives then gets a toast with "Show in folder". */
  cameraPhotos: Record<string, number>;
  /** node_id -> the photo or scan this computer asked that phone for
   *  (insert from phone), and how far it got. */
  inserts: Record<string, InsertAsk>;
  /** node_id -> what plays there (`now-playing`, also in its status); absent:
   *  nothing, or not heard. */
  playing: Record<string, Playing>;
  /** This computer's sound on your phones (`computer-audio`): where it
   *  plays and who was asked; null until known. */
  computerAudio: ComputerAudioStatus_Serialize | null;
  /** Synced folders on this computer, invitations included. */
  syncPairs: SyncPair[];
};

export const [state, setState] = createStore<State>({
  me: null,
  account: { username: "", server: "" },
  peers: [],
  links: {},
  progress: {},
  quality: {},
  rtt: {},
  messages: [],
  activity: [],
  apps: {},
  clipSync: false,
  clipHistory: [],
  status: {},
  ringing: null,
  quietPhones: [],
  transfers: {},
  batches: {},
  wifiDirect: {},
  labels: {},
  kinds: {},
  presence: {},
  ownIcon: "unknown",
  screenOffers: {},
  screenEnds: {},
  cameraPhotos: {},
  inserts: {},
  playing: {},
  computerAudio: null,
  syncPairs: [],
});

let seq = 0;
const now = () => Date.now();

/** Typed command results -> value, or a thrown Error with the core's message. */
export async function unwrap<T>(
  r: Promise<{ status: "ok"; data: T } | { status: "error"; error: string }>,
): Promise<T> {
  const x = await r;
  if (x.status === "error") throw new Error(x.error);
  return x.data;
}

/** The name to show for a device: the nickname you gave it here, else its
 *  own name tidied (niceName). Every screen names devices through this. */
export function peerName(node: string | undefined): string {
  if (!node) return t("activity.someDevice");
  const nick = state.labels[node]?.nickname;
  if (nick) return nick;
  const own = state.peers.find((p) => p.node_id === node)?.name;
  return own ? niceName(own) : t("activity.someDevice");
}

/** The icon drawn for a device on its own: what it said it is (a Mac
 *  laptop, an Android phone...; `features::device_kind`), else "unknown". */
export function autoIcon(node: string): string {
  const core = state.presence[node]?.icon;
  if (core && core !== "unknown") return core;
  if (core === "unknown" && !state.labels[node]?.nickname) return core;
  const said = state.kinds[node]?.icon;
  if (said && said !== "unknown") return said;
  const name = state.labels[node]?.nickname || state.peers.find((p) => p.node_id === node)?.name || "";
  return iconFromName(name);
}

/** A device that never said what it is (offline, or an older version):
 *  guess from its name, e.g. "pankaj aspirea32542" is a laptop. */
export function iconFromName(name: string): string {
  const n = name.toLowerCase();
  if (/ipad|tablet|\btab\b|galaxy tab|surface go/.test(n)) return "tablet";
  if (/macbook/.test(n)) return "mac_laptop";
  if (/imac/.test(n)) return "imac";
  if (/mac ?mini|mac ?studio|mac ?pro\b/.test(n)) return "mac_desktop";
  if (/iphone/.test(n)) return "phone";
  if (/pixel|galaxy|oneplus|redmi|xiaomi|poco|oppo|vivo|realme|moto|nokia|nothing|android|phone|\bsm-/.test(n))
    return "android_phone";
  if (/aspire|thinkpad|ideapad|latitude|inspiron|xps|zenbook|vivobook|pavilion|envy|spectre|elitebook|probook|swift|nitro|predator|legion|yoga|surface|chromebook|laptop|notebook/.test(n))
    return "laptop";
  if (/desktop|tower|\bpc\b|workstation|optiplex|nuc/.test(n)) return "desktop";
  return "unknown";
}

/** The icon drawn for a device: the one you chose, else `autoIcon`. */
export function peerIcon(node: string): string {
  return state.labels[node]?.icon || autoIcon(node);
}

/** What a device is, for a line under its name: "Apple MacBook Pro",
 *  "Pixel 8"; "" when it never said. */
export function peerModel(node: string): string {
  const k = state.kinds[node];
  if (!k) return "";
  const model = k.model.trim();
  const maker = k.maker.trim();
  if (!model) return maker;
  if (!maker || model.toLowerCase().startsWith(maker.toLowerCase())) return model;
  return `${maker} ${model}`;
}

/** Keep what kind each device is (from the core). */
async function loadKinds() {
  const kinds = await commands.deviceKinds();
  setState("kinds", reconcile(kinds as Record<string, DeviceKind_Serialize>));
  const own = await commands.ownDeviceKind();
  if (own?.icon) setState("ownIcon", own.icon);
  loadPresence().catch(() => {});
}

/** Every device at a glance, read once; "presence" events keep it. */
async function loadPresence() {
  const all = (await commands.presences()) as Record<string, Presence>;
  setState("presence", reconcile(all));
  for (const [node, p] of Object.entries(all)) noteSeen(node, p.last_seen_ago_s);
}

// When each device was last seen, as a time (ms). The core says "N s ago"
// when it sends a presence; kept as N it would never age ("just now" for
// hours), and a later, older guess must not replace a newer one.
const [seenAt, setSeenAt] = createSignal<Record<string, number>>({});
const [seenTick, setSeenTick] = createSignal(0);
setInterval(() => setSeenTick((x) => x + 1), 30_000);
function noteSeen(node: string, agoS: number | null | undefined, at = Date.now()) {
  if (agoS == null) return;
  const when = at - agoS * 1000;
  if ((seenAt()[node] ?? 0) < when) setSeenAt({ ...seenAt(), [node]: when });
}
/** Seconds since `node` was last seen (null: never, as far as we know). */
export function lastSeenAgoS(node: string): number | null {
  seenTick();
  const at = seenAt()[node];
  return at == null ? null : Math.max(0, Math.round((Date.now() - at) / 1000));
}

/** The icon and colour you gave a device here, if any. */
export function peerLabel(node: string): DeviceLabel | undefined {
  return state.labels[node];
}

/** Give a device a nickname, an icon and a colour (blank: none). */
export async function setDeviceLabel(node: string, nickname: string, icon: string | null, color: string | null) {
  const labels = await unwrap(commands.setDeviceLabel(node, nickname.trim() || null, icon, color));
  setState("labels", reconcile(labels));
}

export function addActivity(item: Omit<ActivityItem, "id" | "ts">) {
  setState(
    "activity",
    produce((list) => {
      list.unshift({ ...item, id: ++seq, ts: now() });
      if (list.length > 300) list.length = 300;
    }),
  );
}

// Developer-screen event log: a plain ring buffer (newest first, 500), not
// part of the reactive store, so the hot event path does no reactive work.
// A version signal is bumped only while the Developer screen is watching.
const devRing: DevEvent[] = [];
const [devVersion, setDevVersion] = createSignal(0);
let devWatchers = 0;

export function logDev(name: string, payload: unknown) {
  // A sign-in code stays out of the log.
  if (name === "verification-code") payload = { ...(payload as object), code: "•••" };
  devRing.unshift({ ts: now(), name, payload });
  if (devRing.length > 500) devRing.length = 500;
  if (devWatchers > 0) setDevVersion((v) => v + 1);
}

/** The logged events, newest first; reactive. Call inside the Developer
 *  screen's component body: it counts as watching until the owner is disposed. */
export function useDevLog(): () => DevEvent[] {
  devWatchers++;
  onCleanup(() => devWatchers--);
  return () => (devVersion(), devRing.slice());
}

// --- events ---------------------------------------------------------------

type IncomingMessage = { from: string; node_id?: string; ip: string; protocol: string; text: string; ts: number; ok: boolean; id?: string | null };

let listening = false;
let qualityTimer: ReturnType<typeof setInterval> | undefined;
/** Set in the quick panel's window: the main window already rings, shows
 *  the toasts and measures the links, so the panel only keeps the store. */
let secondary = false;

/** Re-read every live link's quality (RTT + loss, rated by the core). */
async function pollQuality() {
  if (document.hidden) return; // nobody is looking; the visibility handler below catches up
  const stats = await commands.linkStats().catch(() => []);
  setState("quality", reconcile(Object.fromEntries(stats.map((s) => [s.node_id, s.quality]))));
  setState("rtt", reconcile(Object.fromEntries(stats.filter((s) => s.rtt_ms != null).map((s) => [s.node_id, s.rtt_ms as number]))));
}

/** Subscribe to the core's events once; the store updates itself after.
 *  `panel`: the quick panel's window (no ring sound, toasts or link
 *  measuring of its own). */
export async function startEvents(opts: { panel?: boolean } = {}) {
  if (listening) return;
  listening = true;
  secondary = !!opts.panel;
  if (!secondary) {
    pollQuality();
    qualityTimer ??= setInterval(pollQuality, 5000);
    document.addEventListener("visibilitychange", () => {
      if (!document.hidden) pollQuality();
    });
  }

  const on = <T>(name: string, f: (p: T) => void) =>
    listen<T>(name, (e) => {
      logDev(name, e.payload);
      f(e.payload);
    });

  loadChatKeep().catch(() => {});
  await Promise.all([
    on<Peer[]>("peers-updated", (peers) => setState("peers", reconcile(peers, { key: "node_id" }))),
    on<{ node_id: string; transport: TransportKind }>("peer-connected", ({ node_id, transport }) => {
      const was = state.links[node_id];
      setState("links", node_id, transport);
      setState("progress", node_id, "connected");
      if (!was) addActivity({ icon: "🔗", tone: "ok", node: node_id, text: t("activity.connected", { name: peerName(node_id) }) });
    }),
    // Matched on the id alone: a hand-entered device acks under its real id.
    on<{ node_id: string; id: string }>("message-delivered", ({ id }) =>
      setState("messages", (m) => m.mid === id, { pending: false, delivered: true }),
    ),
    // Waited too long or too large: it will never go.
    on<{ node_id: string; id: string }>("message-expired", ({ id }) =>
      setState("messages", (m) => m.mid === id && !m.delivered, { pending: false, failed: true }),
    ),
    on<string>("peer-disconnected", (node_id) => {
      setState("links", produce((m) => delete m[node_id]));
      noteSeen(node_id, 0);
      addActivity({ icon: "⛓️‍💥", tone: "info", node: node_id, text: t("activity.disconnected", { name: peerName(node_id) }) });
    }),
    on<{ node_id: string; stage: string; detail?: string | null }>("connect-progress", ({ node_id, stage }) =>
      setState("progress", node_id, stage),
    ),
    // A speed test from a device's Connection tile.
    on<SpeedRun & { node_id: string }>("speed-test", onSpeedEvent),
    on<IncomingMessage>("message-received", (m) => {
      if (!m.ok) {
        addActivity({
          icon: "🔒",
          tone: "error",
          node: m.node_id,
          text: t("activity.unreadable"),
        });
        return;
      }
      const node = m.node_id ?? state.peers.find((p) => p.ip === m.ip)?.node_id ?? "";
      // The backend kept it (when it knows the device and the history is on).
      const saved = chatKeep() && !!m.node_id;
      setState(
        "messages",
        produce((list) =>
          list.push({ id: ++seq, node, dir: "in", text: m.text, ts: now(), via: m.protocol, mid: m.id ?? undefined, saved }),
        ),
      );
      addActivity({ icon: "💬", tone: "info", node, text: t("activity.message", { name: peerName(node), text: m.text }) });
    }),
    // What's shown here (private mode applied by the backend); the list
    // itself follows `phone-notifs-changed`.
    on<{ from: string; title: string; body: string; app?: string | null; private?: boolean }>("notification-event", (n) => {
      const title = n.private ? t("notifications.private", { app: n.app || peerName(n.from) }) : n.title || n.app || "";
      const body = n.private ? "" : n.body;
      addActivity({ icon: "🔔", tone: "info", text: body ? t("activity.notificationWithBody", { title, body }) : t("activity.notification", { title }) });
      setHistoryTick((x) => x + 1);
    }),
    // Gone on the phone (the backend already marked it in the history).
    on<{ from: string; key: string }>("notification-removed-event", () => setHistoryTick((x) => x + 1)),
    on<{ node_id: string }>("phone-notifs-changed", ({ node_id }) => bumpNotifs(node_id)),
    on<{ from: string; caller: string; state: string }>("call-notification-event", (c) =>
      addActivity({ icon: "📞", tone: "info", text: t("activity.call", { caller: c.caller, state: c.state }) }),
    ),
    on<{ from: string; code: string; app?: string | null }>("code-copied", ({ from, app }) => {
      const device = peerName(from);
      addActivity({ icon: "", tone: "ok", node: from, text: t("activity.codeCopied", { device }) });
      if (!secondary) toast(app ? t("code.copiedFrom", { app, device }) : t("code.copied", { device }), "ok");
    }),
    // A verification code from your phone (otp_codes.rs posts the OS
    // notification and copies it if that's on): a toast with Copy. Never
    // in Activity or any history.
    on<{ id: string; from: string; code: string; app: string; issuer: string }>("verification-code", (c) => {
      if (secondary) return;
      const from = c.issuer || c.app || peerName(c.from);
      void commands.otpAutoCopy().then((auto) =>
        auto
          ? toast(t("otp.toastCopied", { code: c.code, from }), "ok")
          : toast(t("otp.toast", { code: c.code, from }), "ok", {
              label: t("otp.copy"),
              run: () => void copyVerificationCode(c.id),
            }),
      );
    }),
    on<null>("clip-history-changed", () => setClipTick((x) => x + 1)),
    // A phone shares its screen with this computer (the backend brings
    // its page up); its screen tile watches. A stop is the tile's to show.
    on<{ from: string; on: boolean }>("screen-offer", ({ from, on: sharing }) => {
      if (sharing) {
        setState("screenOffers", from, now());
        addActivity({ icon: "", tone: "info", node: from, text: t("phoneScreen.offered", { name: peerName(from) }) });
      } else {
        setState("screenOffers", from, undefined!);
        setState("screenEnds", from, now());
      }
    }),
    // A phone plays its audio here (the backend plays it and posts a
    // notice); its tile shows it.
    on<{ from: string; on: boolean }>("audio-offer", ({ from, on: playing }) => {
      if (playing) addActivity({ icon: "", tone: "info", node: from, text: t("phoneAudio.offered", { name: peerName(from) }) });
    }),
    // This computer's sound on a phone: started, asked, stopped. The
    // sidebar's Stop and the phone's tile follow it.
    on<ComputerAudioStatus_Serialize>("computer-audio", (s) => setState("computerAudio", reconcile(s))),
    // Device labels set on your other devices (shared): every label here.
    on<Record<string, DeviceLabel>>("device-labels", (labels) => setState("labels", reconcile(labels ?? {}))),
    // A device said what kind it is (its automatic icon).
    on<{ node: string; device: DeviceKind_Serialize }>("device-kind", ({ node, device }) =>
      setState("kinds", node, reconcile(device)),
    ),
    // A device's state, route or icon changed (the core says it).
    on<{ node: string; presence: Presence }>("presence", ({ node, presence }) => {
      setState("presence", node, reconcile(presence));
      noteSeen(node, presence.last_seen_ago_s);
      // A device that went away isn't playing anything we can see or control.
      if (presence.state === "offline" && state.playing[node]) setState("playing", node, undefined!);
    }),
    // Notes changed on your other devices (and ones deleted there).
    on<{ notes: Note[]; removed: string[] }>("notes-changed", applyNotesChanged),
    // Links saved to read later changed on your other devices (and ones
    // deleted there); one saved here from the tray.
    on<{ items: ReadLaterItem[]; removed: string[] }>("read-later-changed", applyReadLaterChanged),
    on<ReadLaterItem>("read-later-saved", applyReadLaterSaved),
    // A note's reminder came due here (the backend showed it too).
    on<Note>("note-reminder", onReminder),
    // Timers started or changed on your other devices (every timer shown).
    on<{ timers: Timer[] }>("timers-changed", applyTimersChanged),
    // A timer ended and rings here (the backend brought the window up).
    on<Timer>("timer-ring", onTimerRing),
    // Synced folders: the whole list, whenever any of them changes.
    on<{ pairs: SyncPair[] }>("sync-pairs", ({ pairs }) => setState("syncPairs", reconcile(pairs ?? []))),
    on<{ entries: ClipEntry[] }>("clipboard-history", ({ entries }) => setState("clipHistory", entries ?? [])),
    on<{ from: string; action: string }>("clipboard-event", (c) =>
      addActivity({ icon: "📋", tone: "info", text: c.action === "pushed" ? t("activity.clipboardReceived") : t("activity.clipboardSynced") }),
    ),
    on<{ from: string; apps: AppEntry[]; subscribed: string[] }>("apps-list-event", (a) => {
      const node = state.peers.find((p) => p.name === a.from || p.node_id === a.from)?.node_id ?? a.from;
      setState("apps", node, { apps: a.apps ?? [], subscribed: a.subscribed ?? [] });
    }),
    // What plays on a device that this computer looks at (pushed while
    // watching; the status reply carries it too).
    on<{ from: string; media: unknown }>("now-playing", ({ from, media }) => setPlaying(from, media)),
    on<{ from: string; status: Record<string, unknown> }>("device-status-event", ({ from, status }) => {
      setPlaying(from, status?.now_playing);
      setState("status", from, {
        battery: typeof status?.battery === "number" ? Math.round(status.battery) : undefined,
        charging: typeof status?.charging === "boolean" ? status.charging : undefined,
        platform: typeof status?.platform === "string" ? status.platform : undefined,
        actions: Array.isArray(status?.actions) ? status.actions.filter((a): a is string => typeof a === "string") : [],
        torch: typeof status?.torch === "boolean" ? status.torch : undefined,
        volume: typeof status?.volume === "number" ? Math.round(status.volume) : undefined,
        muted: typeof status?.muted === "boolean" ? status.muted : undefined,
        ringer: typeof status?.ringer === "string" ? status.ringer : undefined,
        radios: radiosOf(status),
        btDevices: btDevicesOf(status?.bt_devices),
        wifiSsid: typeof (status?.wifi as { ssid?: unknown })?.ssid === "string" ? (status.wifi as { ssid: string }).ssid : undefined,
        wifiNetworks: wifiNetworksOf(status?.wifi_networks),
        wifiScanNeeds: typeof status?.wifi_scan_needs === "string" ? status.wifi_scan_needs : undefined,
        locationSharing: status?.location_sharing === true,
        helper: typeof status?.helper === "boolean" ? status.helper : undefined,
        secureMode: status?.secure_mode === true,
        screenSend: status?.screen_send === true,
        screenControl: status?.screen_control === true,
        screenNeeds: typeof status?.screen_needs === "string" ? status.screen_needs : undefined,
        inputNeeds: typeof status?.input_needs === "string" ? status.input_needs : undefined,
        phoneData: status?.phone_data === true,
        locked: status?.locked === true,
        audioBlocked: status?.audio_blocked === true,
        volumeFixed: status?.volume_fixed === true,
        audioSource: status?.audio_source === true,
        audioSink: status?.audio_sink === true,
        cameraView: typeof status?.camera_view === "number" && status.camera_view >= 1,
        insertCapture: typeof status?.insert_capture === "number" && status.insert_capture >= 1,
        remoteDownload: typeof status?.remote_download === "number" && status.remote_download >= 1,
        mediaCtl: typeof status?.media_ctl === "number" && status.media_ctl >= 1,
        location: locationOf(status?.location),
        lost: status?.lost === true,
        lostMessage: typeof status?.lost_message === "string" && status.lost_message ? status.lost_message : undefined,
        awakeUntil: typeof status?.awake_until === "number" ? status.awake_until : undefined,
        dnd: typeof status?.dnd === "boolean" ? status.dnd : undefined,
        saving: status?.saving === true,
        brightness: typeof status?.brightness === "number" ? Math.round(status.brightness) : undefined,
        autoBrightness: typeof status?.auto_brightness === "boolean" ? status.auto_brightness : undefined,
        screenTimeoutS: typeof status?.screen_timeout_s === "number" ? Math.round(status.screen_timeout_s) : undefined,
        autoRotate: typeof status?.auto_rotate === "boolean" ? status.auto_rotate : undefined,
        writeSettings: typeof status?.write_settings === "boolean" ? status.write_settings : undefined,
        sharedFolders: typeof status?.shared_folders === "number" ? status.shared_folders : undefined,
        storageFull: typeof status?.storage_full === "boolean" ? status.storage_full : undefined,
        storage: spaceOf(status?.storage),
        ram: spaceOf(status?.ram),
        cpu: typeof status?.cpu === "number" ? Math.min(100, Math.max(0, Math.round(status.cpu))) : undefined,
        uptimeS: typeof status?.uptime_s === "number" ? Math.round(status.uptime_s) : undefined,
        sync: typeof status?.sync === "number" && status.sync >= 1,
        commands: commandsOf(status?.commands),
        lastRun: lastRunOf(status?.last_run),
        radioDirect: Array.isArray(status?.radio_direct)
          ? RADIOS.filter((r) => (status.radio_direct as unknown[]).includes(r))
          : [],
        ts: now(),
      });
    }),
    // Pop-ups held while a phone is on Do Not Disturb (the sidebar says so).
    on<string[]>("phone-quiet", (phones) => setState("quietPhones", Array.isArray(phones) ? phones : [])),
    // The backend brings the window forward and shows the OS notification;
    // the sound and the banner are here.
    on<{ from: string }>("ring-event", ({ from }) => {
      if (secondary) return;
      setState("ringing", { from });
      startRing(() => setState("ringing", null));
      addActivity({ icon: "", tone: "warn", node: from, text: t("activity.ringing", { name: peerName(from) }) });
    }),
    // The backend opens it in the browser.
    on<{ from: string; url: string }>("open-url-event", ({ from, url }) =>
      addActivity({ icon: "", tone: "info", node: from, text: t("activity.openedLink", { name: peerName(from), url }) }),
    ),
    // Files. A transfer may be first seen by any of these (a fast progress
    // event can beat sendFile's reply), so each one creates it if missing.
    on<{ id: string; node_id: string; name: string; done: number; total: number; incoming: boolean; resumed?: boolean; batch?: string }>(
      "file-progress",
      ({ id, node_id, name, done, total, incoming, resumed, batch }) => {
        if (isPreview(id)) return;
        const cur = state.transfers[id];
        if (cur && (cur.state === "sent" || cur.state === "saved" || cur.state === "failed")) return;
        // Speed: smoothed over the moves seen (not counting a resumed start).
        const { rate, movedAt } = smooth(cur, done);
        const resumedFrom = cur?.resumedFrom ?? (resumed ? done : undefined);
        setState("transfers", id, {
          rate,
          movedAt,
          resumedFrom,
          batch: batch ?? cur?.batch,
          id,
          node: node_id,
          name,
          done,
          total,
          incoming,
          state: incoming ? "receiving" : "sending",
          ts: cur?.ts ?? now(),
        });
      },
    ),
    // Paused or resumed, here or on the other device.
    on<{ id: string; paused: boolean }>("file-paused", ({ id, paused }) => {
      if (state.transfers[id]) setState("transfers", id, "paused", paused);
    }),
    // A folder or several files moved on: one row, one notice at the end.
    on<{ item: BatchItem }>("transfer-batch", ({ item }) => {
      const cur = state.batches[item.id];
      const { rate, movedAt } = smooth(cur, item.done);
      setState("batches", item.id, { ...item, rate, movedAt });
      const ended = item.state === "done" && cur?.state !== "done";
      if (ended && item.incoming && !secondary) {
        const device = peerName(item.node_id);
        const text =
          item.kind === "folder"
            ? t("batch.savedFolder", { name: item.name, device })
            : tn("batch.savedFiles", item.count, { device });
        addActivity({ icon: "", tone: "ok", node: item.node_id, text });
        toast(text, "ok", item.path ? { label: t("files.show"), run: () => void revealFile(item.path!).catch(() => {}) } : undefined);
      }
    }),
    // Transfers with a device moved to Wi-Fi Direct (or back).
    on<{ node_id: string; active: boolean; via: string }>("wifi-direct-changed", ({ node_id, active, via }) =>
      setState("wifiDirect", node_id, active ? via : ""),
    ),
    on<{ id: string; from: string; name: string; path: string; size: number }>("file-received", ({ id, from, name, path, size }) => {
      // A batch's file: its batch says so once, when they're all in.
      const batch = state.transfers[id]?.batch;
      if (batch) {
        setState("transfers", id, { done: size, total: size, state: "saved", path });
        return;
      }
      setState("transfers", id, {
        id,
        node: from,
        name,
        done: size,
        total: size,
        incoming: true,
        state: "saved",
        path,
        ts: state.transfers[id]?.ts ?? now(),
      });
      const device = peerName(from);
      addActivity({ icon: "", tone: "ok", node: from, text: t("activity.fileSaved", { name, device }) });
      // The photo this computer asked the phone's camera for.
      const asked = state.cameraPhotos[from];
      if (asked && now() - asked < 120_000 && name.startsWith("camera-")) {
        setState("cameraPhotos", from, undefined!);
        if (!secondary) {
          toast(t("camera.photoSaved", { device }), "ok", {
            label: t("files.show"),
            run: () => void revealFile(path).catch(() => {}),
          });
        }
      } else if (!secondary) toast(t("files.savedToast", { name, device }), "ok");
    }),
    // Insert from phone: the phone opened its camera, or is sending.
    on<{ from: string; id: string; state: string }>("insert-state", ({ from, id, state: phase }) => {
      const cur = state.inserts[from];
      if (cur?.id === id && (phase === "open" || phase === "sending")) setState("inserts", from, "phase", phase);
    }),
    // The photo or scan arrived: in Downloads and on the clipboard (the
    // backend did both); a transfer row like any received file.
    on<{ from: string; id: string; mode: string; name: string; path: string; size: number }>(
      "insert-received",
      ({ from, id, mode, name, path, size }) => {
        if (state.inserts[from]?.id === id) setState("inserts", from, undefined!);
        setState("transfers", id, {
          id,
          node: from,
          name,
          done: size,
          total: size,
          incoming: true,
          state: "saved",
          path,
          ts: state.transfers[id]?.ts ?? now(),
        });
        const device = peerName(from);
        addActivity({ icon: "", tone: "ok", node: from, text: t("activity.fileSaved", { name, device }) });
        if (!secondary) {
          toast(t(mode === "scan" ? "insert.scanSaved" : "insert.photoSaved", { device }), "ok", {
            label: t("files.show"),
            run: () => void revealFile(path).catch(() => {}),
          });
        }
      },
    ),
    on<{ node_id: string; id: string; reason: string }>("insert-ended", ({ node_id, id, reason }) => {
      if (state.inserts[node_id]?.id !== id) return;
      setState("inserts", node_id, undefined!);
      if (!secondary) toast(insertEndedText(reason, peerName(node_id)), reason === "cancelled" ? "info" : "error");
    }),
    on<{ id: string; node_id: string; name: string }>("file-sent", ({ id, node_id, name }) => {
      const cur = state.transfers[id];
      setState("transfers", id, {
        id,
        node: node_id,
        name,
        done: cur?.total ?? 0,
        total: cur?.total ?? 0,
        incoming: false,
        state: "sent",
        ts: cur?.ts ?? now(),
      });
    }),
    on<{ id: string; node_id: string; name: string; incoming: boolean; reason: string }>(
      "file-failed",
      ({ id, node_id, name, incoming, reason }) => {
        if (isPreview(id)) return;
        const cur = state.transfers[id];
        setState("transfers", id, {
          id,
          node: node_id,
          name,
          done: cur?.done ?? 0,
          total: cur?.total ?? 0,
          incoming,
          state: "failed",
          reason,
          ts: cur?.ts ?? now(),
        });
      },
    ),
    on<unknown>("fcm-event", () => {}),
  ]);
}

// --- actions ----------------------------------------------------------------

/** Load everything the home screen shows. */
export async function loadAll() {
  const [me, peers, info, clip, labels] = await Promise.all([
    commands.getIdentity(),
    commands.getPeers(),
    commands.sessionInfo(),
    commands.clipboardSyncEnabled(),
    commands.getDeviceLabels(),
  ]);
  setState("labels", reconcile(labels));
  loadKinds().catch(() => {});
  commands.computerAudioStatus().then((s) => setState("computerAudio", reconcile(s)), () => {});
  commands.syncPairs().then((p) => setState("syncPairs", reconcile(p)), () => {});
  loadNotes().catch(() => {});
  loadTimers().catch(() => {});
  loadReadLater().catch(() => {});
  setState("peers", reconcile(peers, { key: "node_id" }));
  setState({
    me,
    account: { username: info.username ?? "", server: info.server_url ?? "" },
    clipSync: clip,
  });
}

/** What the quick panel shows, read fresh each time it opens: your devices,
 *  their live links, labels and statuses (asked again), and whether a
 *  phone keeps this computer quiet. */
export async function loadPanel() {
  const [peers, links, labels, quiet] = await Promise.all([
    commands.getPeers(),
    commands.linkStats().catch(() => []),
    commands.getDeviceLabels(),
    commands.phoneQuiet().catch(() => [] as string[]),
  ]);
  setState("labels", reconcile(labels));
  loadKinds().catch(() => {});
  setState("links", reconcile(Object.fromEntries(links.map((l) => [l.node_id, l.transport]))));
  setState("quality", reconcile(Object.fromEntries(links.map((l) => [l.node_id, l.quality]))));
  setState("peers", reconcile(peers, { key: "node_id" }));
  setState({ quietPhones: quiet });
  // Battery and the rest arrive as device-status-event.
  for (const l of links) commands.requestStatus(l.node_id).catch(() => {});
}

export async function refreshDevices() {
  await unwrap(commands.refreshFromServer());
  setState("peers", reconcile(await commands.getPeers(), { key: "node_id" }));
}

export async function signIn(server: string, user: string, pass: string, key: string, create: boolean) {
  await unwrap(create ? commands.authRegister(server, user, pass) : commands.authLogin(server, user, pass));
  await unwrap(commands.setEncryptionKey(key));
  await startEvents();
  await refreshDevices().catch(() => {});
  await loadAll();
  // Let the other devices know how to reach us (background).
  commands.reportFirewall();
}

/** Join the account another device invites to: its 6-digit code (with
 *  the server, as for signing in) or a pasted `mydomain://join?…` link.
 *  Signs in with that device's key; no password. */
export async function joinAccount(server: string, codeOrLink: string) {
  const v = codeOrLink.trim();
  await unwrap(/^mydomain:\/\/join\?/i.test(v) ? commands.joinWithLink(v) : commands.joinWithCode(server, v));
  await startEvents();
  await refreshDevices().catch(() => {});
  await loadAll();
  commands.reportFirewall();
}

/** Started signed in (the session came back from the OS keychain)? Then
 *  load the app without the sign-in screen. */
export async function resume(): Promise<boolean> {
  if (!(await commands.isReady())) return false;
  await startEvents();
  commands.phoneQuiet().then((p) => setState("quietPhones", p), () => {});
  await loadAll();
  refreshDevices().catch(() => {});
  return true;
}

export async function sendMessage(node: string, text: string, again?: string): Promise<string> {
  // Pending until the device acks it ("message-delivered"); the core resends
  // until then. The bubble goes in first so a fast receipt can't beat it.
  // `again`: the id of a failed message being sent again (same id, so the
  // history and the device see one message, not two).
  const mid = again ?? crypto.randomUUID();
  if (again) setState("messages", (list) => list.filter((m) => m.mid !== again));
  const id = ++seq;
  const saved = chatKeep();
  setState("messages", produce((list) => list.push({ id, node, dir: "out", text, ts: now(), mid, pending: true, saved })));
  try {
    const via = await unwrap(commands.sendMessage(node, text, mid));
    setState("messages", (m) => m.id === id, "via", via);
    return via;
  } catch (e) {
    // Kept (marked) as it is in the history.
    setState("messages", (m) => m.id === id, { pending: false, failed: true });
    throw e;
  }
}

export async function connect(node: string) {
  setState("progress", node, "quic");
  await unwrap(commands.connect(node));
}

/** Close the link now; it comes back when either side sends something. */
export async function disconnect(node: string) {
  await unwrap(commands.disconnect(node));
}

/** Close the link and connect afresh (for a link that's up but stuck). */
export async function reconnect(node: string) {
  setState("progress", node, "quic");
  await unwrap(commands.reconnect(node));
}

/** Forget the chat with a device, on this computer only (its saved
 *  history too). */
export async function clearChat(node: string) {
  setState("messages", (list) => list.filter((m) => m.node !== node));
  await commands.clearChatHistory(node);
  setChatTick((x) => x + 1);
}

// --- message history (chat_history.rs) ------------------------------------------

/** "Keep message history" (Settings); on by default. */
const [chatKeep, setChatKeepSignal] = createSignal(true);
/** Bumped when saved messages were cleared: chats reload. */
const [chatTick, setChatTick] = createSignal(0);
export { chatKeep, chatTick };

/** Read the "Keep message history" setting. */
export async function loadChatKeep() {
  setChatKeepSignal(await commands.chatHistoryEnabled());
}

/** Turn the message history on or off; off forgets what was saved. */
export async function setChatKeep(on: boolean) {
  await commands.setChatHistoryEnabled(on);
  setChatKeepSignal(on);
  if (!on) {
    setState("messages", {}, "saved", false);
    setChatTick((x) => x + 1);
  }
}

/** A saved message as a chat bubble. */
function bubbleOf(r: ChatRecord_Serialize): ChatMessage {
  const incoming = r.status === "received";
  return {
    id: ++seq,
    node: (incoming ? r.from_node : r.to_node) ?? "",
    dir: incoming ? "in" : "out",
    text: r.text,
    ts: r.at ?? 0,
    mid: r.id,
    // This session's own bubbles carry the live state (sending, queued);
    // one saved earlier that never got its receipt just shows no marker.
    delivered: r.status === "delivered",
    failed: r.status === "failed",
    cut: r.truncated,
    saved: true,
  };
}

/** A device's saved messages before message `before` (the newest without
 *  it): the last `limit`, oldest first, and whether older ones are kept. */
export async function chatPage(node: string, before: string | null, limit: number): Promise<{ messages: ChatMessage[]; more: boolean }> {
  const p = await commands.chatHistory(node, before, limit);
  return { messages: p.entries.map(bubbleOf), more: p.more };
}

export async function setClipSync(on: boolean) {
  try {
    await (on ? commands.enableClipboardSync() : commands.disableClipboardSync());
    setState("clipSync", on);
  } catch (e) {
    // Out of step with the core: show what it really holds, and say why.
    toast(friendlyError(e), "error");
    try {
      setState("clipSync", await commands.clipboardSyncEnabled());
    } catch {
      /* the switch keeps its last value */
    }
  }
}

// Whether "Keep a clipboard history" is on (Settings), so a device page
// doesn't promise a history that isn't kept.
const [clipKept, setClipKept] = createSignal(true);
export { clipKept, setClipKept };
export async function loadClipKept() {
  try {
    setClipKept(await commands.clipHistoryEnabled());
  } catch {
    /* stays as it was */
  }
}

export async function loadClipHistory() {
  try {
    setState("clipHistory", JSON.parse(await commands.clipboardHistory()) as ClipEntry[]);
  } catch {
    setState("clipHistory", []);
  }
}

export async function clearClipHistory() {
  await commands.clearClipboardHistory();
}

/** Copy a verification code your phone sent (concealed; cleared from the
 *  clipboard after 90 seconds). Says so, or that it expired. */
export async function copyVerificationCode(id: string): Promise<boolean> {
  try {
    await unwrap(commands.copyVerificationCode(id));
    toast(t("otp.copied"), "ok");
    return true;
  } catch {
    toast(t("otp.expired"), "error");
    return false;
  }
}

/** Copy a history entry back onto this computer's clipboard. */
export async function copyText(text: string) {
  await unwrap(commands.copyToClipboard(text));
}

export async function pullClipboard(node: string): Promise<string> {
  const text = await unwrap(commands.getClipboard(node));
  // Empty: nothing there to copy (or a password it keeps to itself).
  if (text) addActivity({ icon: "📋", tone: "ok", node, text: t("activity.clipboardCopied", { name: peerName(node) }) });
  return text;
}

export async function shareNotification(title: string, body: string) {
  await commands.shareNotification(title, body, "my-domain");
  addActivity({ icon: "🔔", tone: "ok", text: t("activity.notificationSent", { title }) });
}

/** Send a notification to one device only (its own page). */
export async function sendNotificationTo(node: string, title: string, body: string) {
  await commands.sendNotificationTo(node, title, body, "my-domain");
  addActivity({ icon: "🔔", tone: "ok", text: t("activity.notificationSent", { title }) });
}

/** Press a shared notification's button (`index`), reply to it (`text`), or
 *  dismiss it (-1: it leaves the list, on the phone too). Pressing or
 *  replying marks it handled. Returns the transport, or "queued". */
export async function notificationAction(n: PhoneNotification, index: number, text?: string): Promise<string> {
  if (!n.key) {
    // Nothing to tell the device; dismissing just forgets it here.
    if (index < 0) {
      await commands.forgetPhoneNotification(n.id);
      return "local";
    }
    throw new Error(t("notifications.cantAct"));
  }
  const via = await unwrap(commands.notificationAction(n.from, n.key, index, text ?? null));
  if (index < 0) setHistoryTick((x) => x + 1);
  return via;
}

/** Bumped per device when its notifications here changed. */
const [notifTicks, setNotifTicks] = createStore<Record<string, number>>({});
function bumpNotifs(node: string) {
  setNotifTicks(node, (x = 0) => x + 1);
}
export function notifTick(node: string): number {
  return notifTicks[node] ?? 0;
}

/** Device `node`'s notifications now, by conversation, newest first. */
export function phoneNotifications(node: string): Promise<NotifGroup[]> {
  return commands.phoneNotifications(node);
}

export function phoneNotifPrefs(): Promise<NotifPrefs> {
  return commands.phoneNotifPrefs();
}

/** Private mode and "only while my phone isn't in use"; the phones hear at once. */
export async function setPhoneNotifPrefs(prefs: NotifPrefs) {
  await commands.setPhoneNotifPrefs(prefs);
}

// --- notification history (kept by the backend, notif_history.rs) ---

export type HistoryPage = HistoryPage_Serialize;
export type HistoryEntry = HistoryPage["entries"][number];

/** Bumped when the history may have changed (a notification came, one was
 *  dismissed), so the history view reloads. */
const [historyTick, setHistoryTick] = createSignal(0);
export { historyTick };

/** A device's kept notifications: the first `limit` matching `query`
 *  (title, text or app), from `app` only when given. */
export function notificationHistory(node: string, query: string, app: string | null, limit: number): Promise<HistoryPage> {
  return commands.notificationHistory(node, query, app, limit);
}

export async function clearNotificationHistory(node: string) {
  await commands.clearNotificationHistory(node);
  setHistoryTick((x) => x + 1);
}

export function mutedApps(): Promise<string[]> {
  return commands.mutedApps();
}

/** Replace the muted list (returned tidied). A newly muted app's
 *  notifications also leave the lists here (the backend drops them). */
export async function setMutedApps(apps: string[]): Promise<string[]> {
  return commands.setMutedApps(apps);
}

// --- clipboard history (kept by the backend, clip_history.rs) ---

export type ClipPage = ClipPage_Serialize;
export type ClipRecord = ClipPage["entries"][number];

/** Bumped when the clipboard history changed (`clip-history-changed`), so
 *  the device's clipboard history tile reloads. */
const [clipTick, setClipTick] = createSignal(0);
export { clipTick };

/** A device's kept clips, sent and received: the first `limit` matching
 *  `query` (every word in the text). */
export function clipHistory(node: string, query: string, limit: number): Promise<ClipPage> {
  return commands.clipHistory(node, query, limit);
}

export async function clearClipHistoryOf(node: string) {
  await commands.clearClipHistory(node);
}

/** Send a kept clip to a device's clipboard again. Returns the transport,
 *  or "queued". */
export async function sendClipAgain(node: string, text: string): Promise<string> {
  return unwrap(commands.sendText(node, text, "clipboard"));
}

export type ClipPicture = ClipPage["pictures"][number];

/** A kept picture at full size, as a data URL. */
export function clipPictureUrl(id: number): Promise<string> {
  return unwrap(commands.clipPicture(id));
}

/** Put a kept picture back on this computer's clipboard. */
export async function copyClipPicture(id: number) {
  await unwrap(commands.copyClipPicture(id));
}

/** Send a kept picture to a device's clipboard again (a transfer). */
export async function sendClipPictureAgain(node: string, id: number) {
  await unwrap(commands.sendClipPicture(node, id));
}

/** Save a kept picture where the user picks; the path, or null if closed. */
export function saveClipPicture(id: number): Promise<string | null> {
  return unwrap(commands.saveClipPicture(id));
}

export async function requestApps(node: string) {
  await unwrap(commands.requestApps(node));
}

export async function toggleApp(node: string, pkg: string) {
  const cur = state.apps[node]?.subscribed ?? [];
  const next = cur.includes(pkg) ? cur.filter((p) => p !== pkg) : [...cur, pkg];
  await unwrap(commands.subscribeApps(node, JSON.stringify(next)));
  setState("apps", node, "subscribed", next);
}

/** Ask a device for its battery; the answer lands in `state.status`. */
export async function requestStatus(node: string) {
  await unwrap(commands.requestStatus(node));
}

/** Returns the transport, or "queued" (rings once the device is reachable). */
/** Run an action the device listed in its status, then ask for its status
 *  again so the buttons show the new state. */
export async function runAction(node: string, name: string, args: Record<string, unknown> = {}): Promise<string> {
  const via = await unwrap(commands.runAction(node, name, JSON.stringify(args)));
  setTimeout(() => requestStatus(node).catch(() => {}), 400);
  return via;
}

/** Run one of this computer's own actions (`localActions`) now. */
export async function runLocalAction(name: string, args: Record<string, unknown> = {}): Promise<string> {
  return unwrap(commands.runLocalAction(name, JSON.stringify(args)));
}

/** Send what's copied on this computer (text, else a picture) to a device's
 *  clipboard. Returns "sent", or "queued" (goes once it's reachable). */
export async function sendClipboardTo(node: string): Promise<string> {
  return unwrap(commands.sendClipboard(node));
}

export async function ringDevice(node: string): Promise<string> {
  return unwrap(commands.ringDevice(node));
}

/** Returns the transport, or "queued" (opens once the device is reachable). */
export async function openUrlOn(node: string, url: string): Promise<string> {
  const via = await unwrap(commands.openUrlOn(node, url));
  addActivity({ icon: "", tone: "ok", node, text: t("activity.sentLink", { name: peerName(node), url }) });
  return via;
}

/** Send a file (a path on this computer). It shows as `waiting` until the
 *  device starts taking it; returns the transfer id. */
export async function sendFile(node: string, path: string): Promise<string> {
  const id = await unwrap(commands.sendFile(node, path));
  if (!state.transfers[id]) {
    const name = path.split(/[\\/]/).pop() || path;
    setState("transfers", id, { id, node, name, done: 0, total: 0, incoming: false, state: "waiting", ts: now() });
  }
  return id;
}

/** Speed in bytes a second, smoothed over the moves seen, and when `done`
 *  last moved. */
function smooth(cur: { done: number; rate?: number; movedAt?: number } | undefined, done: number) {
  const at = now();
  let rate = cur?.rate;
  if (cur?.movedAt && done > cur.done && at > cur.movedAt) {
    const inst = ((done - cur.done) * 1000) / (at - cur.movedAt);
    rate = rate === undefined ? inst : rate * 0.7 + inst * 0.3;
  }
  const movedAt = !cur || done !== cur.done ? at : (cur.movedAt ?? at);
  return { rate, movedAt };
}

/** Send several files and folders as one batch: one row, its files
 *  inside. Returns how many files go. */
export async function sendBatch(node: string, paths: string[]): Promise<number> {
  const b = await unwrap(commands.sendBatch(node, paths));
  return b.count;
}

/** Send what was dropped or picked: one file on its own, anything more
 *  (or a folder) as a batch. How many files go. */
export async function sendPaths(node: string, paths: string[]): Promise<number> {
  if (paths.length === 1) {
    try {
      await sendFile(node, paths[0]);
      return 1;
    } catch (e) {
      // A folder: it goes whole, as a batch.
      if (!String(e instanceof Error ? e.message : e).includes("not a file")) throw e;
    }
  }
  return sendBatch(node, paths);
}

/** Pause or resume a transfer or a batch, either way. */
export async function pauseTransfer(id: string, paused: boolean) {
  await unwrap(commands.transferPause(id, paused));
  if (state.transfers[id]) setState("transfers", id, "paused", paused);
}

/** Send a failed transfer again; the id to follow. */
export async function retryTransfer(id: string): Promise<string> {
  return unwrap(commands.transferRetry(id));
}

/** Send a whole folder (a path on this computer); the device recreates it
 *  under its downloads. Each file inside shows up as its own transfer as
 *  it starts; returns how many files there are. */
export async function sendFolder(node: string, path: string): Promise<number> {
  return unwrap(commands.sendFolder(node, path));
}

/** Choose files (one or many) in the system dialog and send them; false if none was chosen. */
export async function pickAndSendFile(node: string): Promise<boolean> {
  const paths = await commands.pickFiles();
  if (paths.length === 0) return false;
  await sendPaths(node, paths);
  return true;
}

/** Choose a folder in the system dialog and send everything in it; how many
 *  files went, 0 if none was chosen. */
export async function pickAndSendFolder(node: string): Promise<number> {
  const path = await commands.pickFolder();
  if (!path) return 0;
  return sendFolder(node, path);
}

/** Stop a transfer; the core answers with file-failed ("cancelled"). */
// --- synced folders ---

/** Pick a folder on this computer (null: cancelled). */
export function pickFolder(): Promise<string | null> {
  return commands.pickFolder();
}

/** Sync the folder at `path` with `node`; the other device is asked. */
export async function syncCreate(node: string, path: string, mode: string): Promise<string> {
  return unwrap(commands.syncCreate(node, path, mode));
}

export async function syncAccept(id: string, path: string) {
  await unwrap(commands.syncAccept(id, path));
}

/** Stop syncing on both devices (or decline an invitation); files stay. */
export async function syncRemove(id: string) {
  await unwrap(commands.syncRemove(id));
}

export async function syncPause(id: string, paused: boolean) {
  await unwrap(commands.syncPause(id, paused));
}

export async function syncNow(id: string) {
  await unwrap(commands.syncNow(id));
}

export async function syncOpenFolder(id: string) {
  await unwrap(commands.syncOpenFolder(id));
}

export async function cancelFile(id: string) {
  await commands.cancelFile(id);
}

/** Show a received file in Finder / Explorer. */
export async function revealFile(path: string) {
  await unwrap(commands.revealFile(path));
}

/** Open a received file with its default app. */
export async function openFile(path: string) {
  await unwrap(commands.openFile(path));
}

/** Silence this device's ring. */
/** The tray's "Open" on a device, or a click on a pop-up about one: call
 *  `cb` with its node id, and the tab and tile to show when it says (a chat
 *  message's opens "messages" / "chat"). Resolves to an unsubscribe function. */
export function onOpenDevice(cb: (node: string, tab?: string, tile?: string) => void): Promise<() => void> {
  return listen<{ node_id: string; tab?: string | null; tile?: string | null }>("open-device", (e) =>
    cb(e.payload.node_id, e.payload.tab ?? undefined, e.payload.tile ?? undefined),
  );
}

/** The quick panel's footer opened this window at a place: "home",
 *  "settings" or "search" (with the query typed there). */
export function onQuickOpen(cb: (place: string, query: string | null) => void): Promise<() => void> {
  return listen<{ place: string; query?: string | null }>("quick-open", (e) => cb(e.payload.place, e.payload.query ?? null));
}

export function dismissRing() {
  stopRing();
  setState("ringing", null);
}

export async function signOut() {
  await commands.logout();
  location.reload();
}

// --- insert from phone ---

/** A photo or scan this computer asked a phone for. */
export type InsertAsk = { id: string; mode: "photo" | "scan"; phase: "asked" | "open" | "sending" };

/** Why a request ended, for a toast. */
export function insertEndedText(reason: string, device: string): string {
  switch (reason) {
    case "timeout":
      return t("insert.timeout", { device });
    case "no_permission":
      return t("insert.noPermission", { device });
    case "failed":
      return t("insert.failed", { device });
    case "unsupported":
      return t("insert.unsupported", { device });
    case "error":
      return t("insert.error", { device });
    default:
      return t("insert.cancelled", { device });
  }
}

/** Ask phone `node` for a photo or a scan; toasts what happened. */
export async function askInsert(node: string, mode: "photo" | "scan"): Promise<boolean> {
  const device = peerName(node);
  const r = await commands.insertRequest(node, mode);
  if (r.status === "error") {
    toast(friendlyError(r.error), "error");
    return false;
  }
  setState("inserts", node, { id: r.data, mode, phase: "asked" });
  toast(t(mode === "scan" ? "insert.askedScan" : "insert.askedPhoto", { device }), "info");
  return true;
}

/** Cancel what this computer asked `node` for (the phone closes its camera). */
export function cancelInsert(node: string) {
  const cur = state.inserts[node];
  if (!cur) return;
  setState("inserts", node, undefined!);
  void commands.insertCancel(cur.id).catch(() => {});
}

// --- now playing and media controls ---

/** A session that plays on a device (several apps at once). */
export type MediaSession = { id: string; app?: string; title?: string; playing: boolean };

/** What plays on a device, as its `now-playing` says (mdcore
 *  `features::media`). Times in ms; `at` is when `position` was true (this
 *  computer's clock). An older app sends only title, artist, album, app and
 *  whether it plays. */
export type Playing = {
  title: string;
  artist?: string;
  album?: string;
  app?: string;
  playing: boolean;
  duration?: number;
  position?: number;
  at: number;
  canNext?: boolean;
  canPrev?: boolean;
  canSeek?: boolean;
  volume?: number;
  volumeMax?: number;
  /** The artwork / app icon as data: URLs (from base64 JPEG or PNG). */
  art?: string;
  icon?: string;
  session?: string;
  sessions: MediaSession[];
};

const strOf = (v: unknown) => (typeof v === "string" && v.trim() ? v : undefined);
const numOf = (v: unknown) => (typeof v === "number" && Number.isFinite(v) && v >= 0 ? v : undefined);
const boolOf = (v: unknown) => (typeof v === "boolean" ? v : undefined);

/** A base64 picture as a data: URL (PNG starts "iVBOR", else JPEG). */
function pictureUrl(v: unknown): string | undefined {
  const b = strOf(v);
  if (!b || !/^[A-Za-z0-9+/=]+$/.test(b)) return undefined;
  return "data:image/" + (b.startsWith("iVBOR") ? "png" : "jpeg") + ";base64," + b;
}

/** A `now-playing` media object (or a status's `now_playing`) checked;
 *  null for nothing playing. */
export function playingOf(m: unknown, at = Date.now()): Playing | null {
  if (!m || typeof m !== "object") return null;
  const o = m as Record<string, unknown>;
  const title = strOf(o.title);
  if (!title || (o.state !== "playing" && o.state !== "paused")) return null;
  const vmax = numOf(o.volume_max);
  const sessions = Array.isArray(o.sessions)
    ? o.sessions.flatMap((x) => {
        const s = (x ?? {}) as Record<string, unknown>;
        const id = strOf(s.id);
        return id ? [{ id, app: strOf(s.app), title: strOf(s.title), playing: s.state === "playing" }] : [];
      })
    : [];
  return {
    title,
    artist: strOf(o.artist),
    album: strOf(o.album),
    app: strOf(o.app),
    playing: o.state === "playing",
    duration: numOf(o.duration) || undefined,
    position: numOf(o.position),
    at,
    canNext: boolOf(o.can_next),
    canPrev: boolOf(o.can_prev),
    canSeek: boolOf(o.can_seek),
    volume: vmax ? numOf(o.volume) : undefined,
    volumeMax: vmax || undefined,
    art: pictureUrl(o.art),
    icon: pictureUrl(o.icon),
    session: strOf(o.session),
    sessions,
  };
}

/** Where a track is at `nowMs`: it runs on while playing, never past the end. */
export function positionAt(p: Playing, nowMs = Date.now()): number | undefined {
  if (p.position === undefined) return undefined;
  const moved = p.playing ? p.position + Math.max(0, nowMs - p.at) : p.position;
  return p.duration ? Math.min(moved, p.duration) : moved;
}

/** "3:07", "1:02:05". */
export function clock(ms: number): string {
  const s = Math.floor(Math.max(0, ms) / 1000);
  const h = Math.floor(s / 3600);
  const m = Math.floor((s % 3600) / 60);
  const sec = String(s % 60).padStart(2, "0");
  return h > 0 ? h + ":" + String(m).padStart(2, "0") + ":" + sec : m + ":" + sec;
}

function setPlaying(from: string, media: unknown) {
  if (!from) return;
  const p = playingOf(media);
  setState("playing", from, p ? reconcile(p) : undefined!);
}

/** Control what plays on `node` (the backend's `media_command`); toasts why
 *  it couldn't. A play/pause, seek or volume shows at once (the device's
 *  next now-playing confirms it). */
export async function mediaCommand(node: string, action: string, value?: number, session?: string): Promise<boolean> {
  const r = await commands.mediaCommand(node, action, value ?? null, session ?? null);
  if (r.status === "error") {
    toast(friendlyError(r.error), "error");
    return false;
  }
  const cur = state.playing[node];
  if (cur && (action === "play" || action === "pause" || action === "play_pause")) {
    const playing = action === "play" ? true : action === "pause" ? false : !cur.playing;
    setState("playing", node, { playing, position: positionAt(cur), at: Date.now() });
  } else if (cur && action === "seek" && value !== undefined) {
    setState("playing", node, { position: value, at: Date.now() });
  } else if (cur && action === "volume_set" && value !== undefined) {
    setState("playing", node, "volume", value);
  }
  // The device only tells when something changed: ask once more shortly, so
  // a command it couldn't do puts the real state back.
  if (action !== "session" || cur) setTimeout(() => requestStatus(node).catch(() => {}), 900);
  return true;
}

/** Keep hearing what plays on `node` while its tile is open. */
export function watchMedia(node: string): void {
  void commands.mediaWatch(node).catch(() => {});
}
