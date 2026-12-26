/** How late a watched screen's video is, and what was lost on the way.
 *  Measured while watching, reported every 5 s (console, the event log, the
 *  Developer screen, and over the picture if switched on there).
 *
 *  Delay runs from the moment the sender sent a frame (capture and encode are
 *  before that) to the moment it was drawn here. The two clocks differ, so
 *  the fastest arrival of the last minute stands for "half a round trip". */
import { createSignal } from "solid-js";
import { createStore } from "solid-js/store";
import { commands } from "../bindings";
import { logDev } from "./core";

export interface VideoReport {
  at: number;
  /** Delay percentiles, ms (null: the sender says no send times). */
  p50: number | null;
  p95: number | null;
  /** The round trip the delay includes half of (null: unknown, so the delay
   *  is only what's above the best case). */
  rtt: number | null;
  /** Frames decoded per second. */
  fps: number;
  /** Never arrived; not decoded (waiting for a key frame, or behind);
   *  decoded but replaced by a newer one before being drawn. */
  lost: number;
  skipped: number;
  replaced: number;
  keyAsks: number;
}

const OVERLAY = "videoStatsOverlay";
const [overlay, setOverlaySignal] = createSignal(localStorage.getItem(OVERLAY) === "1");
export { overlay };
export function setOverlay(on: boolean) {
  if (on) localStorage.setItem(OVERLAY, "1");
  else localStorage.removeItem(OVERLAY);
  setOverlaySignal(on);
}

/** The last report per device. */
const [reports, setReports] = createStore<Record<string, VideoReport>>({});
export { reports };

const EVERY = 5000;
/** Arrival minima kept: one per report, a minute in all (clocks drift). */
const MINIMA = 12;

/** The value `q` of the way up a sorted list. */
const at = (sorted: number[], q: number) => sorted[Math.min(sorted.length - 1, Math.floor(sorted.length * q))];

export function videoStats(node: string) {
  let minima: number[] = [];
  let low = Infinity;
  let delays: number[] = [];
  let decoded = 0;
  let lost = 0;
  let skipped = 0;
  let replaced = 0;
  let keyAsks = 0;
  let since = Date.now();
  let timer: ReturnType<typeof setInterval> | undefined;

  const clear = () => {
    delays = [];
    decoded = lost = skipped = replaced = keyAsks = 0;
    low = Infinity;
    since = Date.now();
  };
  const report = async () => {
    // Nothing happened: keep the last report.
    if (!decoded && !skipped && !lost && !keyAsks) return clear();
    if (low < Infinity) minima = [...minima, low].slice(-MINIMA);
    // Arrival − sent, less the clocks' difference: above the best case.
    const best = Math.min(...minima);
    const sorted = delays.map((d) => d - best).sort((a, b) => a - b);
    const counts = { fps: Math.round((decoded * 10_000) / (Date.now() - since)) / 10, lost, skipped, replaced, keyAsks };
    clear();
    const rtt = (await commands.nearbyStatus(node).catch(() => null))?.rtt_ms ?? null;
    const delay = (q: number) => (sorted.length ? Math.max(0, Math.round(at(sorted, q) + (rtt ?? 0) / 2)) : null);
    const r: VideoReport = { at: Date.now(), p50: delay(0.5), p95: delay(0.95), rtt, ...counts };
    setReports(node, r);
    console.info("[video]", node.slice(0, 12), r);
    logDev("video-stats", { node: node.slice(0, 12), ...r });
  };

  return {
    start() {
      minima = [];
      clear();
      clearInterval(timer);
      timer = setInterval(() => void report(), EVERY);
    },
    stop() {
      clearInterval(timer);
      timer = undefined;
    },
    arrived(sentAt: number) {
      if (sentAt) low = Math.min(low, Date.now() - sentAt);
    },
    /** A frame is on screen; `sentAt` 0: unknown. */
    drawn(sentAt: number) {
      if (sentAt) delays.push(Date.now() - sentAt);
    },
    decoded: () => void decoded++,
    lost: (n: number) => void (lost += n),
    skipped: () => void skipped++,
    replaced: () => void replaced++,
    keyAsked: () => void keyAsks++,
  };
}
