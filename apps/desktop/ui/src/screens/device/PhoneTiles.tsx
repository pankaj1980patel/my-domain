// A phone's Phone tab: calling it from here, its text messages (read and
// send), its call history and its contacts. The phone answers only a
// computer it allowed "phone" (it asks its owner the first time: Allow
// once / Always / Don't allow) and reads them with Android's permission
// (it asks for that too). Nothing is kept here: each list is asked for
// again when shown, and refreshed while it's on screen.
//
// Calls go through this computer when it's the phone's hands-free
// (Bluetooth, "Calls on this computer" in Settings): you talk here. Else
// the phone places the call itself (its "call" action).

import {
  createEffect,
  createSignal,
  For,
  on,
  onCleanup,
  onMount,
  Show,
  type JSX,
} from "solid-js";
import { listen } from "@tauri-apps/api/event";
import { commands } from "../../bindings";
import { friendlyError, clockTime, shortDate } from "../../lib/words";
import { toast } from "../../components/ui";
import { Icon, type IconName } from "../../components/Icon";
import { copyText, peerName, runAction, sendMessage, state } from "../../lib/core";
import { MenuButton, type MenuItem } from "../../components/Menu";
import { callDo, callStatus, refreshCalls, watchCalls } from "../../lib/calls";
import { t } from "../../i18n";

/** How long to wait for the phone before saying it didn't answer. */
const ANSWER_WAIT_MS = 20_000;
/** Lists on screen are asked for again this often, from a phone that
 *  doesn't say when its data changes (an older app); one that does is
 *  asked when it says so (`phone_data_changed`). */
const REFRESH_MS = 120_000;
/** An open conversation, more often. */
const THREAD_REFRESH_MS = 30_000;

type Answer = {
  from: string;
  req: string;
  what: string;
  items: unknown[];
  next?: number | null;
  error?: string | null;
};

// Every answer, once, to whoever asked (by request id).
const waiting = new Map<string, (a: Answer) => void>();
// Phones that said their data changed at least once: they push, so they
// aren't polled; and who wants to hear of it.
const pushing = new Set<string>();
const onChanged = new Set<(node: string) => void>();
let listening: Promise<unknown> | undefined;
function listenOnce() {
  listening ??= listen<Answer>("phone-data", (e) => {
    if (e.payload.what === "changed") {
      pushing.add(e.payload.from);
      onChanged.forEach((f) => f(e.payload.from));
      return;
    }
    const done = waiting.get(e.payload.req);
    if (!done) return;
    waiting.delete(e.payload.req);
    done(e.payload);
  });
  return listening;
}

/** A sentence for the user; `code` is what the phone said, for the callers
 *  that act on it (retrying quietly while the phone waits for its owner). */
class PhoneError extends Error {
  constructor(
    message: string,
    readonly code: string,
  ) {
    super(message);
  }
}

/** The words for an error the phone sent (a fixed code, or older text). */
function reason(code: string, name: string): string {
  switch (code) {
    case "not_allowed":
      return t("phone.notAllowed", { name });
    case "no_access":
      return t("phone.noAccess", { name });
    case "not on this device":
    case "no_sms":
      return t("phone.notHere", { name });
    case "bad request":
      return t("phone.badRequest");
    case "too_many":
      return t("phone.tooMany");
    case "not_sent":
      return t("phone.notSent", { name });
    default:
      return t("phone.failedTry", { name });
  }
}

/** Ask phone `node` for `what`; the answer, or a sentence why there's none. */
async function ask(
  node: string,
  what: string,
  args: object,
): Promise<{ items: unknown[]; next: number | null }> {
  await listenOnce();
  const r = await commands.phoneDataGet(node, what, JSON.stringify(args));
  if (r.status === "error") throw new PhoneError(friendlyError(r.error), "ask");
  const req = r.data;
  const a = await new Promise<Answer | undefined>((resolve) => {
    const timer = setTimeout(() => {
      waiting.delete(req);
      resolve(undefined);
    }, ANSWER_WAIT_MS);
    waiting.set(req, (a) => {
      clearTimeout(timer);
      resolve(a);
    });
  });
  const name = peerName(node);
  if (!a) throw new PhoneError(t("phone.noAnswer", { name }), "no_answer");
  if (a.error) throw new PhoneError(reason(a.error, name), a.error);
  return {
    items: Array.isArray(a.items) ? a.items : [],
    next: typeof a.next === "number" ? a.next : null,
  };
}

/** A list from the phone, asked for now and again every `every` ms while
 *  it's shown (and this window is visible); `more()` adds the next page. */
