// Timers: countdown timers shared between your devices (`lib/timers.ts`).
// Start one here (a quick length or your own, a label, and which devices
// ring when it ends); every device of yours that has timers shows it
// counting down, and Pause, Resume, +1 min, Cancel and Stop work from any
// of them.

import { Icon } from "../components/Icon";
import { createEffect, createMemo, createSignal, For, onCleanup, Show } from "solid-js";
import { commands } from "../bindings";
import { peerName, state } from "../lib/core";
import {
  addTime,
  clock,
  durationOf,
  hasEnded,
  PRESETS,
  progress,
  remaining,
  setRing,
  sortedTimers,
  startTimer,
  timerAction,
  timers,
  type Timer,
  type TimerAction,
} from "../lib/timers";
import { friendlyError, niceName, clockTime } from "../lib/words";
import { toast } from "../components/ui";
import { t, tn } from "../i18n";
import { ToolTabs, type Tool } from "../components/ToolTabs";

const MINUTE = 60_000;

/** Now, four times a second while a timer is counting down (and the window
 *  is visible); otherwise it holds still. */
function useNow() {
  const [now, setNow] = createSignal(Date.now());
  const counting = createMemo(() => Object.values(timers.byId).some((x) => x.state === "running"));
  createEffect(() => {
    if (!counting()) {
      setNow(Date.now());
      return;
    }
    setNow(Date.now());
    const timer = window.setInterval(() => {
      if (!document.hidden) setNow(Date.now());
    }, 250);
    onCleanup(() => clearInterval(timer));
  });
  return now;
}

/** This computer and your devices that have timers (node ids). */
function useDevices() {
  const [others, setOthers] = createSignal<string[]>([]);
  // Again when a device connects or goes, so it shows in the choices.
  createEffect(() => {
    void state.peers.length;
    commands.timerDevices().then(setOthers, () => {});
  });
  const me = () => state.me?.node_id ?? "";
  return createMemo(() => [me(), ...others().filter((n) => n !== me())].filter(Boolean));
}

/** A device's name here: "This computer" for this one. */
export function deviceName(node: string): string {
  return node === state.me?.node_id ? t("timers.thisComputer") : peerName(node);
}

/** Tick boxes for the devices that ring. */
function RingPicker(props: { devices: string[]; value: string[]; onChange: (v: string[]) => void; label: string }) {
  const toggle = (node: string, on: boolean) =>
    props.onChange(on ? [...props.value.filter((n) => n !== node), node] : props.value.filter((n) => n !== node));
  return (
    <fieldset class="timer-ring">
      <legend class="small muted">{props.label}</legend>
      <For each={props.devices}>
        {(node) => (
          <label class="timer-ring-device">
            <input type="checkbox" checked={props.value.includes(node)} onChange={(e) => toggle(node, e.currentTarget.checked)} />
            {deviceName(node)}
          </label>
        )}
      </For>
    </fieldset>
  );
}

