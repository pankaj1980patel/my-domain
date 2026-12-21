// The Overview's actions: pinned ones (your own per device: pin from the
// directory, reorder or unpin in place with Edit) and "All features", every
// thing the device offers by group, each with its state now (ready,
// Permission needed, Disabled, Offline, Locked) and a search that knows the
// words people use ("mirror" finds View screen). A feature opens by how it
// is used (its `interaction`): at once, in a popover / drawer / dialog, or
// in its own workspace (a tab and tile of this page).

import { createEffect, createMemo, createSignal, For, onCleanup, Show } from "solid-js";
import { Portal } from "solid-js/web";
import { Icon } from "../../components/Icon";
import { toast } from "../../components/ui";
import { openPanel } from "../../components/panels";
import {
  DIRECTORY_GROUPS,
  FEATURES,
  featureMatches,
  featureState,
  GROUPS,
  MAX_PINS,
  offeredFeatures,
  type Feature,
  type FeatureState,
} from "../../lib/deviceFeatures";
import { canUnlock, openUnlock } from "../../lib/unlockGate";
import { isWaking, wake } from "../../lib/wake";
import { t } from "../../i18n";

type Go = (tab: string, tile?: string) => void;

/** The features under way (`node|id`): their button shows a spinner and
 *  takes no second click until it's done. */
const [running, setRunning] = createSignal<ReadonlySet<string>>(new Set());
/** Which feature's Wake button started the wake under way, per device: only
 *  that row shows it as under way; the other offline rows keep their place
 *  (one wake, not one per row). */
const [wakeFrom, setWakeFrom] = createSignal<ReadonlyMap<string, string>>(new Map());
const setFrom = (node: string, id?: string) =>
  setWakeFrom((m) => {
    const n = new Map(m);
    if (id) n.set(node, id);
    else n.delete(node);
    return n;
  });
const wakingFrom = (node: string, f: Feature) => isWaking(node) && wakeFrom().get(node) === f.id;
export const featureBusy = (node: string, f: Feature) =>
  running().has(`${node}|${f.id}`) || (featureState(f, node).kind === "offline" && wakingFrom(node, f));

/** Do it, once at a time: an action that takes a moment (sending, ringing)
 *  shows as under way until it's done. `anchor` is what a popover opens at. */
export async function runFeature(node: string, f: Feature, s: FeatureState, onGo: Go, anchor?: HTMLElement) {
  const key = `${node}|${f.id}`;
  if (running().has(key)) return;
  const slow = !!f.run && f.interaction === "instant";
  if (slow) setRunning(new Set([...running(), key]));
  try {
    await doFeature(node, f, s, onGo, anchor);
  } finally {
    if (slow) {
      const next = new Set(running());
      next.delete(key);
      setRunning(next);
    }
  }
}

function doFeature(node: string, f: Feature, s: FeatureState, onGo: Go, anchor?: HTMLElement): unknown {
  // Offline keeps its place but doesn't act: the row says why (Wake is its own button).
  if (s.kind === "offline" || s.kind === "unsupported") return;
  if (s.kind === "permission" || s.kind === "disabled") {
    if (s.fix) return s.fix.run();
    toast(s.reason ?? "", "info");
    return;
  }
  if (s.kind === "locked") {
    if (s.fix) return s.fix.run();
    if (canUnlock(node)) openUnlock(node);
    else toast(s.reason ?? "", "info");
    return;
  }
  if (f.interaction === "workspace") {
    const to = f.go?.(node);
    if (to) onGo(to.tab, to.tile);
    return;
  }
  if (f.interaction !== "instant" && f.panel) return openPanel(f.panel, node, anchor);
  if (f.run) return f.run(node);
  const to = f.go?.(node);
  if (to) onGo(to.tab, to.tile);
}

const CHIP_LABEL = {
  offline: "feat.state.offline",
  locked: "feat.state.locked",
  permission: "feat.chip.permission",
  disabled: "feat.chip.disabled",
} as const;

/** The reason a feature can't run now, as one chip (its words and colour). */
function StateChip(props: { s: FeatureState }) {
  const kind = () => props.s.kind as keyof typeof CHIP_LABEL;
  return (
    <Show when={props.s.kind !== "ok" && props.s.kind !== "unsupported"}>
      <span class={`dc-chip dc-chip-${props.s.kind}`} title={props.s.reason}>
        <Icon name={kind() === "offline" ? "link-offline" : kind() === "locked" ? "lock" : "alert"} size={12} />
        {t(CHIP_LABEL[kind()])}
      </span>
    </Show>
  );
}