function usePhoneList<T>(
  node: () => string,
  what: string,
  args: () => object | null,
  every = REFRESH_MS,
) {
  const [items, setItems] = createSignal<T[]>([]);
  const [next, setNext] = createSignal<number | null>(null);
  const [loading, setLoading] = createSignal(false);
  const [problem, setProblem] = createSignal<string>();
  let gen = 0;
  // While the phone waits for its owner (or for Android's yes), ask again
  // quietly every few seconds, for a couple of minutes.
  let retry: ReturnType<typeof setTimeout> | undefined;
  let retries = 0;
  const load = async (more = false) => {
    clearTimeout(retry);
    const a = args();
    if (!a) {
      // Nothing to ask for now: an answer still on its way is for something else.
      gen++;
      setLoading(false);
      return;
    }
    const mine = ++gen;
    setLoading(true);
    try {
      const offset = more ? (next() ?? 0) : 0;
      // A refresh asks for as many as are shown (pages already added stay);
      // the phone answers at most 200 at a time, so the rest follow.
      const shown = items().length;
      const limit = more ? 50 : Math.max(50, Math.min(200, shown));
      let r = await ask(node(), what, { ...a, offset, limit });
      let got = r.items as T[];
      while (!more && mine === gen && r.next != null && got.length < shown) {
        r = await ask(node(), what, { ...a, offset: r.next, limit: Math.min(200, shown - got.length) });
        got = [...got, ...(r.items as T[])];
      }
      if (mine !== gen) return;
      setItems(more ? [...items(), ...got] : got);
      setNext(r.next);
      setProblem(undefined);
      retries = 0;
    } catch (e) {
      if (mine === gen) {
        setProblem(e instanceof Error ? e.message : String(e));
        const code = e instanceof PhoneError ? e.code : "";
        if ((code === "not_allowed" || code === "no_access") && retries++ < 24) {
          retry = setTimeout(() => {
            if (!document.hidden) void load();
          }, 5000);
        }
      }
    } finally {
      if (mine === gen) setLoading(false);
    }
  };
  createEffect(
    on([node, args], () => {
      setItems([]);
      setNext(null);
      setProblem(undefined);
      retries = 0;
      void load();
    }),
  );
  // The phone said it changed: ask again now, or when the window is back.
  let stale = false;
  const changed = (from: string) => {
    if (from !== node()) return;
    if (document.hidden || loading()) stale = true;
    else void load();
  };
  const shown = () => {
    if (!document.hidden && stale && !loading()) {
      stale = false;
      void load();
    }
  };
  void listenOnce().then(() => onChanged.add(changed));
  document.addEventListener("visibilitychange", shown);
  const timer = setInterval(() => {
    if (document.hidden || loading()) return;
    if (!pushing.has(node()) || stale) {
      stale = false;
      void load();
    }
  }, every);
  onCleanup(() => {
    clearInterval(timer);
    clearTimeout(retry);
    onChanged.delete(changed);
    document.removeEventListener("visibilitychange", shown);
  });
  return {
    items,
    next,
    loading,
    problem,
    reload: () => load(),
    more: () => load(true),
  };
}

/** Today: the time; else the date. */
const when = (ts: number) =>
  new Date(ts).toDateString() === new Date().toDateString()
    ? clockTime(ts)
    : shortDate(ts);

/** "3:05" for a call's length in seconds. */
const length = (s: number) => {
  const h = Math.floor(s / 3600);
  const m = Math.floor((s % 3600) / 60);
  const ss = String(s % 60).padStart(2, "0");
  return h ? `${h}:${String(m).padStart(2, "0")}:${ss}` : `${m}:${ss}`;
};

/** This computer carries calls for phone `node` now (Bluetooth). */
function callsHere(node: string): boolean {
  const s = callStatus();
  if (!s?.enabled || !s.connected) return false;
  if (!s.device_name) return true;
  const nice = (n: string) => n.trim().toLowerCase();
  const dev = nice(s.device_name);
  if (dev === nice(peerName(node))) return true;
  // Bluetooth shows the phone under its own name, which may differ from the
  // name given here. If it matches no device, and this is the only phone,
  // it is this one.
  const named = state.peers.some(
    (p) => nice(p.name) === dev || nice(peerName(p.node_id)) === dev,
  );
  if (named) return false;
  const phones = Object.keys(state.status).filter(
    (n) => state.status[n]?.phoneData,
  );
  return phones.length === 1 && phones[0] === node;
}

/** Call `number` with phone `node`: through this computer if it's the
 *  phone's hands-free, else on the phone. */
export async function callNumber(node: string, number: string) {
  const n = number.trim();
  if (!n) return;
  if (callsHere(node)) {
    if (callStatus()?.phase !== "idle") return toast(t("phone.busy"), "error");
    return callDo(commands.callDial(n));
  }
  if (!state.status[node]?.actions.includes("call"))
    return toast(t("phone.cantCall", { name: peerName(node) }), "error");
  try {
    await runAction(node, "call", { number: n });
    toast(t("phone.callingOnPhone", { name: peerName(node) }), "ok");
  } catch (e) {
    toast(friendlyError(e), "error");
  }
}

// "Text" from the call history or contacts opens this number in Messages.
const [textTo, setTextTo] = createSignal<{
  node: string;
  number: string;
  name?: string;
}>();

// The Phone card shows one of Calls, Texts and Contacts at a time, per phone.
export type PhonePane = "calls" | "texts" | "contacts";
const PANE_OF: Record<string, PhonePane> = {
  "phone-call": "calls",
  "phone-sms": "texts",
  "phone-contacts": "contacts",
};
const [phonePane, setPhonePaneAll] = createSignal<Record<string, PhonePane>>({});
const MOCK_PANE = import.meta.env.MODE === "mock" ? ((new URLSearchParams(location.search).get("pane") as PhonePane | null) ?? undefined) : undefined;
export const paneOf = (node: string): PhonePane => phonePane()[node] ?? MOCK_PANE ?? "calls";
/** Open one of the card's tabs (the page's own sub-tabs pick it). */
export const setPhonePane = (node: string, pane: PhonePane) => setPhonePaneAll({ ...phonePane(), [node]: pane });

