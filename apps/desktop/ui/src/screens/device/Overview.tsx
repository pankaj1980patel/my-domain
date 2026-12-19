// A device's Overview. Left: one status card (battery, storage, memory and
// how well the link goes, or, when it isn't online, Wake), a row of quick
// actions, and its recent activity filling the rest. Right: the health
// check's word on it, what it may do here, and what it is. Both columns
// end on one line; every card has the same head.

import { createEffect, createSignal, For, on, Show, type JSX } from "solid-js";
import { commands, type PeerPermissions } from "../../bindings";
import { peerModel, peerName, state, type Space } from "../../lib/core";
import { checkTitleHere, deviceProblems, runHealth, running } from "../../lib/health";
import { humanSize, presenceLabel, qualityLabel, timeAgo } from "../../lib/words";
import { linkStateOf, routeFor } from "../../components/ui";
import { Icon, IconChip, type IconName, type Tone } from "../../components/Icon";
import { osName } from "../../lib/deviceInfo";
import { t, tn, type Key } from "../../i18n";
import { RecentActivity } from "../../components/RecentActivity";
import { QuickGrid } from "../../components/QuickGrid";
import { kvmComputers } from "../../components/PeerPermissions";

export default function Overview(props: {
  node: string;
  /** How the link goes, from the connections map ("lan"...), when known. */
  how?: string;
  /** Open a tab of the page (at one of its tiles). */
  onGo: (tab: string, tile?: string) => void;
  onActivity: () => void;
}) {
  const st = () => state.status[props.node];
  const name = () => peerName(props.node);
  const s = () => linkStateOf(props.node);
  const live = () => s() === "direct" || s() === "relay";

  // --- permissions (what it may do on this computer) ------------------------
  const [perms, setPerms] = createSignal<PeerPermissions>();
  createEffect(on(() => props.node, (n) => commands.peerPermissions(n).then(setPerms, () => {})));
  // "Mouse & keyboard" applies only to a computer that can share this
  // one's mouse and keyboard (as in Settings → Permissions): not a phone.
  const [kvmOk, setKvmOk] = createSignal(false);
  createEffect(on(() => props.node, (n) => kvmComputers().then((l) => setKvmOk(l.includes(n)))));
  const permKeys = () => (["control", "screen", "kvm", "files"] as const).filter((k) => k !== "kvm" || kvmOk());

  // --- gauges ------------------------------------------------------------------
  const used = (x: Space | undefined) => (x && x.total > 0 ? Math.round(((x.total - x.free) / x.total) * 100) : undefined);
  const batteryTone = (b: number): Tone => (b <= 15 ? "red" : b <= 35 ? "amber" : "green");
  // The link isn't a measurement to fill a ring with: its route and, when
  // measured, the round trip ("Relay · 48 ms").
  const route = () => routeFor(props.node);
  const rtt = () => {
    const r = state.rtt[props.node];
    return r != null ? Math.round(r) : undefined;
  };

  // --- health ------------------------------------------------------------------------
  // Counted as everywhere else: red lines are problems, amber ones are
  // worth a look.
  const problems = () => deviceProblems(props.node);
  const badN = () => problems().filter((c) => c.level === "bad").length;
  const bad = () => badN() > 0;
  const worst = () => problems().find((c) => c.level === "bad") ?? problems()[0];

  const seen = () => state.presence[props.node]?.last_seen_ago_s;
  const healthTone = (): Tone => (bad() ? "red" : problems().length ? "amber" : "green");

  return (
    <div class="devov">
      <div class="devov-main">
        {/* One card, the same height either way: four equal readings when
            it's online; when it isn't, what it is and how to see more. */}
        <section class="tile devov-vitals" aria-label={t("dash.connection")}>
          <Show
            when={live()}
            fallback={
              <div class="devov-off">
                <IconChip name={s() === "asleep" ? "link-asleep" : "link-offline"} size={22} />
                <div class="devov-off-text">
                  <strong>
                    {presenceLabel(s())}
                    <Show when={seen() != null}>
                      <span class="muted devov-off-seen"> · {t("home.lastSeen", { ago: timeAgo(Date.now() - seen()! * 1000) })}</span>
                    </Show>
                  </strong>
                  <span class="muted small">{t("dash.wakeToSee")}</span>
                </div>
                {/* Wake is the header's (on every tab): not again here. */}
              </div>
            }
          >
            <div class="devov-cells">
              <Cell
                icon="battery"
                tone={st()?.battery != null ? batteryTone(st()!.battery!) : undefined}
                pct={st()?.battery}
                value={st()?.battery != null ? `${st()!.battery}%` : "—"}
                label={t("info.battery")}
                sub={st()?.battery == null ? t("dash.notMeasured") : st()?.charging ? t("dash.charging") : undefined}
              />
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
              {/* The route is the header's; here how well it goes. */}
              <Cell
                icon={route()?.icon ?? "connect"}
                tone={route()?.relay ? "amber" : "green"}
                value={rtt() != null ? `${rtt()} ms` : (qualityLabel(state.quality[props.node]) ?? "—")}
                label={t("dash.connection")}
                sub={rtt() != null ? (qualityLabel(state.quality[props.node]) ?? undefined) : undefined}
              />
            </div>
          </Show>
        </section>

        <section class="tile dash-card devov-quick" aria-labelledby="dash-quick">
          <div class="dash-head">
            <Icon name="quick" tone="amber" />
            <h2 id="dash-quick">{t("dash.quick")}</h2>
          </div>
          <QuickGrid node={props.node} onGo={props.onGo} />
        </section>

        <RecentActivity node={props.node} onViewAll={props.onActivity} />
      </div>

      <aside class="devov-side">
        <section class="tile dash-card" aria-labelledby="dash-health">
          <div class="dash-head">
            <Icon name={problems().length ? "alert" : "verify"} tone={healthTone()} />
            <h2 id="dash-health">{t("dash.health")}</h2>
            <span class={`chip devov-pill tone-${healthTone()}`}>{problems().length ? t("dash.healthBad") : t("dash.healthGood")}</span>
          </div>
          <Show when={problems().length} fallback={<p class="muted small">{t("dash.healthGoodHint", { name: name() })}</p>}>
            <p class="small">
              <strong>{bad() ? tn("dash.problems", badN()) : tn("health.summaryWarn", problems().length)}</strong>
              <span class="muted"> · {checkTitleHere(worst())}</span>
            </p>
          </Show>
          <button class="btn btn-soft btn-sm devov-cta" disabled={running()} onClick={() => runHealth(true)}>
            <Icon name="health" />
            {running() ? t("health.running") : t("dash.runCheck")}
          </button>
        </section>

        <section class="tile dash-card" aria-labelledby="dash-perms">
          <div class="dash-head">
            <Icon name="lock" tone="amber" />
            <h2 id="dash-perms">{t("dash.perms")}</h2>
            <button class="link small dash-more" onClick={() => props.onGo("settings", "permissions")}>
              {t("dash.manage")}
              <Icon name="arrow-right" size={14} />
            </button>
          </div>
          <ul class="dash-checks">
            <For each={permKeys()}>
              {(k) => (
                <li>
                  <Icon name={perms()?.[k] ? "ok" : "no"} tone={perms()?.[k] ? "green" : undefined} />
                  <span classList={{ muted: !perms()?.[k] }}>{cap(t(`perm.name.${k}` as Key))}</span>
                  <span class="sr-only">{perms()?.[k] ? t("dash.allowed") : t("dash.notAllowed")}</span>
                </li>
              )}
            </For>
          </ul>
        </section>

        <DeviceFacts node={props.node} />
      </aside>
    </div>
  );
}

const cap = (s: string) => s.charAt(0).toLocaleUpperCase() + s.slice(1);

/** One reading of the status card: a small ring (when it's a share of
 *  something) or an icon, the value, its name and a line under. */
function Cell(props: { pct?: number; tone?: Tone; icon: IconName; value: string; label: string; sub?: string }): JSX.Element {
  const r = 17;
  const c = 2 * Math.PI * r;
  return (
    <div class="devov-cell" role="group" aria-label={[props.label, props.value, props.sub].filter(Boolean).join(", ")}>
      <div class={`ring devov-ring${props.tone ? ` tone-${props.tone}` : " muted"}`} aria-hidden="true">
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
      <div class="devov-cell-text" aria-hidden="true">
        <span class="devov-label">{props.label}</span>
        <strong class="devov-value">{props.value}</strong>
        <span class="devov-sub">{props.sub ?? "\u00a0"}</span>
      </div>
    </div>
  );
}

/** What the device is (model, OS, address): the Overview's "Device info"
 *  card. Only what's known; where it is shows under Remote control → Find. */
export function DeviceFacts(props: { node: string }) {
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
