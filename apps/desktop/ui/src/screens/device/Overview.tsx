// A device's Overview, the Device Control Center, in four layers:
//  1. identity (the header above) and status: one metrics card (battery,
//     storage, memory, latency) and, when the health check found something,
//     one compact warning line;
//  2. pinned actions (yours, per device);
//  3. All features: every group the device offers, with each one's state;
//  4. management: recent activity, and Permissions / Health / Details,
//     which open as drawers.

import { createEffect, createSignal, For, on, Show, type JSX } from "solid-js";
import { peerModel, state, type Space } from "../../lib/core";
import { checkTitleHere, deviceProblems, runHealth, running } from "../../lib/health";
import { humanSize, presenceLabel, qualityLabel, timeAgo } from "../../lib/words";
import { linkStateOf, routeFor } from "../../components/ui";
import { Icon, IconChip, type IconName, type Tone } from "../../components/Icon";
import { osName } from "../../lib/deviceInfo";
import { t, tn, type Key } from "../../i18n";
import { RecentActivity } from "../../components/RecentActivity";
import { openPanel } from "../../components/panels";
import { FeatureDirectory, PinnedActions } from "./FeatureHub";
import { pinsOf, savePins } from "../../lib/deviceFeatures";

export default function Overview(props: {
  node: string;
  /** How the link goes, from the connections map ("lan"...), when known. */
  how?: string;
  /** Open a tab of the page (at one of its tiles). */
  onGo: (tab: string, tile?: string) => void;
  onActivity: () => void;
  /** The Find card (made by the device page). */
  find?: JSX.Element;
}) {
  const st = () => state.status[props.node];
  /** Its status came and has no battery level: it has none (a TV, a desktop). */
  const noBattery = () => !!st() && st()!.battery == null;
  const s = () => linkStateOf(props.node);
  const live = () => s() === "direct" || s() === "relay";

  // --- gauges ------------------------------------------------------------------
  const used = (x: Space | undefined) => (x && x.total > 0 ? Math.round(((x.total - x.free) / x.total) * 100) : undefined);
  const batteryTone = (b: number): Tone => (b <= 15 ? "red" : b <= 35 ? "amber" : "green");
  const route = () => routeFor(props.node);
  const rtt = () => {
    const r = state.rtt[props.node];
    return r != null ? Math.round(r) : undefined;
  };

  // --- health (red lines are problems, amber ones are worth a look) ------------
  const problems = () => deviceProblems(props.node);
  const badN = () => problems().filter((c) => c.level === "bad").length;
  const bad = () => badN() > 0;
  const worst = () => problems().find((c) => c.level === "bad") ?? problems()[0];
  const seen = () => state.presence[props.node]?.last_seen_ago_s;
  const healthTone = (): Tone => (bad() ? "red" : problems().length ? "amber" : "green");

  // --- pinned actions ------------------------------------------------------------
  const [pins, setPinsNow] = createSignal<string[]>(pinsOf(props.node));
  createEffect(on([() => props.node, () => !!st()], ([n]) => setPinsNow(pinsOf(n)), { defer: true }));
  const setPins = (ids: string[]) => {
    setPinsNow(ids);
    savePins(props.node, ids);
  };

  return (
    <div class="dc">
      <div class="dc-main">
        {/* One card, the same height either way: four readings with dividers
            when it's online; when it isn't, what it is and how long ago. */}
        <section class="dc-card dc-metrics" aria-label={t("dash.connection")}>
          <Show
            when={live()}
            fallback={
              <div class="dc-off">
                <IconChip name={s() === "asleep" ? "link-asleep" : "link-offline"} size={22} />
                <div class="dc-off-text">
                  <strong>
                    {presenceLabel(s())}
                    <Show when={seen() != null}>
                      <span class="muted"> · {t("home.lastSeen", { ago: timeAgo(Date.now() - seen()! * 1000) })}</span>
                    </Show>
                  </strong>
                  <span class="muted small">{t("dash.wakeToSee")}</span>
                </div>
              </div>
            }
          >
            {/* A device with no battery (a TV, a desktop) sends none: no Battery cell. */}
            <div class={`dc-cells${noBattery() ? " dc-cells-3" : ""}`}>
              <Show when={!noBattery()}>
              <Cell
                icon="battery"
                tone={st()?.battery != null ? batteryTone(st()!.battery!) : undefined}
                pct={st()?.battery}
                value={st()?.battery != null ? `${st()!.battery}%` : "—"}
                label={t("info.battery")}
                sub={st()?.battery == null ? t("dash.notMeasured") : st()?.charging ? t("dash.charging") : undefined}
              />
              </Show>
              <Cell
                icon="storage"
                tone="violet"
                pct={used(st()?.storage)}
                value={used(st()?.storage) != null ? `${used(st()?.storage)}%` : "—"}
                label={t("info.storage")}
                sub={st()?.storage ? t("dash.free", { free: humanSize(st()!.storage!.free) }) : t("dash.notMeasured")}
              />
              <Cell
                icon="memory"
                tone="blue"
                pct={used(st()?.ram)}
                value={used(st()?.ram) != null ? `${used(st()?.ram)}%` : "—"}
                label={t("info.memory")}
                sub={st()?.ram ? `${humanSize(st()!.ram!.total - st()!.ram!.free)} / ${humanSize(st()!.ram!.total)}` : t("dash.notMeasured")}
              />
              <Cell
                icon={route()?.icon ?? "connect"}
                tone={route()?.relay ? "amber" : "green"}
                value={rtt() != null ? `${rtt()} ms` : (qualityLabel(state.quality[props.node]) ?? "—")}
                label={t("dash.latency")}
                sub={rtt() != null ? (qualityLabel(state.quality[props.node]) ?? undefined) : undefined}
              />
            </div>
          </Show>
        </section>

        {/* The health check found something: one line, not a card. */}
        <Show when={problems().length}>
          <div class={`dc-warn tone-${healthTone()}`} role="status">
            <Icon name="alert" tone={healthTone()} size={16} />
            <span class="small dc-warn-text">
              <strong>{bad() ? tn("dash.problems", badN()) : tn("health.summaryWarn", problems().length)}</strong>
              <span class="muted"> · {checkTitleHere(worst())}</span>
            </span>
            <button class="link small" onClick={(e) => openPanel("health", props.node, e.currentTarget)}>
              {t("dc.details")}
            </button>
            <button class="link small" disabled={running()} onClick={() => runHealth(true)}>
              {running() ? t("health.running") : t("dash.runCheck")}
            </button>
          </div>
        </Show>

        <PinnedActions node={props.node} pins={pins()} setPins={setPins} onGo={props.onGo} />
        <FeatureDirectory node={props.node} pins={pins()} setPins={setPins} onGo={props.onGo} />
      </div>

      <aside class="dc-side">
        <RecentActivity node={props.node} limit={5} onViewAll={props.onActivity} />
        {/* Management: each opens as a drawer. */}
        <section class="dc-card dc-manage" aria-labelledby="dc-manage">
          <h2 id="dc-manage" class="sr-only">{t("dc.manage")}</h2>
          <ManageLink icon="shield" tone="green" label={t("perm.title")} node={props.node} panel="permissions" />
          <ManageLink
            icon={problems().length ? "alert" : "health"}
            tone={healthTone()}
            label={t("dash.health")}
            hint={problems().length ? t("dash.healthBad") : t("dash.healthGood")}
            node={props.node}
            panel="health"
          />
          <ManageLink icon="info" tone="cyan" label={t("dc.deviceDetails")} node={props.node} panel="details" />
        </section>
        {props.find}
      </aside>
    </div>
  );
}