/** A link to an old tile id (phone-call, phone-sms, phone-contacts) opens
 *  that tab of the Phone card. Other ids are ignored. */
export function showPhonePane(node: string, tile?: string) {
  const pane = tile ? PANE_OF[tile] : undefined;
  if (pane) setPhonePaneAll({ ...phonePane(), [node]: pane });
}

/** Calls, Texts and Contacts as tabs inside one card. A tab is built the
 *  first time it's opened and then kept (a draft text or a search stays). */
/** `bare`: the page shows Calls, Texts and Contacts as its own sub-tabs, so
 *  the card leaves out its switch. */
export function PhoneTile(props: { node: string; bare?: boolean }) {
  const panes: { id: PhonePane; icon: IconName; label: () => string }[] = [
    { id: "calls", icon: "call", label: () => t("phone.calls.title") },
    { id: "texts", icon: "sms", label: () => t("phone.sms.title") },
    { id: "contacts", icon: "contact", label: () => t("phone.contacts.title") },
  ];
  const [seen, setSeen] = createSignal<Set<PhonePane>>(new Set());
  createEffect(() => {
    const p = paneOf(props.node);
    if (!seen().has(p)) setSeen(new Set([...seen(), p]));
  });
  let list: HTMLDivElement | undefined;
  const pick = (id: PhonePane) => setPhonePaneAll({ ...phonePane(), [props.node]: id });
  const onKey = (e: KeyboardEvent) => {
    const i = panes.findIndex((p) => p.id === paneOf(props.node));
    const step = e.key === "ArrowRight" ? 1 : e.key === "ArrowLeft" ? -1 : 0;
    if (!step) return;
    e.preventDefault();
    const next = panes[(i + step + panes.length) % panes.length];
    pick(next.id);
    list?.querySelector<HTMLButtonElement>(`[data-pane="${next.id}"]`)?.focus();
  };
  return (
    <article class="tile tile-wide phone-card" classList={{ "phone-card-bare": props.bare }}>
      <Show when={!props.bare}>
      <div class="phone-card-tabs" role="tablist" aria-label={t("device.tab.phone")} ref={list} onKeyDown={onKey}>
        <For each={panes}>
          {(p) => (
            <button
              type="button"
              role="tab"
              class="phone-card-tab"
              data-pane={p.id}
              id={`phone-tab-${p.id}`}
              aria-selected={paneOf(props.node) === p.id}
              aria-controls={`phone-pane-${p.id}`}
              tabIndex={paneOf(props.node) === p.id ? 0 : -1}
              onClick={() => pick(p.id)}
            >
              <Icon name={p.icon} size={16} />
              {p.label()}
            </button>
          )}
        </For>
      </div>
      </Show>
      <For each={panes}>
        {(p) => (
          <Show when={seen().has(p.id)}>
            <div
              class="phone-card-pane"
              role="tabpanel"
              id={`phone-pane-${p.id}`}
              aria-labelledby={`phone-tab-${p.id}`}
              hidden={paneOf(props.node) !== p.id}
            >
              {p.id === "calls" ? (
                <PhoneCallsTile node={props.node} />
              ) : p.id === "texts" ? (
                <PhoneSmsTile node={props.node} />
              ) : (
                <PhoneContactsTile node={props.node} />
              )}
            </div>
          </Show>
        )}
      </For>
    </article>
  );
}

function Problem(props: { text?: string; onRetry: () => void }) {
  return (
    <Show when={props.text}>
      <div class="row phone-problem" role="status">
        <Icon name="info" size={16} />
        <span class="muted small grow">{props.text}</span>
        <button
          class="btn btn-ghost btn-sm"
          type="button"
          onClick={props.onRetry}
        >
          <Icon name="refresh" size={14} />
          {t("phone.retry")}
        </button>
      </div>
    </Show>
  );
}

/** "Asking Pixel…" while the first answer is on its way. */
function Asking(props: { node: string; show: boolean }) {
  return (
    <Show when={props.show}>
      <p class="phone-empty" role="status">
        <span class="wake-spin" aria-hidden="true" />
        {t("phone.loading", { name: peerName(props.node) })}
      </p>
    </Show>
  );
}

function RowButton(props: {
  icon: IconName;
  label: string;
  onClick: () => void;
  tone?: "call";
}) {
  return (
    <button
      class="btn btn-ghost btn-icon phone-act"
      classList={{ "phone-act-call": props.tone === "call" }}
      type="button"
      aria-label={props.label}
      title={props.label}
      onClick={(e) => {
        e.stopPropagation();
        props.onClick();
      }}
    >
      <Icon name={props.icon} size={16} />
    </button>
  );
}

/** A round badge with a person's initials (or a phone icon for a number). */
function Avatar(props: { name?: string }) {
  const initials = () =>
    (props.name ?? "")
      .split(/\s+/)
      .filter((w) => /\p{L}/u.test(w[0] ?? ""))
      .slice(0, 2)
      .map((w) => w[0]!.toUpperCase())
      .join("");
  return (
    <span class="phone-avatar" aria-hidden="true">
      <Show when={initials()} fallback={<Icon name="user" size={16} />}>
        {initials()}
      </Show>
    </span>
  );
}

