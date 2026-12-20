// One device's scheduled actions: the list (time, days, on/off, run now,
// delete) and the form that adds one. The schedules live and run in Rust
// (`schedule.rs`). Used by a device's Schedules tile and, for this computer,
// by Settings; each passes the presets it offers and the actions the device
// lists, and only those presets are offered.

import { createSignal, For, onCleanup, onMount, Show } from "solid-js";
import { commands, type Schedule_Serialize as Schedule } from "../bindings";
import { unwrap } from "../lib/core";
import { friendlyError } from "../lib/words";
import { offeredPresets, type Preset } from "../lib/presets";
import { Gate, toast } from "./ui";
import { t, type Key } from "../i18n";
import { Icon } from "./Icon";

/** 1 = Monday … 7 = Sunday, as the schedule stores them. */
const DAYS: [number, Key][] = [
  [1, "schedule.day.mon"],
  [2, "schedule.day.tue"],
  [3, "schedule.day.wed"],
  [4, "schedule.day.thu"],
  [5, "schedule.day.fri"],
  [6, "schedule.day.sat"],
  [7, "schedule.day.sun"],
];

/** How often the list is read again (a one-off turns itself off after running). */
const REFRESH_MS = 60_000;

const capital = (s: string) => s.charAt(0).toUpperCase() + s.slice(1);