function ManageLink(props: { icon: IconName; tone: Tone; label: string; hint?: string; node: string; panel: "permissions" | "health" | "details" }) {
  return (
    <button class="dc-manage-row" onClick={(e) => openPanel(props.panel, props.node, e.currentTarget)}>
      <Icon name={props.icon} tone={props.tone} size={18} />
      <span class="dc-manage-text">
        <span>{props.label}</span>
        <Show when={props.hint}>
          <span class="muted small">{props.hint}</span>
        </Show>
      </span>
      <Icon name="chevron-right" size={15} class="dc-go-ico" />
    </button>
  );
}


/** One reading of the status card: a small ring (when it's a share of
 *  something) or an icon, the value, its name and a line under. */
function Cell(props: { pct?: number; tone?: Tone; icon: IconName; value: string; label: string; sub?: string }): JSX.Element {
  const r = 17;
  const c = 2 * Math.PI * r;
  return (
    <div class="dc-cell" role="group" aria-label={[props.label, props.value, props.sub].filter(Boolean).join(", ")}>
      <div class={`ring dc-ring${props.tone ? ` tone-${props.tone}` : " muted"}`} aria-hidden="true">
        <svg class="ring-gauge" width="40" height="40" viewBox="0 0 40 40">
          <circle class="ring-track" cx="20" cy="20" r={r} />
          <Show when={props.pct != null}>
            <circle
              class="ring-fill"
              cx="20"
              cy="20"
              r={r}
              stroke-dasharray={`${(c * Math.max(0, Math.min(100, props.pct!))) / 100} ${c}`}
              transform="rotate(-90 20 20)"
            />
          </Show>
        </svg>
        <Icon name={props.icon} size={16} class="ring-icon" />
      </div>
      <div class="dc-cell-text" aria-hidden="true">
        <span class="dc-label">{props.label}</span>
        <strong class="dc-value">{props.value}</strong>
        <span class="dc-sub">{props.sub ?? "\u00a0"}</span>
      </div>
    </div>
  );
}

/** What the device is (model, OS, address): the Overview's "Device info"
 *  card. Only what's known; where it is shows under Remote control → Find. */
export function DeviceFacts(props: { node: string; bare?: boolean }) {
  const peer = () => state.peers.find((p) => p.node_id === props.node);
  const info = (): [Key, string][] => {
    const rows: [Key, string][] = [];
    const model = peerModel(props.node);
    if (model) rows.push(["dash.model", model]);
    const os = osName(props.node);
    if (os) rows.push(["dash.os", os]);
    const ip = peer()?.ip;
    if (ip && ip !== "0.0.0.0") rows.push(["dash.ip", ip]);
    return rows;
  };
  const list = () => (
    <dl class="dash-info device-info-list">
      <For each={info()}>
        {([k, v]) => (
          <>
            <dt class="muted small">{t(k)}</dt>
            <dd class="small">{v}</dd>
          </>
        )}
      </For>
    </dl>
  );
  if (props.bare) return <Show when={info().length}>{list()}</Show>;
  return (
    <Show when={info().length}>
      <section class="tile dash-card" aria-labelledby="dash-info-title">
      <div class="dash-head">
        <Icon name="info" tone="cyan" />
        <h2 id="dash-info-title">{t("dash.info")}</h2>
      </div>
      <dl class="dash-info device-info-list">
        <For each={info()}>
          {([k, v]) => (
            <>
              <dt class="muted small">{t(k)}</dt>
              <dd class="small">{v}</dd>
            </>
          )}
        </For>
      </dl>
      </section>
    </Show>
  );
}