/** "Text" anywhere: that number in Texts, with the Texts tab shown. */
function textNumber(node: string, number: string, name?: string) {
  setTextTo({ node, number, name });
  showPhonePane(node, "phone-sms");
  window.dispatchEvent(
    new CustomEvent("md-device-tile", {
      detail: { node, tab: "talk", tile: "phone-sms" },
    }),
  );
}

const openCallSettings = () =>
  window.dispatchEvent(
    new CustomEvent("md-open-settings", { detail: "settings-calls" }),
  );

/** Calls: a dial pad on the left, recent calls on the right (typing on
 *  the pad narrows them). A row fills the number in; its phone button
 *  calls at once. */
export function PhoneCallsTile(props: { node: string }) {
  const [number, setNumber] = createSignal("");
  onMount(() => {
    watchCalls();
    refreshCalls();
  });
  const calls = usePhoneList<Call>(
    () => props.node,
    "call_log",
    () => ({}),
  );
  const call = (e: Event) => {
    e.preventDefault();
    void callNumber(props.node, number());
  };
  const digits = (n: string) => n.replace(/[^\d+]/g, "");
  const [kind, setKind] = createSignal<"all" | "missed" | "in" | "out">("all");
  const byKind = () => {
    const k = kind();
    if (k === "all") return calls.items();
    return calls.items().filter((c) =>
      k === "missed"
        ? c.kind === "missed" || c.kind === "rejected"
        : c.kind === k,
    );
  };
  const shown = () => {
    const q = number().trim();
    if (!q) return byKind();
    const d = digits(q);
    return byKind()
      .filter(
        (c) =>
          (d && digits(c.number).includes(d)) ||
          (c.name ?? "").toLowerCase().includes(q.toLowerCase()),
      );
  };
  const keys = ["1", "2", "3", "4", "5", "6", "7", "8", "9", "*", "0", "#"];
  const here = () => callsHere(props.node);
  return (
    <article class="tile tile-wide">
      <h2>{t("phone.calls.title")}</h2>
      <div class="phone-calls">
        <form class="phone-dialer" onSubmit={call}>
          <Show
            when={here()}
            fallback={
              <button
                type="button"
                class="phone-route"
                onClick={openCallSettings}
                title={t("phone.talkHereHow")}
              >
                <Icon name="smartphone" size={14} />
                {t("phone.ringsOn", { name: peerName(props.node) })}
                <span class="phone-route-link">{t("phone.talkHere")}</span>
              </button>
            }
          >
            <span class="phone-route on">
              <Icon name="laptop" size={14} />
              {t("phone.talkingHere")}
            </span>
          </Show>
          <div class="phone-dial">
            <input
              type="tel"
              inputmode="tel"
              aria-label={t("calls.number")}
              placeholder={t("phone.enterNumber")}
              value={number()}
              onInput={(e) => setNumber(e.currentTarget.value)}
            />
            <Show when={number()}>
              <button
                type="button"
                class="btn btn-ghost btn-icon"
                aria-label={t("phone.backspace")}
                title={t("phone.backspace")}
                onClick={() => setNumber(number().slice(0, -1))}
              >
                <Icon name="delete" size={18} />
              </button>
            </Show>
          </div>
          <div class="phone-keypad" role="group" aria-label={t("phone.keypad")}>
            <For each={keys}>
              {(k) => (
                <button
                  class="phone-key"
                  type="button"
                  onClick={() => setNumber(number() + k)}
                  data-no-tip
                >
                  {k}
                </button>
              )}
            </For>
          </div>
          <button
            class="phone-dial-btn"
            type="submit"
            disabled={!number().trim()}
            aria-label={t("calls.call")}
            title={t("calls.call")}
          >
            <Icon name="call" size={22} />
            {t("phone.call")}
          </button>
        </form>
        <section class="phone-recents" aria-label={t("phone.callLog")}>
          <div class="phone-pane-head">
            <h3>{t("phone.recent")}</h3>
            <RowButton
              icon="refresh"
              label={t("phone.refresh")}
              onClick={() => void calls.reload()}
            />
          </div>
          <div class="phone-chips" role="group" aria-label={t("phone.filterCalls")}>
            <For
              each={
                [
                  ["all", t("phone.all")],
                  ["missed", t("phone.kind.missed")],
                  ["in", t("phone.kind.in")],
                  ["out", t("phone.kind.out")],
                ] as const
              }
            >
              {([k, label]) => (
                <button
                  type="button"
                  class="phone-chip"
                  classList={{ on: kind() === k }}
                  aria-pressed={kind() === k}
                  onClick={() => setKind(k)}
                >
                  {label}
                </button>
              )}
            </For>
          </div>
          <Problem text={calls.problem()} onRetry={() => void calls.reload()} />
          <Asking
            node={props.node}
            show={
              !calls.problem() && calls.loading() && calls.items().length === 0
            }
          />
          <Show
            when={!calls.problem() && !calls.loading() && shown().length === 0}
          >
            <p class="phone-empty">
              <Icon name="history" size={28} />
              {number() || kind() !== "all"
                ? t("phone.noMatch")
                : t("phone.noCalls")}
            </p>
          </Show>
          <ul class="phone-list" aria-busy={calls.loading()}>
            <For each={shown()}>
              {(c) => (
                <li>
                  <div
                    class="phone-row phone-row-split"
                    classList={{
                      missed: c.kind === "missed" || c.kind === "rejected",
                    }}
                  >
                    <button
                      type="button"
                      class="phone-row-use"
                      title={t("phone.useNumber")}
                      disabled={!c.number}
                      onClick={() => c.number && setNumber(c.number)}
                    >
                      <span class="phone-kind" aria-hidden="true">
                        <Icon name={CALL_ICON[c.kind] ?? "phone"} size={16} />
                      </span>
                      <span class="phone-row-main">
                        <span class="phone-row-name">
                          {c.name || c.number || t("phone.unknown")}
                        </span>
                        <span class="phone-row-sub">
                          {t(`phone.kind.${c.kind}` as "phone.kind.in") ||
                            c.kind}
                          {c.duration > 0 ? " · " + length(c.duration) : ""}
                        </span>
                      </span>
                      <span class="phone-row-time">{when(c.date)}</span>
                    </button>
                    <span class="phone-row-acts">
                      <Show when={c.number}>
                        <RowButton
                          icon="sms"
                          label={t("phone.textThem", {
                            name: c.name || c.number,
                          })}
                          onClick={() =>
                            textNumber(props.node, c.number, c.name)
                          }
                        />
                        <RowButton
                          icon="call"
                          tone="call"
                          label={t("phone.callThem", {
                            name: c.name || c.number,
                          })}
                          onClick={() => void callNumber(props.node, c.number)}
                        />
                      </Show>
                    </span>
                  </div>
                </li>
              )}
            </For>
          </ul>
          <Show when={calls.next() !== null && !number()}>
            <button
              class="btn btn-ghost btn-sm"
              type="button"
              onClick={() => void calls.more()}
              disabled={calls.loading()}
            >
              {t("phone.more")}
            </button>
          </Show>
        </section>
      </div>
    </article>
  );
}

