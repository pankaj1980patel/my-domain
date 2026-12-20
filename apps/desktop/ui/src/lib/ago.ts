// "How long ago" for a position: just now, N min, N h, N days. It reads a
// clock that ticks every 30 seconds, so a screen left open keeps it true.

import { createRoot, createSignal } from "solid-js";
import { t } from "../i18n";

const [now, setNow] = createRoot(() => createSignal(Date.now()));
setInterval(() => setNow(Date.now()), 30_000);

/** Whole minutes since `at` (unix seconds), never negative. */
export function minutesSince(at: number): number {
  return Math.max(0, Math.floor((now() / 1000 - at) / 60));
}

/** "just now", "5 min ago", "3 h ago", "2 days ago". */
export function agoText(at: number): string {
  const mins = minutesSince(at);
  if (mins < 1) return t("locate.justNow");
  if (mins < 60) return t("locate.minsAgo", { mins });
  const hours = Math.floor(mins / 60);
  if (hours < 24) return t("locate.hoursAgo", { hours });
  return t("locate.daysAgo", { days: Math.floor(hours / 24) });
}

/** A position older than this is "last seen", not "where it is". */
export const STALE_MINUTES = 60;

/** Seconds left until `until` (unix seconds), in whole minutes rounded up. */
export function minutesLeft(until: number): number {
  return Math.max(0, Math.ceil((until - now() / 1000) / 60));
}