/** The fix for what's wrong (Grant, Enable, Unlock) or, offline, Wake. */
function FixButton(props: { node: string; f: Feature; s: FeatureState }) {
  const wakeHere = () => {
    setFrom(props.node, props.f.id);
    void wake(props.node).finally(() => setFrom(props.node));
  };
  return (
    <Show
      when={props.s.kind === "offline" ? true : props.s.fix}
      fallback={null}
    >
      <Show
        when={props.s.kind !== "offline"}
        fallback={
          <button class="btn btn-soft btn-sm dc-fix" disabled={isWaking(props.node)} onClick={wakeHere}>
            {wakingFrom(props.node, props.f) ? t("feat.waking") : t("feat.wake")}
          </button>
        }
      >
        <button class="btn btn-soft btn-sm dc-fix" onClick={() => void props.s.fix!.run()}>
          {props.s.fix!.label}
        </button>
      </Show>
    </Show>
  );
}

const usable = (f: Feature, node: string) => featureState(f, node).kind !== "unsupported";

/** The pinned actions: tiles; Edit reorders and unpins them in place. */
export function PinnedActions(props: { node: string; pins: string[]; setPins: (ids: string[]) => void; onGo: Go }) {
  const [editing, setEditing] = createSignal(false);
  const shown = () => props.pins.map((id) => FEATURES.find((f) => f.id === id)!).filter((f) => f && f.offered(props.node) && usable(f, props.node));
  const move = (i: number, by: number) => {
    const ids = shown().map((f) => f.id);
    const j = i + by;
    if (j < 0 || j >= ids.length) return;
    [ids[i], ids[j]] = [ids[j], ids[i]];
    props.setPins(ids);
  };
  const unpin = (id: string) => props.setPins(props.pins.filter((x) => x !== id));
  return (
    <section class="dc-card" aria-labelledby="dc-pinned">
      <div class="dc-head">
        <Icon name="pin" tone="amber" size={18} />
        <h2 id="dc-pinned">{t("feat.pinned")}</h2>
        <button class="btn btn-ghost btn-sm dc-head-act" aria-pressed={editing()} onClick={() => setEditing(!editing())}>
          <Icon name={editing() ? "check" : "edit"} size={14} />
          {editing() ? t("feat.done") : t("feat.edit")}
        </button>
      </div>
      <Show when={shown().length} fallback={<p class="muted small">{t("feat.noPins")}</p>}>
        <div class="dc-pins">
          <For each={shown()}>
            {(f, i) => {
              const s = () => featureState(f, props.node);
              const busy = () => featureBusy(props.node, f);
              const off = () => s().kind === "offline";
              return (
                <div class="dc-pin" classList={{ "dc-pin-editing": editing() }}>
                  <button
                    class="dc-pin-btn"
                    classList={{ [`dc-pin-${s().kind}`]: s().kind !== "ok" }}
                    disabled={editing() || busy()}
                    aria-disabled={off() || undefined}
                    aria-busy={busy()}
                    title={busy() ? t("feat.busy") : s().reason}
                    onClick={(e) => !off() && runFeature(props.node, f, s(), props.onGo, e.currentTarget)}
                  >
                    <Show when={busy()} fallback={<Icon name={f.icon} tone={s().kind === "ok" ? f.tone : undefined} size={22} />}>
                      <Icon name="link-connecting" size={22} class="feat-spin" />
                    </Show>
                    <span class="dc-pin-name">{f.label(props.node)}</span>
                    <StateChip s={s()} />
                  </button>
                  <Show when={editing()}>
                    <div class="dc-pin-tools">
                      <button class="btn btn-ghost btn-sm btn-icon" disabled={i() === 0} aria-label={t("feat.moveLeft", { what: f.label(props.node) })} title={t("feat.moveLeft", { what: f.label(props.node) })} onClick={() => move(i(), -1)}>
                        <Icon name="arrow-left" size={14} />
                      </button>
                      <button class="btn btn-ghost btn-sm btn-icon" aria-label={t("feat.unpin", { what: f.label(props.node) })} title={t("feat.unpin", { what: f.label(props.node) })} onClick={() => unpin(f.id)}>
                        <Icon name="close" size={14} />
                      </button>
                      <button class="btn btn-ghost btn-sm btn-icon" disabled={i() === shown().length - 1} aria-label={t("feat.moveRight", { what: f.label(props.node) })} title={t("feat.moveRight", { what: f.label(props.node) })} onClick={() => move(i(), 1)}>
                        <Icon name="arrow-right" size={14} />
                      </button>
                    </div>
                  </Show>
                </div>
              );
            }}
          </For>
        </div>
      </Show>
      <Show when={editing()}>
        <p class="muted small">{t("feat.editHint")}</p>
      </Show>
    </section>
  );
}

/** All features' columns: at least this wide, this far apart (px). */
const COL_MIN = 360;
const COL_GAP = 20;