type Thread = {
  thread: string;
  address: string;
  name?: string;
  snippet: string;
  date: number;
  sent: boolean;
  unread: number;
};
type Sms = {
  id: string;
  address: string;
  body: string;
  date: number;
  sent: boolean;
  failed?: boolean;
  pending?: boolean;
};

/** Digits only, the last ten: to tell whether two numbers are one person's. */
const sameNumber = (n: string) => n.replace(/[^\d+]/g, "").slice(-10);

/** How many texts a message makes: 160 letters in one, 70 if it has
 *  letters outside the basic set (Hindi, emoji ...); parts hold a little less. */
function smsParts(text: string): number {
  const chars = [...text].length;
  if (!chars) return 0;
  // eslint-disable-next-line no-control-regex
  const basic = /^[\x00-\x7f£¥èéùìòÇØøÅåΔ_ΦΓΛΩΠΨΣΘΞÆæßÉ¡ÄÖÑÜ§¿äöñüà]*$/.test(
    text,
  );
  const [one, many] = basic ? [160, 153] : [70, 67];
  return chars <= one ? 1 : Math.ceil(chars / many);
}
/** Same as the core's longest text (characters). */
const MAX_SMS = 2000;

/** A text just sent from here, shown until the phone files it. */
type Local = { address: string; body: string; at: number };

/** Messages: conversations, one open with its texts and a reply box; a new
 *  text to any number. */
