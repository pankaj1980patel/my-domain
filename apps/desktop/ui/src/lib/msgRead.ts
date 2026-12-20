// Which incoming messages are unread. The core keeps no read marker, so the
// UI keeps one per device: the time of the last look at that chat, in this
// computer's localStorage. Incoming messages after it count as unread: this
// session's (`state.messages`) and the saved ones (chat history), so
// messages that came in while the app was closed still show. Opening the
// chat marks it read, but only while the window is in front.

import { createEffect, createRoot, createSignal, on } from "solid-js";
import { chatKeep, chatPage, chatTick, state } from "./core";

const STORE = "md.msgRead";
/** Key for "before this, nothing was unread": set the first time this runs,
 *  so an old history doesn't light up every device at once. */
const BASE = "__base";

function load(): Record<string, number> {
  let r: Record<string, number> = {};
  try {
    r = JSON.parse(localStorage.getItem(STORE) ?? "{}") ?? {};
  } catch {
    /* start fresh */
  }
  if (r[BASE] === undefined) r[BASE] = Date.now();
  return r;
}

const [readAt, setReadAt] = createSignal<Record<string, number>>(load());

/** Is the window in front (visible and focused)? A message that comes in
 *  while it isn't hasn't been seen. */
const [active, setActive] = createSignal(
  typeof document === "undefined" || (document.visibilityState === "visible" && document.hasFocus()),
);
if (typeof window !== "undefined") {
  const update = () => setActive(document.visibilityState === "visible" && document.hasFocus());
  window.addEventListener("focus", update);
  window.addEventListener("blur", update);
  document.addEventListener("visibilitychange", update);
}
export const windowActive = active;

/** Everything from `node` that has come in so far is read. */
export function markRead(node: string) {
  const at = Date.now();
  setReadAt((r) => {
    const next = { ...r, [node]: at };
    try {
      localStorage.setItem(STORE, JSON.stringify(next));
    } catch {
      /* no storage: read until the next launch */
    }
    return next;
  });
}

/** `markRead` for a chat on screen: only while the window is in front, so
 *  what arrives while it's hidden or behind another app stays unread. */
export function markReadIfSeen(node: string) {
  if (active() && unreadFrom(node) > 0) markRead(node);
}

const since = (node: string) => readAt()[node] ?? readAt()[BASE] ?? 0;

// Times of the incoming messages in the saved history, per device (the
// newest page of each), refreshed when the history changes.
const [savedIn, setSavedIn] = createSignal<Record<string, number[]>>({});

createRoot(() => {
  createEffect(
    on([() => state.peers.map((p) => p.node_id).join(","), chatTick, chatKeep], ([, , keep]) => {
      if (!keep) {
        setSavedIn({});
        return;
      }
      for (const p of state.peers) {
        const node = p.node_id;
        chatPage(node, null, 50)
          .then((r) => {
            const times = r.messages.filter((m) => m.dir === "in").map((m) => m.ts);
            setSavedIn((x) => ({ ...x, [node]: times }));
          })
          .catch(() => {});
      }
    }),
  );
});

/** How many incoming messages from `node` came after it was last looked at.
 *  Saved ones include this session's (when the history is on), so the larger
 *  of the two counts is the answer. */
export function unreadFrom(node: string): number {
  const at = since(node);
  const live = state.messages.filter((m) => m.node === node && m.dir === "in" && m.ts > at).length;
  const old = (savedIn()[node] ?? []).filter((ts) => ts > at).length;
  return Math.max(live, old);
}

/** The same across every device (the sidebar badge). */
export function unreadTotal(): number {
  return state.peers.reduce((n, p) => n + unreadFrom(p.node_id), 0);
}