/** [heights] in order, split into at most [n] runs (columns) so the
 *  tallest run is as short as it can be; each run's indexes. An exact
 *  answer (the groups are few): best[k][i] is the least tallest column
 *  for the first i in k columns. */
export function balancedColumns(heights: number[], n: number): number[][] {
  const m = heights.length;
  if (m === 0) return [];
  const k = Math.max(1, Math.min(n, m));
  const pre = [0];
  for (const h of heights) pre.push(pre[pre.length - 1] + h + COL_GAP);
  const span = (a: number, b: number) => pre[b] - pre[a] - COL_GAP;
  const best: number[][] = Array.from({ length: k + 1 }, () => Array(m + 1).fill(Infinity));
  const cut: number[][] = Array.from({ length: k + 1 }, () => Array(m + 1).fill(0));
  best[0][0] = 0;
  for (let c = 1; c <= k; c++)
    for (let i = c; i <= m; i++)
      for (let j = c - 1; j < i; j++) {
        const v = Math.max(best[c - 1][j], span(j, i));
        if (v < best[c][i]) {
          best[c][i] = v;
          cut[c][i] = j;
        }
      }
  const cols: number[][] = [];
  let i = m;
  for (let c = k; c > 0; c--) {
    const j = cut[c][i];
    cols.unshift(Array.from({ length: i - j }, (_, x) => j + x));
    i = j;
  }
  return cols;
}

/** Every feature the device offers, by group, with its state; a pin on
 *  each row; a search over names and the words people use. */