export function PhoneSmsTile(props: { node: string }) {
  const threads = usePhoneList<Thread>(
    () => props.node,
    "sms_threads",
    () => ({}),
  );
  const [open, setOpen] = createSignal<{
    thread?: string;
    address: string;
    name?: string;
  }>();
  const messages = usePhoneList<Sms>(
    () => props.node,
    "sms_thread",
    () => (open()?.thread ? { thread: open()!.thread } : null),
    THREAD_REFRESH_MS,
  );
  // A draft per conversation: it doesn't follow you into another chat. A
  // number is matched by its digits (its format changes once filed); a
  // sender's name stays whole.
  const [drafts, setDrafts] = createSignal<Record<string, string>>({});
  const draftKey = () => {
    const a = open()?.address ?? "";
    return `${props.node}|${/[a-z]/i.test(a) ? a : sameNumber(a)}`;
  };
  const body = () => drafts()[draftKey()] ?? "";
  const setBody = (text: string, key = draftKey()) => setDrafts((d) => ({ ...d, [key]: text }));
  const [to, setTo] = createSignal("");
  const [sending, setSending] = createSignal(false);
  const [local, setLocal] = createSignal<Local[]>([]);
  // "Text" from elsewhere on the page: that number, its conversation if
  // there is one.
  createEffect(() => {
    const want = textTo();
    if (!want || want.node !== props.node) return;
    setTextTo(undefined);
    const found = threads
      .items()
      .find((x) => sameNumber(x.address) === sameNumber(want.number));
    setOpen(
      found
        ? { thread: found.thread, address: found.address, name: found.name }
        : { address: want.number, name: want.name },
    );
    setTo(want.number);
  });
  // Texts sent from here that the phone hasn't listed yet, for the open chat.
  const pendingHere = () => {
    const o = open();
    if (!o?.address) return [];
    const seen = messages.items();
    return local().filter(
      (l) =>
        sameNumber(l.address) === sameNumber(o.address) &&
        !seen.some((m) => m.sent && m.body === l.body && m.date >= l.at - 120_000),
    );
  };
  const reloadSoon = () => {
    // The phone files the text a moment after it takes it: look again a few times.
    for (const ms of [1500, 5000, 15000]) {
      setTimeout(() => {
        void threads.reload();
        void messages.reload();
      }, ms);
    }
    // Then stop showing it as waiting.
    setTimeout(
      () => setLocal(local().filter((l) => Date.now() - l.at < 30_000)),
      31_000,
    );
  };
  const send = async (e: Event) => {
    e.preventDefault();
    const target = (open()?.address || to()).trim();
    const text = body().trim();
    if (!target || !text || sending()) return;
    if ([...text].length > MAX_SMS) return;
    setSending(true);
    // Clear at once (typing goes on); put it back if it didn't go, into
    // the conversation it was written in.
    const key = draftKey();
    setBody("", key);
    const mine: Local = { address: target, body: text, at: Date.now() };
    try {
      await ask(props.node, "sms_send", { to: target, body: text });
      setLocal([...local(), mine]);
      toast(t("phone.sentBy", { name: peerName(props.node) }), "ok");
      // A new number: the box becomes its header, and its chat is found once filed.
      if (!open()?.address) setOpen({ address: target });
      reloadSoon();
    } catch (err) {
      if (!drafts()[key]) setBody(text, key);
      const unsure = err instanceof PhoneError && err.code === "no_answer";
      toast(
        unsure
          ? t("phone.sendUnsure")
          : err instanceof Error
            ? err.message
            : String(err),
        "error",
      );
      if (unsure) reloadSoon();
    } finally {
      setSending(false);
    }
  };
  // A new conversation's thread shows up once the text is filed.
  createEffect(() => {
    const o = open();
    if (!o || o.thread || !o.address) return;
    const found = threads
      .items()
      .find((x) => sameNumber(x.address) === sameNumber(o.address));
    if (found)
      setOpen({
        thread: found.thread,
        address: found.address,
        name: found.name,
      });
  });
  // Show the newest text: at the bottom when a chat opens or a text comes,
  // unless the reader scrolled up; older ones added on top keep the view.
  let bubbles: HTMLOListElement | undefined;
  let stick = true;
  let anchor: { h: number; top: number } | undefined;
  createEffect(
    on(
      () => open()?.thread ?? open()?.address,
      () => {
        stick = true;
      },
    ),
  );
  createEffect(() => {
    messages.items();
    pendingHere();
    requestAnimationFrame(() => {
      if (!bubbles) return;
      if (anchor) {
        bubbles.scrollTop = anchor.top + (bubbles.scrollHeight - anchor.h);
        anchor = undefined;
      } else if (stick) bubbles.scrollTop = bubbles.scrollHeight;
    });
  });
  const earlier = () => {
    if (bubbles) {
      anchor = { h: bubbles.scrollHeight, top: bubbles.scrollTop };
      stick = false;
    }
    void messages.more();
  };
  const who = (x: { name?: string; address: string }) => x.name || x.address;
  const parts = () => smsParts(body());
  const over = () => [...body()].length - MAX_SMS;
  return (
    <article class="tile tile-wide">
      <h2>{t("phone.sms.title")}</h2>
      <div class="phone-sms">
        <div class="phone-sms-list">
          <div class="phone-pane-head">
            <h3>{t("phone.conversations")}</h3>
            <RowButton
              icon="refresh"
              label={t("phone.refresh")}
              onClick={() => void threads.reload()}
            />
            <button
              class="btn btn-soft btn-sm"
              type="button"
              onClick={() => {
                setOpen({ address: "" });
                setTo("");
              }}
            >
              <Icon name="plus" size={14} />
              {t("phone.newText")}
            </button>
          </div>
          <Problem
            text={threads.problem()}
            onRetry={() => void threads.reload()}
          />
          <Asking
            node={props.node}
            show={
              !threads.problem() &&
              threads.loading() &&
              threads.items().length === 0
            }
          />
          <Show
            when={
              !threads.problem() &&
              !threads.loading() &&
              threads.items().length === 0
            }
          >
            <p class="phone-empty">
              <Icon name="sms" size={28} />
              {t("phone.noTexts")}
            </p>
          </Show>
          <ul
            class="phone-list"
            aria-label={t("phone.conversations")}
            aria-busy={threads.loading()}
          >
            <For each={threads.items()}>
              {(x) => (
                <li>
                  <button
                    type="button"
                    class="phone-row"
                    classList={{
                      active: open()?.thread === x.thread,
                      unread: x.unread > 0,
                    }}
                    onClick={() =>
                      setOpen({
                        thread: x.thread,
                        address: x.address,
                        name: x.name,
                      })
                    }
                  >
                    <Avatar name={x.name} />
                    <span class="phone-row-main">
                      <span class="phone-row-name">{who(x)}</span>
                      <span class="phone-row-sub">
                        {(x.sent ? t("phone.you") + " " : "") + x.snippet}
                      </span>
                    </span>
                    <span class="phone-row-side">
                      <span class="phone-row-time">{when(x.date)}</span>
                      <Show when={x.unread > 0}>
                        <span
                          class="badge"
                          aria-label={t("phone.unread", {
                            count: String(x.unread),
                          })}
                        >
                          {x.unread}
                        </span>
                      </Show>
                    </span>
                  </button>
                </li>
              )}
            </For>
          </ul>
          <Show when={threads.next() !== null}>
            <button
              class="btn btn-ghost btn-sm"
              type="button"
              onClick={() => void threads.more()}
              disabled={threads.loading()}
            >
              {t("phone.more")}
            </button>
          </Show>
        </div>
        <div class="phone-sms-thread">
          <Show
            when={open()}
            fallback={
              <div class="phone-empty">
                <Icon name="sms" size={36} />
                <strong>{t("phone.pickConversationTitle")}</strong>
                <span>{t("phone.pickConversation")}</span>
              </div>
            }
          >
            {(o) => (
              <>
                <div class="row phone-thread-head">
                  <button
                    type="button"
                    class="btn btn-ghost btn-icon phone-thread-back"
                    aria-label={t("topbar.back")}
                    title={t("topbar.back")}
                    onClick={() => setOpen(undefined)}
                  >
                    <Icon name="arrow-left" size={18} />
                  </button>
                  <Show
                    when={o().address}
                    fallback={
                      <input
                        class="grow"
                        type="tel"
                        inputmode="tel"
                        aria-label={t("phone.to")}
                        placeholder={t("phone.to")}
                        value={to()}
                        onInput={(e) => setTo(e.currentTarget.value)}
                      />
                    }
                  >
                    <Avatar name={o().name} />
                    <strong class="grow">{who(o())}</strong>
                    <RowButton
                      icon="call"
                      tone="call"
                      label={t("phone.callThem", { name: who(o()) })}
                      onClick={() => void callNumber(props.node, o().address)}
                    />
                  </Show>
                </div>
                <Problem
                  text={o().thread ? messages.problem() : undefined}
                  onRetry={() => void messages.reload()}
                />
                <ol
                  class="phone-bubbles"
                  ref={bubbles}
                  aria-busy={messages.loading()}
                  aria-label={t("phone.messagesWith", {
                    name: who(o()) || t("phone.newText"),
                  })}
                  onScroll={(e) => {
                    const b = e.currentTarget;
                    stick = b.scrollHeight - b.scrollTop - b.clientHeight < 40;
                  }}
                >
                  <Show when={messages.next() !== null}>
                    <li class="phone-earlier">
                      <button
                        class="btn btn-ghost btn-sm"
                        type="button"
                        onClick={earlier}
                        disabled={messages.loading()}
                      >
                        <Icon name="history" size={14} />
                        {t("phone.earlier")}
                      </button>
                    </li>
                  </Show>
                  <Show
                    when={
                      o().thread &&
                      messages.loading() &&
                      messages.items().length === 0
                    }
                  >
                    <li class="phone-empty">
                      <Asking node={props.node} show />
                    </li>
                  </Show>
                  <For each={[...messages.items()].reverse()}>
                    {(m) => (
                      <li
                        class="phone-bubble"
                        classList={{ mine: m.sent, failed: !!m.failed }}
                      >
                        <span class="phone-bubble-text">{m.body}</span>
                        <span class="phone-bubble-time">
                          {m.failed
                            ? t("phone.failed")
                            : m.pending
                              ? t("phone.sending")
                              : when(m.date)}
                        </span>
                      </li>
                    )}
                  </For>
                  <For each={pendingHere()}>
                    {(l) => (
                      <li class="phone-bubble mine">
                        <span class="phone-bubble-text">{l.body}</span>
                        <span class="phone-bubble-time">
                          {t("phone.sending")}
                        </span>
                      </li>
                    )}
                  </For>
                </ol>
                <form class="composer" onSubmit={send}>
                  <div class="phone-compose-box">
                    <textarea
                      rows={2}
                      aria-label={t("phone.message")}
                      placeholder={t("phone.message")}
                      value={body()}
                      onInput={(e) => setBody(e.currentTarget.value)}
                      onKeyDown={(e) => {
                        // An input method (Hindi, Tamil, Chinese ...) uses
                        // Enter to pick a word: that isn't "send".
                        if (e.isComposing || e.keyCode === 229) return;
                        if (e.key === "Enter" && !e.shiftKey) {
                          e.preventDefault();
                          void send(e);
                        }
                      }}
                    />
                    <span class="phone-compose-hint muted small">
                      {over() > 0
                        ? t("phone.tooLong", { count: String(over()) })
                        : parts() > 1
                          ? t("phone.textCount", { count: String(parts()) })
                          : t("phone.sendHint")}
                    </span>
                  </div>
                  <button
                    class="btn btn-primary"
                    type="submit"
                    disabled={
                      !body().trim() ||
                      sending() ||
                      over() > 0 ||
                      !(o().address || to().trim())
                    }
                  >
                    <Icon name="send" size={16} />
                    {t("phone.send")}
                  </button>
                </form>
              </>
            )}
          </Show>
        </div>
      </div>
    </article>
  );
}