function NewTimer(props: { devices: string[] }) {
  const [label, setLabel] = createSignal("");
  const [h, setH] = createSignal("");
  const [m, setM] = createSignal("5");
  const [s, setS] = createSignal("");
  // Rings here unless you choose otherwise.
  const [ring, setRingOn] = createSignal<string[] | null>(null);
  const ringOn = () => ring() ?? (state.me?.node_id ? [state.me.node_id] : []);
  const [busy, setBusy] = createSignal(false);

  const start = async (ms: number | null) => {
    if (ms == null) return toast(t("timers.badLength"), "error");
    setBusy(true);
    try {
      await startTimer(label(), ms, ringOn());
      setLabel("");
      if (ringOn().length === 0) toast(t("timers.ringsNowhere"));
    } catch (e) {
      toast(friendlyError(e), "error");
    } finally {
      setBusy(false);
    }
  };
  const custom = () => durationOf(h(), m(), s());

  const [showCustom, setShowCustom] = createSignal(false);

  return (
    <section class="tile timer-new" aria-labelledby="timer-new-title">
      <h2 id="timer-new-title">{t("timers.new")}</h2>
      <input
        type="text"
        class="timer-label-input"
        maxLength={60}
        placeholder={t("timers.labelHint")}
        aria-label={t("timers.label")}
        value={label()}
        onInput={(e) => setLabel(e.currentTarget.value)}
      />
      <RingPicker devices={props.devices} value={ringOn()} onChange={setRingOn} label={t("timers.ringOn")} />
      {/* A preset starts at once, so the label and devices come first. */}
      <p class="muted small timer-tap-hint">{t("timers.tapToStart")}</p>
      <div class="timer-presets" role="group" aria-label={t("timers.quick")}>
        <For each={PRESETS}>
          {(mins) => (
            <button class="filter-chip" disabled={busy()} onClick={() => void start(mins * MINUTE)}>
              {mins >= 60 ? t("timers.hoursShort", { n: mins / 60 }) : t("timers.minsShort", { n: mins })}
            </button>
          )}
        </For>
        <button class="filter-chip" aria-pressed={showCustom()} onClick={() => setShowCustom(!showCustom())}>
          <Icon name="edit" size={14} />
          {t("timers.custom")}
        </button>
      </div>
      <Show when={showCustom()}>
        <form
          class="timer-custom"
          onSubmit={(e) => {
            e.preventDefault();
            void start(custom());
          }}
        >
          <label class="field">
            <span>{t("timers.hours")}</span>
            <input type="number" min="0" max="168" inputMode="numeric" value={h()} onInput={(e) => setH(e.currentTarget.value)} />
          </label>
          <label class="field">
            <span>{t("timers.minutes")}</span>
            <input type="number" min="0" max="59" inputMode="numeric" value={m()} onInput={(e) => setM(e.currentTarget.value)} />
          </label>
          <label class="field">
            <span>{t("timers.seconds")}</span>
            <input type="number" min="0" max="59" inputMode="numeric" value={s()} onInput={(e) => setS(e.currentTarget.value)} />
          </label>
          <button class="btn btn-primary" type="submit" disabled={busy() || custom() == null}>
            <Icon name="timers" size={16} />
            {t("timers.start")}
          </button>
        </form>
      </Show>
    </section>
  );
}

/** Delete a timer on every device, with an Undo that starts it again with
 *  what was left (a new timer: the old one is gone). */
function deleteTimer(x: Timer, now: number) {
  const left = remaining(x, now);
  const { label, ring_on } = x;
  timerAction(x.id, "cancel").then(
    () =>
      toast(t("timers.deleted", { name: label || t("timers.untitled") }), "info", left >= 1000
        ? { label: t("readLater.undo"), run: () => void startTimer(label, left, ring_on).catch((e) => toast(friendlyError(e), "error")) }
        : undefined),
    (e) => toast(friendlyError(e), "error"),
  );
}