export function FeatureDirectory(props: { node: string; pins: string[]; setPins: (ids: string[]) => void; onGo: Go }) {
  const [query, setQuery] = createSignal("");
  const list = createMemo(() =>
    offeredFeatures(props.node).filter((f) => usable(f, props.node) && (!query().trim() || featureMatches(f, props.node, query()))),
  );
  const groups = () =>
    DIRECTORY_GROUPS.map((id) => ({ g: GROUPS.find((x) => x.id === id)!, items: list().filter((f) => f.group === id) })).filter((x) => x.g && x.items.length);
  // Columns of even height: as many 320 px columns as fit; the groups, in
  // order, split between them so the tallest column is as short as it can
  // be (each group's height is measured, and again when it changes).
  const [width, setWidth] = createSignal(0);
  const [heights, setHeights] = createSignal<Record<string, number>>({});
  const sizes = new ResizeObserver((all) => {
    const next = { ...heights() };
    let changed = false;
    for (const e of all) {
      const el = e.target as HTMLElement;
      if (el.classList.contains("dc-scroll")) {
        setWidth(e.contentRect.width);
        continue;
      }
      const id = el.dataset.group;
      const h = Math.round(el.getBoundingClientRect().height);
      if (id && next[id] !== h) {
        next[id] = h;
        changed = true;
      }
    }
    if (changed) setHeights(next);
  });
  onCleanup(() => sizes.disconnect());
  const columns = createMemo(() => {
    const gs = groups();
    const n = Math.max(1, Math.min(gs.length, Math.floor((width() + COL_GAP) / (COL_MIN + COL_GAP)) || 1));
    // A group not measured yet: its rows' guess.
    const h = gs.map(({ g, items }) => heights()[g.id] ?? 52 + items.length * 41);
    return balancedColumns(h, n).map((idx) => idx.map((i) => gs[i]));
  });
  const togglePin = (f: Feature) => {
    if (props.pins.includes(f.id)) props.setPins(props.pins.filter((x) => x !== f.id));
    else if (props.pins.length >= MAX_PINS) toast(t("feat.pinsFull", { n: MAX_PINS }), "info");
    else props.setPins([...props.pins, f.id]);
  };
  // Arrow keys move between the rows' main buttons.
  const arrows = (e: KeyboardEvent) => {
    if (e.key !== "ArrowDown" && e.key !== "ArrowUp") return;
    const t0 = e.target as HTMLElement;
    if (!t0.classList.contains("dc-row-open")) return;
    const all = [...(e.currentTarget as HTMLElement).querySelectorAll<HTMLElement>(".dc-row-open")];
    const next = all[all.indexOf(t0) + (e.key === "ArrowDown" ? 1 : -1)];
    if (next) {
      e.preventDefault();
      next.focus();
    }
  };
  // Maximised: the whole window (Esc or the button brings it back).
  const [max, setMax] = createSignal(import.meta.env.MODE === "mock" && new URLSearchParams(location.search).has("featmax"));
  createEffect(() => {
    if (!max()) return;
    const esc = (e: KeyboardEvent) => e.key === "Escape" && setMax(false);
    window.addEventListener("keydown", esc);
    onCleanup(() => window.removeEventListener("keydown", esc));
  });
  const card = () => (
    <section class="dc-card dc-dir" classList={{ "dc-dir-max": max() }} aria-labelledby="dc-dir-title" role={max() ? "dialog" : undefined} aria-modal={max() || undefined}>
      <div class="dc-head">
        <Icon name="apps" tone="cyan" size={18} />
        <h2 id="dc-dir-title">{t("feat.all")}</h2>
        <label class="dc-search">
          <Icon name="search" size={14} />
          <input
            type="search"
            placeholder={t("feat.find")}
            aria-label={t("feat.find")}
            value={query()}
            onInput={(e) => setQuery(e.currentTarget.value)}
            onKeyDown={(e) => {
              if (e.key === "Enter" && list().length) {
                const f = list()[0];
                runFeature(props.node, f, featureState(f, props.node), props.onGo, e.currentTarget);
              }
            }}
          />
        </label>
        <button
          class="btn btn-ghost btn-sm btn-icon"
          aria-label={t(max() ? "feat.restore" : "feat.maximize")}
          title={t(max() ? "feat.restore" : "feat.maximize")}
          aria-pressed={max()}
          onClick={() => setMax(!max())}
        >
          <Icon name={max() ? "minimize" : "maximize"} size={16} />
        </button>
      </div>
      <Show when={groups().length} fallback={<p class="muted small">{t("feat.none")}</p>}>
        <div class="dc-scroll" ref={(el) => sizes.observe(el)}>
        <div class="dc-groups" onKeyDown={arrows}>
          <For each={columns()}>
            {(col) => (
          <div class="dc-col">
          <For each={col}>
            {({ g, items }) => (
              <section class="dc-group" data-group={g.id} aria-labelledby={`dc-g-${g.id}`} ref={(el) => {
                sizes.observe(el);
                onCleanup(() => sizes.unobserve(el));
              }}>
                <h3 class="dc-group-title" id={`dc-g-${g.id}`}>
                  <Icon name={g.icon} size={15} />
                  {t(g.label)}
                </h3>
                <ul>
                  <For each={items}>
                    {(f) => {
                      const s = () => featureState(f, props.node);
                      const pinned = () => props.pins.includes(f.id);
                      const busy = () => featureBusy(props.node, f);
                      const off = () => s().kind === "offline";
                      return (
                        <li class="dc-row" classList={{ [`dc-row-${s().kind}`]: s().kind !== "ok" }}>
                          <button
                            class="dc-row-open"
                            disabled={busy()}
                            aria-disabled={off() || undefined}
                            aria-busy={busy()}
                            aria-describedby={s().reason ? `dc-r-${f.id}` : undefined}
                            title={busy() ? t("feat.busy") : s().reason}
                            onClick={(e) => !off() && runFeature(props.node, f, s(), props.onGo, e.currentTarget)}
                          >
                            <Show when={busy()} fallback={<Icon name={f.icon} size={18} tone={s().kind === "ok" ? f.tone : undefined} />}>
                              <Icon name="link-connecting" size={18} class="feat-spin" />
                            </Show>
                            <span class="dc-row-text">
                              <span class="dc-row-name">{f.label(props.node)}</span>
                              <Show when={s().kind !== "ok" && s().reason}>
                                <span class="dc-row-why" id={`dc-r-${f.id}`}>{s().reason}</span>
                              </Show>
                            </span>
                            <StateChip s={s()} />
                          </button>
                          <FixButton node={props.node} f={f} s={s()} />
                          <button
                            class="dc-pinbtn"
                            classList={{ on: pinned() }}
                            aria-pressed={pinned()}
                            aria-label={t(pinned() ? "feat.unpin" : "feat.pin", { what: f.label(props.node) })}
                            title={t(pinned() ? "feat.unpin" : "feat.pin", { what: f.label(props.node) })}
                            onClick={() => togglePin(f)}
                          >
                            <Icon name="pin" size={15} />
                          </button>
                          <button
                            class="dc-go"
                            disabled={busy() || off()}
                            aria-label={t("feat.open", { what: f.label(props.node) })}
                            title={t("feat.open", { what: f.label(props.node) })}
                            onClick={(e) => runFeature(props.node, f, s(), props.onGo, e.currentTarget)}
                          >
                            <Icon name="chevron-right" size={15} />
                          </button>
                        </li>
                      );
                    }}
                  </For>
                </ul>
              </section>
            )}
          </For>
          </div>
            )}
          </For>
        </div>
        </div>
      </Show>
    </section>
  );
  return (
    <Show when={max()} fallback={card()}>
      <Portal>
        <div class="dc-max-backdrop" onClick={(e) => e.target === e.currentTarget && setMax(false)}>
          {card()}
        </div>
      </Portal>
    </Show>
  );
}