type Call = {
  id: string;
  number: string;
  name?: string;
  kind: string;
  date: number;
  duration: number;
};

const CALL_ICON: Record<string, IconName> = {
  in: "phone-incoming",
  out: "phone-outgoing",
  missed: "phone-missed",
  rejected: "phone-missed",
  blocked: "phone-off",
};

type Contact = {
  id: string;
  name: string;
  starred: boolean;
  numbers: { number: string; label: string }[];
};

/** Contacts: search by name or number; Call or Text any of their numbers. */
export function PhoneContactsTile(props: { node: string }) {
  const [query, setQuery] = createSignal("");
  const [search, setSearch] = createSignal("");
  let timer: ReturnType<typeof setTimeout> | undefined;
  onCleanup(() => clearTimeout(timer));
  const people = usePhoneList<Contact>(
    () => props.node,
    "contacts",
    () => ({ query: search() }),
    5 * 60_000,
  );
  // Starred people first (the phone lists them by name).
  const sorted = () => {
    const all = people.items();
    return [...all.filter((c) => c.starred), ...all.filter((c) => !c.starred)];
  };
  /** A contact as plain text: the name, then each number (with its label). */
  const asText = (c: Contact) =>
    [c.name, ...c.numbers.map((n) => (n.label ? `${n.label}: ${n.number}` : n.number))].join("\n");
  const copy = (text: string, what: string) =>
    copyText(text).then(
      () => toast(t("phone.copied", { what }), "ok"),
      (e) => toast(friendlyError(e), "error"),
    );
  /** Share: copy it here, or send it to another of your devices as a
   *  message (the phone it came from isn't listed). */
  const shareItems = (c: Contact): MenuItem[] => [
    { label: t("phone.copyContact"), icon: "copy", onSelect: () => void copy(asText(c), c.name) },
    ...state.peers
      .filter((p) => p.node_id !== props.node)
      .map((p, i) => ({
        label: t("phone.sendContactTo", { name: peerName(p.node_id) }),
        icon: "send" as IconName,
        divider: i === 0,
        onSelect: () =>
          void sendMessage(p.node_id, asText(c)).then(
            () => toast(t("phone.contactSent", { who: c.name, name: peerName(p.node_id) }), "ok"),
            (e) => toast(friendlyError(e), "error"),
          ),
      })),
  ];
  const row = (c: Contact): JSX.Element => (
    <li class="phone-contact">
      <Avatar name={c.name} />
      <span class="phone-row-main">
        <span class="phone-row-name phone-contact-head">
          <span class="grow">
            {c.name}
            <Show when={c.starred}>
              <Icon name="star" size={12} class="phone-star" />
            </Show>
          </span>
          <MenuButton label={t("phone.shareContact", { name: c.name })} items={shareItems(c)} triggerClass="btn btn-ghost btn-icon phone-act">
            <Icon name="share" size={16} />
          </MenuButton>
        </span>
        <For each={c.numbers}>
          {(n) => (
            <span class="phone-number">
              <span class="phone-row-sub grow">
                {n.label ? n.label + " · " : ""}
                {n.number}
              </span>
              <RowButton
                icon="copy"
                label={t("phone.copyNumber", { number: n.number })}
                onClick={() => void copy(n.number, n.number)}
              />
              <RowButton
                icon="sms"
                label={
                  c.numbers.length > 1
                    ? t("phone.textThemAt", { name: c.name, label: n.label || n.number })
                    : t("phone.textThem", { name: c.name })
                }
                onClick={() => textNumber(props.node, n.number, c.name)}
              />
              <RowButton
                icon="call"
                tone="call"
                label={
                  c.numbers.length > 1
                    ? t("phone.callThemAt", { name: c.name, label: n.label || n.number })
                    : t("phone.callThem", { name: c.name })
                }
                onClick={() => void callNumber(props.node, n.number)}
              />
            </span>
          )}
        </For>
      </span>
    </li>
  );
  return (
    <article class="tile tile-wide">
      <h2>{t("phone.contacts.title")}</h2>
      <div class="stack phone-contacts">
        <input
          type="search"
          aria-label={t("phone.searchContacts")}
          placeholder={t("phone.searchContacts")}
          value={query()}
          onInput={(e) => {
            setQuery(e.currentTarget.value);
            clearTimeout(timer);
            timer = setTimeout(() => setSearch(query().trim()), 300);
          }}
        />
        <Problem text={people.problem()} onRetry={() => void people.reload()} />
        <Asking
          node={props.node}
          show={!people.problem() && people.loading() && people.items().length === 0}
        />
        <Show
          when={
            !people.problem() &&
            !people.loading() &&
            people.items().length === 0
          }
        >
          <p class="phone-empty">
            <Icon name="contact" size={28} />
            {search() ? t("phone.noMatch") : t("phone.noContacts")}
          </p>
        </Show>
        <ul class="phone-list" aria-label={t("phone.contacts")} aria-busy={people.loading()}>
          <For each={sorted()}>{row}</For>
        </ul>
        <Show when={people.next() !== null}>
          <button
            class="btn btn-ghost btn-sm"
            type="button"
            onClick={() => void people.more()}
            disabled={people.loading()}
          >
            {t("phone.more")}
          </button>
        </Show>
      </div>
    </article>
  );
}
