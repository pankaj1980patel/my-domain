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
import { peerName, runAction, state } from "../../lib/core";
import { callDo, callStatus, refreshCalls, watchCalls } from "../../lib/calls";
import { t } from "../../i18n";

/** How long to wait for the phone before saying it didn't answer. */
const ANSWER_WAIT_MS = 20_000;
/** Lists on screen are asked for again this often. */
const REFRESH_MS = 30_000;
/** An open conversation, more often. */
const THREAD_REFRESH_MS = 8_000;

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
let listening: Promise<unknown> | undefined;
function listenOnce() {
  listening ??= listen<Answer>("phone-data", (e) => {
    const done = waiting.get(e.payload.req);
    if (!done) return;
    waiting.delete(e.payload.req);
    done(e.payload);
  });
  return listening;
}

/** Ask phone `node` for `what`; the answer, or a sentence why there's none. */
async function ask(
  node: string,
  what: string,
  args: object,
): Promise<{ items: unknown[]; next: number | null }> {
  await listenOnce();
  const r = await commands.phoneDataGet(node, what, JSON.stringify(args));
  if (r.status === "error") throw new Error(friendlyError(r.error));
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
  if (!a) throw new Error(t("phone.noAnswer", { name }));
  if (a.error === "not_allowed")
    throw new Error(t("phone.notAllowed", { name }));
  if (a.error === "no_access") throw new Error(t("phone.noAccess", { name }));
  if (a.error) throw new Error(a.error);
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
  const load = async (more = false) => {
    const a = args();
    if (!a) return;
    const mine = ++gen;
    setLoading(true);
    try {
      const offset = more ? (next() ?? 0) : 0;
      // A refresh asks for as many as are shown (pages already added stay).
      const limit = more ? 50 : Math.max(50, Math.min(200, items().length));
      const r = await ask(node(), what, { ...a, offset, limit });
      if (mine !== gen) return;
      setItems(more ? [...items(), ...(r.items as T[])] : (r.items as T[]));
      setNext(r.next);
      setProblem(undefined);
    } catch (e) {
      if (mine === gen) setProblem(e instanceof Error ? e.message : String(e));
    } finally {
      if (mine === gen) setLoading(false);
    }
  };
  createEffect(
    on([node, args], () => {
      setItems([]);
      setNext(null);
      void load();
    }),
  );
  const timer = setInterval(() => {
    if (!document.hidden && !loading()) void load();
  }, every);
  onCleanup(() => clearInterval(timer));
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
  const nice = (n: string) => n.trim().toLowerCase();
  return (
    !!s?.enabled &&
    !!s.connected &&
    (!s.device_name || nice(s.device_name) === nice(peerName(node)))
  );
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
  window.dispatchEvent(
    new CustomEvent("md-device-tile", {
      detail: { node, tab: "phone", tile: "phone-sms" },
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
  const shown = () => {
    const q = number().trim();
    if (!q) return calls.items();
    const d = digits(q);
    return calls
      .items()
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
            <Icon name="call" size={24} />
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
          <Problem text={calls.problem()} onRetry={() => void calls.reload()} />
          <Show
            when={!calls.problem() && !calls.loading() && shown().length === 0}
          >
            <p class="phone-empty">
              <Icon name="history" size={28} />
              {number() ? t("phone.noMatch") : t("phone.noCalls")}
            </p>
          </Show>
          <ul class="phone-list">
            <For each={shown()}>
              {(c) => (
                <li>
                  <div
                    class="phone-row"
                    role="button"
                    tabIndex={0}
                    classList={{
                      missed: c.kind === "missed" || c.kind === "rejected",
                    }}
                    title={t("phone.useNumber")}
                    onClick={() => c.number && setNumber(c.number)}
                    onKeyDown={(e) => {
                      if (e.key === "Enter" && c.number) setNumber(c.number);
                    }}
                  >
                    <span class="phone-kind" aria-hidden="true">
                      <Icon name={CALL_ICON[c.kind] ?? "phone"} size={16} />
                    </span>
                    <span class="phone-row-main">
                      <span class="phone-row-name">
                        {c.name || c.number || t("phone.unknown")}
                      </span>
                      <span class="phone-row-sub">
                        {t(`phone.kind.${c.kind}` as "phone.kind.in") || c.kind}
                        {c.duration > 0 ? " · " + length(c.duration) : ""}
                      </span>
                    </span>
                    <span class="phone-row-time">{when(c.date)}</span>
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
  const [body, setBody] = createSignal("");
  const [to, setTo] = createSignal("");
  const [sending, setSending] = createSignal(false);
  // "Text" from elsewhere on the page: that number, its conversation if
  // there is one.
  createEffect(() => {
    const want = textTo();
    if (!want || want.node !== props.node) return;
    setTextTo(undefined);
    const norm = (n: string) => n.replace(/[^\d+]/g, "").slice(-10);
    const found = threads
      .items()
      .find((x) => norm(x.address) === norm(want.number));
    setOpen(
      found
        ? { thread: found.thread, address: found.address, name: found.name }
        : { address: want.number, name: want.name },
    );
    setTo(want.number);
  });
  const send = async (e: Event) => {
    e.preventDefault();
    const target = open()?.address ?? to();
    const text = body().trim();
    if (!target.trim() || !text || sending()) return;
    setSending(true);
    try {
      await ask(props.node, "sms_send", { to: target.trim(), body: text });
      setBody("");
      toast(t("phone.sent"), "ok");
      // The phone files it a moment later.
      setTimeout(() => {
        void threads.reload();
        void messages.reload();
      }, 1500);
    } catch (err) {
      toast(err instanceof Error ? err.message : String(err), "error");
    } finally {
      setSending(false);
    }
  };
  // A new conversation's thread shows up once the text is filed.
  createEffect(() => {
    const o = open();
    if (!o || o.thread) return;
    const norm = (n: string) => n.replace(/[^\d+]/g, "").slice(-10);
    const found = threads
      .items()
      .find((x) => norm(x.address) === norm(o.address));
    if (found)
      setOpen({
        thread: found.thread,
        address: found.address,
        name: found.name,
      });
  });
  const who = (x: { name?: string; address: string }) => x.name || x.address;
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
          <ul class="phone-list" aria-label={t("phone.conversations")}>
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
                  aria-label={t("phone.messagesWith", {
                    name: who(o()) || t("phone.newText"),
                  })}
                >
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
                </ol>
                <form class="composer" onSubmit={send}>
                  <textarea
                    rows={2}
                    aria-label={t("phone.message")}
                    placeholder={t("phone.message")}
                    value={body()}
                    onInput={(e) => setBody(e.currentTarget.value)}
                    onKeyDown={(e) => {
                      if (e.key === "Enter" && !e.shiftKey) {
                        e.preventDefault();
                        void send(e);
                      }
                    }}
                  />
                  <button
                    class="btn btn-primary"
                    type="submit"
                    disabled={
                      !body().trim() ||
                      sending() ||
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
  const row = (c: Contact): JSX.Element => (
    <li class="phone-contact">
      <Avatar name={c.name} />
      <span class="phone-row-main">
        <span class="phone-row-name">
          {c.name}
          <Show when={c.starred}>
            <Icon name="star" size={12} class="phone-star" />
          </Show>
        </span>
        <For each={c.numbers}>
          {(n) => (
            <span class="phone-number">
              <span class="phone-row-sub grow">
                {n.label ? n.label + " · " : ""}
                {n.number}
              </span>
              <RowButton
                icon="sms"
                label={t("phone.textThem", { name: c.name })}
                onClick={() => textNumber(props.node, n.number, c.name)}
              />
              <RowButton
                icon="call"
                tone="call"
                label={t("phone.callThem", { name: c.name })}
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
        <ul class="phone-list" aria-label={t("phone.contacts")}>
          <For each={people.items()}>{row}</For>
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