export function ScheduleList(props: {
  node: string;
  /** The device, mid-sentence ("Pixel 8", "this computer"). */
  name: string;
  presets: Preset[];
  /** What the device lists in its status; unknown while not connected. */
  actions: string[] | undefined;
  /** Shown while `actions` isn't known. */
  unknownHint?: string;
}) {
  const [list, setList] = createSignal<Schedule[]>([]);
  const [preset, setPreset] = createSignal("");
  const [time, setTime] = createSignal("08:00");
  const [days, setDays] = createSignal<number[]>([1, 2, 3, 4, 5]);
  const [busy, setBusy] = createSignal(false);
  const offered = (action: string) =>
    !!props.presets.find((p) => p.action === action)?.always || !!props.actions?.includes(action);
  const presets = () => offeredPresets(props.presets, props.actions);
  const chosen = () => presets().find((p) => p.id === preset()) ?? presets()[0];
  const mine = () => list().filter((s) => s.node === props.node);

  const load = () => commands.listSchedules().then(setList, () => {});
  onMount(() => {
    load();
    const timer = setInterval(load, REFRESH_MS);
    onCleanup(() => clearInterval(timer));
  });

  const replace = (s: Schedule) => setList((l) => l.map((x) => (x.id === s.id ? s : x)));
  // The row may be a minute old (a one-off turns itself off after it runs):
  // read it again so only the field changed is sent.
  const change = async (s: Schedule, patch: Partial<Schedule>) => {
    try {
      const fresh = (await commands.listSchedules().catch(() => list())).find((x) => x.id === s.id) ?? s;
      replace(await unwrap(commands.updateSchedule({ ...fresh, ...patch })));
    } catch (e) {
      toast(friendlyError(e), "error");
      load();
    }
  };

  const add = async (e: Event) => {
    e.preventDefault();
    const p = chosen();
    if (!p || !time()) return;
    setBusy(true);
    try {
      const s = await unwrap(
        commands.addSchedule({
          node: props.node,
          action: p.action,
          args: JSON.stringify(p.args),
          label: t(p.label),
          time: time(),
          days: days(),
          enabled: true,
        }),
      );
      setList((l) => [...l, s]);
      toast(t("schedule.added", { name: props.name, time: s.time }), "ok");
    } catch (err) {
      toast(friendlyError(err), "error");
    } finally {
      setBusy(false);
    }
  };

  // Deleted at once, with Undo in the toast (it's added back as it was).
  const remove = (s: Schedule) =>
    commands.deleteSchedule(s.id).then(() => {
      setList((l) => l.filter((x) => x.id !== s.id));
      toast(t("schedule.deleted"), "info", {
        label: t("readLater.undo"),
        run: () =>
          unwrap(
            commands.addSchedule({ node: s.node, action: s.action, args: s.args, label: s.label, time: s.time, days: s.days, enabled: s.enabled }),
          ).then(
            (n) => setList((l) => [...l, n]),
            (e) => toast(friendlyError(e), "error"),
          ),
      });
    });

  // "Today 08:00", "Yesterday 08:00" or "2026-12-18 08:00".
  const ranAt = (iso: string) => {
    const [d, tm = ""] = iso.split("T");
    const day = (n: number) => {
      const x = new Date(Date.now() - n * 86_400_000);
      return `${x.getFullYear()}-${String(x.getMonth() + 1).padStart(2, "0")}-${String(x.getDate()).padStart(2, "0")}`;
    };
    const label = d === day(0) ? t("schedule.today") : d === day(1) ? t("schedule.yesterday") : d;
    return `${label} ${tm.slice(0, 5)}`.trim();
  };

  const runNow = (s: Schedule) =>
    unwrap(commands.runScheduleNow(s.id)).then(
      (via) =>
        toast(via === "queued" ? t("schedule.queued", { name: props.name }) : t("schedule.ran", { what: s.label }), "ok"),
      (e) => toast(friendlyError(e), "error"),
    );

  const flip = (list: number[], d: number) => (list.includes(d) ? list.filter((x) => x !== d) : [...list, d].sort());

  return (
    <>
      <Show when={mine().length} fallback={<p class="muted small">{t("schedule.empty")}</p>}>
        <ul class="schedule-list">
          <For each={mine()}>
            {(s) => {
              // The device stopped listing it (or its status isn't known yet).
              const off = () => (offered(s.action) ? undefined : capital(t("schedule.notOffered", { name: props.name })));
              return (
                <li class="schedule-row" classList={{ "schedule-off": !s.enabled }}>
                  <Icon name="clock" size={18} class="ctl-icon" />
                  <div class="schedule-main">
                    <strong>{s.label || s.action}</strong>
                    <DayChips days={s.days} onToggle={(d) => change(s, { days: flip(s.days, d) })} />
                    <Show when={!s.days.length || s.last_run}>
                      <span class="ctl-hint">
                        {[
                          s.days.length ? "" : t("schedule.once"),
                          s.last_run ? t("schedule.lastRun", { when: ranAt(s.last_run) }) : "",
                        ]
                          .filter(Boolean)
                          .join(" · ")}
                      </span>
                    </Show>
                  </div>
                  <div class="schedule-ctrl">
                    <input
                      type="time"
                      class="schedule-time"
                      value={s.time}
                      aria-label={t("schedule.timeLabel")}
                      onChange={(e) => e.currentTarget.value && change(s, { time: e.currentTarget.value })}
                    />
                    <Gate reason={off()}>
                      <button
                        class="btn btn-ghost btn-sm btn-icon"
                        disabled={!!off()}
                        aria-label={t("schedule.runNow")}
                        title={t("schedule.runNow")}
                        onClick={() => runNow(s)}
                      >
                        <Icon name="play" />
                      </button>
                    </Gate>
                    <button
                      class="btn btn-ghost btn-sm btn-icon"
                      aria-label={t("schedule.delete")}
                      title={t("schedule.delete")}
                      onClick={() => remove(s)}
                    >
                      <Icon name="remove" />
                    </button>
                    <input
                      type="checkbox"
                      role="switch"
                      checked={s.enabled}
                      aria-label={t("schedule.enabledLabel", { what: s.label })}
                      onChange={(e) => change(s, { enabled: e.currentTarget.checked })}
                    />
                  </div>
                </li>
              );
            }}
          </For>
        </ul>
      </Show>
      <form class="stack schedule-new" onSubmit={add}>
        <span class="small">{t("schedule.new")}</span>
        <div class="row">
          <select
            class="schedule-select grow"
            aria-label={t("schedule.actionLabel")}
            onChange={(e) => setPreset(e.currentTarget.value)}
          >
            <For each={presets()}>
              {(p) => (
                <option value={p.id} selected={p.id === chosen()?.id}>
                  {t(p.label)}
                </option>
              )}
            </For>
          </select>
          <input
            type="time"
            class="schedule-time"
            value={time()}
            aria-label={t("schedule.timeLabel")}
            onInput={(e) => setTime(e.currentTarget.value)}
          />
        </div>
        <DayChips days={days()} onToggle={(d) => setDays((l) => flip(l, d))} />
        <p class="muted small">{days().length ? t("schedule.repeatHint") : t("schedule.onceHint")}</p>
        <Show when={!props.actions && props.unknownHint}>
          <p class="muted small">{props.unknownHint}</p>
        </Show>
        <Gate reason={time() ? undefined : t("schedule.pickTime")}>
          <button class="btn btn-primary" type="submit" disabled={busy() || !time() || !chosen()}>
            <Icon name="plus" />
            {t("schedule.add")}
          </button>
        </Gate>
      </form>
    </>
  );
}

function DayChips(props: { days: number[]; onToggle: (day: number) => void }) {
  return (
    <div class="row schedule-days" role="group" aria-label={t("schedule.daysLabel")}>
      <For each={DAYS}>
        {([d, label]) => (
          <button
            type="button"
            class="schedule-day"
            classList={{ "schedule-day-on": props.days.includes(d) }}
            aria-pressed={props.days.includes(d)}
            onClick={() => props.onToggle(d)}
          >
            {t(label)}
          </button>
        )}
      </For>
    </div>
  );
}