function TimerCard(props: { timer: Timer; now: number; devices: string[] }) {
  const x = () => props.timer;
  const ended = () => hasEnded(x(), props.now);
  const [editRing, setEditRing] = createSignal(false);
  const act = (a: TimerAction) => () => timerAction(x().id, a).catch((e) => toast(friendlyError(e), "error"));
  const more = () => addTime(x().id, MINUTE).catch((e) => toast(friendlyError(e), "error"));
  const status = () => {
    if (ended()) return t("timers.ended");
    if (x().state === "paused") return t("timers.paused");
    const at = clockTime(x().ends_at ?? 0);
    return t("timers.endsAt", { time: at });
  };
  const ringNames = () =>
    x().ring_on.length ? x().ring_on.map(deviceName).join(", ") : t("timers.nowhere");
  // Devices it rings on that aren't in the list (not linked any more) stay.
  const choices = () => [...props.devices, ...x().ring_on.filter((n) => !props.devices.includes(n))];

  return (
    <li class={`tile timer-card ${ended() ? "timer-ended" : ""} ${x().state === "paused" ? "timer-paused" : ""}`}>
      <div class="timer-line">
        <div class="timer-main">
          <strong class="timer-label">{x().label || t("timers.untitled")}</strong>
          <span class="small muted">
            {status()} · {t("timers.ringsOn", { names: ringNames() })}
            <Show when={x().by_name}> · {t("timers.by", { name: niceName(x().by_name) })}</Show>
          </span>
        </div>
        <button
          class="btn btn-ghost btn-sm btn-icon"
          aria-expanded={editRing()}
          aria-label={t("timers.change")}
          title={t("timers.change")}
          onClick={() => setEditRing(!editRing())}
        >
          <Icon name="edit" size={16} />
        </button>
        <div class="timer-clock" role="timer" aria-live="off" aria-label={t("timers.left", { time: clock(remaining(x(), props.now)) })}>
          {ended() ? "0:00" : clock(remaining(x(), props.now))}
        </div>
        <div class="timer-actions">
          <Show
            when={ended()}
            fallback={
              <Show
                when={x().state === "paused"}
                fallback={
                  <button class="btn btn-soft btn-sm btn-icon" aria-label={t("timers.pause")} title={t("timers.pause")} onClick={act("pause")}>
                    <Icon name="pause" size={16} />
                  </button>
                }
              >
                <button class="btn btn-primary btn-sm btn-icon" aria-label={t("timers.resume")} title={t("timers.resume")} onClick={act("resume")}>
                  <Icon name="play" size={16} />
                </button>
              </Show>
            }
          >
            <button class="btn btn-primary btn-sm" onClick={act("dismiss")}>
              {t("timers.stop")}
            </button>
            <button class="btn btn-soft btn-sm" onClick={act("restart")}>
              {t("timers.restart")}
            </button>
          </Show>
          <button class="btn btn-soft btn-sm" onClick={more}>
            {t("timers.plusMinute")}
          </button>
          <Show when={!ended()}>
            <button
              class="btn btn-ghost btn-sm btn-icon btn-danger-ghost timer-cancel"
              aria-label={t("timers.cancelLabel", { name: x().label || t("timers.untitled") })}
              title={t("timers.cancelLabel", { name: x().label || t("timers.untitled") })}
              onClick={() => deleteTimer(x(), props.now)}
            >
              <Icon name="close" size={16} />
            </button>
          </Show>
        </div>
      </div>
      <div class="timer-bar" aria-hidden="true">
        <span style={{ width: `${Math.round(progress(x(), props.now) * 1000) / 10}%` }} />
      </div>
      <Show when={editRing()}>
        <RingPicker
          devices={choices()}
          value={x().ring_on}
          label={t("timers.ringOn")}
          onChange={(v) => setRing(x().id, v).catch((e) => toast(friendlyError(e), "error"))}
        />
      </Show>
    </li>
  );
}

export default function Timers(props: { onTool?: (tool: Tool) => void }) {
  const now = useNow();
  const devices = useDevices();
  const list = createMemo(() => sortedTimers());
  const running = () => list().filter((x) => x.state === "running" && !hasEnded(x, now())).length;
  // The big ring: a running one ending soonest, else a paused one.
  const lead = () => {
    const live = list().filter((x) => x.state === "running" || x.state === "paused");
    return live.sort((a, b) => remaining(a, now()) - remaining(b, now()))[0];
  };

  return (
    <section class="page page-fit timers-page">
      <header class="page-head">
        <span class="head-tile" aria-hidden="true">
          <Icon name="timers" size={26} tone="amber" />
        </span>
        <div class="grow">
          <h1>
            {t("timers.title")}
          </h1>
          <p class="muted">{t("timers.subtitle")}</p>
        </div>
        <Show when={running() > 0}>
          <span class="badge">{tn("timers.running", running())}</span>
        </Show>
      </header>
      <ToolTabs selected="timers" onSelect={props.onTool} />
      <div class="timers-body">
        {/* The one that ends soonest, large. */}
        <BigTimer timer={lead()} now={now()} />
        <div class="timers-side">
          <NewTimer devices={devices()} />
          <Show
            when={list().length > 0}
            fallback={
              <Show when={timers.loaded}>
                <p class="muted small">{t("timers.emptyBody")}</p>
              </Show>
            }
          >
            <ul class="timer-list" aria-label={t("timers.title")}>
              <For each={list()}>{(x) => <TimerCard timer={x} now={now()} devices={devices()} />}</For>
            </ul>
          </Show>
        </div>
      </div>
    </section>
  );
}

/** A ring counting down, with its label and Pause / Resume / +1 min /
 *  Cancel; empty ("0:00") when nothing runs. */
function BigTimer(props: { timer: Timer | undefined; now: number }) {
  const r = 96;
  const c = 2 * Math.PI * r;
  const act = (a: TimerAction) => () =>
    props.timer && timerAction(props.timer.id, a).catch((e) => toast(friendlyError(e), "error"));
  const ended = () => (props.timer ? hasEnded(props.timer, props.now) : false);
  const left = () => (props.timer && !ended() ? clock(remaining(props.timer, props.now)) : "0:00");
  const done = () => (props.timer ? progress(props.timer, props.now) : 0);
  return (
    <section class="tile big-timer" aria-label={props.timer?.label || t("timers.title")}>
      <div class="big-ring">
        <svg width="220" height="220" viewBox="0 0 220 220" aria-hidden="true">
          <defs>
            <linearGradient id="big-ring-grad" x1="0" y1="0" x2="1" y2="1">
              <stop offset="0" stop-color="var(--c-cyan)" />
              <stop offset="1" stop-color="var(--c-violet)" />
            </linearGradient>
          </defs>
          <circle cx="110" cy="110" r={r} fill="none" stroke="var(--surface-2)" stroke-width="10" />
          <circle
            cx="110"
            cy="110"
            r={r}
            fill="none"
            stroke="url(#big-ring-grad)"
            stroke-width="10"
            stroke-linecap="round"
            stroke-dasharray={`${c * (1 - done())} ${c}`}
            transform="rotate(-90 110 110)"
          />
        </svg>
        <div class="big-ring-text">
          <span class="muted small">{props.timer?.label || t("timers.title")}</span>
          {/* The card below has the screen-reader timer for the same countdown. */}
          <strong aria-hidden="true">{left()}</strong>
          <Show when={ended()}>
            <span class="small">{t("timers.ended")}</span>
          </Show>
        </div>
      </div>
      <Show when={props.timer} fallback={<p class="muted small">{t("timers.emptyTitle")}</p>}>
        {(x) => (
          <div class="row big-timer-actions">
            <Show
              when={!ended()}
              fallback={
                <>
                  <button class="btn btn-primary btn-sm" onClick={act("dismiss")}>
                    {t("timers.stop")}
                  </button>
                  <button class="btn btn-soft btn-sm" onClick={act("restart")}>
                    {t("timers.restart")}
                  </button>
                </>
              }
            >
              <Show
                when={x().state === "running"}
                fallback={
                  <button class="btn btn-primary btn-sm" onClick={act("resume")}>
                    {t("timers.resume")}
                  </button>
                }
              >
                <button class="btn btn-soft btn-sm" onClick={act("pause")}>
                  {t("timers.pause")}
                </button>
              </Show>
              <button class="btn btn-soft btn-sm" onClick={() => addTime(x().id, MINUTE).catch((e) => toast(friendlyError(e), "error"))}>
                {t("timers.plusMinute")}
              </button>
              <button
                class="btn btn-ghost btn-sm btn-icon btn-danger-ghost timer-cancel"
                aria-label={t("timers.cancelLabel", { name: x().label || t("timers.untitled") })}
                title={t("timers.cancelLabel", { name: x().label || t("timers.untitled") })}
                onClick={() => deleteTimer(x(), props.now)}
              >
                <Icon name="close" size={16} />
              </button>
            </Show>
          </div>
        )}
      </Show>
    </section>
  );
}
