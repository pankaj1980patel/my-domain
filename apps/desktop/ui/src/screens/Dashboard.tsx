// Overview: a greeting and one status line ("1 of 7 online · all
// healthy"), the main device as a big card (battery, route, Send file /
// Clipboard / Screen / Ring), your devices at a glance, recent activity,
// and "What's next": one suggestion at a time from what isn't set up yet,
// each gone once it's done or dismissed.

import { createMemo, createSignal, For, onMount, Show } from "solid-js";
import { commands } from "../bindings";
import { peerIcon, peerName, state } from "../lib/core";
import { t, tn } from "../i18n";
import { problemCount } from "../lib/health";
import { isVerified } from "../lib/verify";
import { linkStateOf, routeFor, RouteChip } from "../components/ui";
import { isLive, presenceLabel, presenceTone, timeAgo } from "../lib/words";
import { Icon, IconChip, type IconName, type Tone } from "../components/Icon";
import { MenuButton, type MenuItem } from "../components/Menu";
import { RecentActivity } from "../components/RecentActivity";
import { quickRing, quickSendClipboard, quickSendFile } from "../lib/quickActions";
import { WakeButton } from "../components/WakeButton";
import DeviceArt from "../components/DeviceArt";
import { AddDeviceButton, AddDialog } from "./Home";
import { SetupCard } from "./Setup";
import { PageHelp } from "../help/HelpLink";

/** Devices in the strip, beside "+N more": one row. */
const STRIP = 3;

/** "pankaj" -> "Pankaj". */
const cap = (s: string) => s.charAt(0).toLocaleUpperCase() + s.slice(1);

export default function Dashboard(props: {
  onOpen: (node: string, tab?: string, tile?: string) => void;
  onAllDevices: () => void;
  onMap: () => void;
  onHealth: () => void;
  onActivity: () => void;
  onSettings: (section: string) => void;
  onAutomations: () => void;
  onNote: () => void;
  onSetup: () => void;
}) {
  const hour = new Date().getHours();
  const greeting = () =>
    t(hour < 12 ? "dash.morning" : hour < 18 ? "dash.afternoon" : "dash.evening", { name: cap(state.account.username || "") });

  const devices = createMemo(() =>
    [...state.peers].sort(
      (a, b) =>
        (state.links[a.node_id] ? 0 : 1) - (state.links[b.node_id] ? 0 : 1) || peerName(a.node_id).localeCompare(peerName(b.node_id)),
    ),
  );
  const [chosen, setChosen] = createSignal<string | null>(null);
  const target = () => (chosen() && state.peers.some((p) => p.node_id === chosen()) ? chosen() : devices()[0]?.node_id ?? null);
  const pick = (): MenuItem[] =>
    devices().map((p) => ({ icon: "devices" as const, label: peerName(p.node_id), onSelect: () => setChosen(p.node_id) }));

  const [adding, setAdding] = createSignal(false);
  const online = () => state.peers.filter((p) => isLive(linkStateOf(p.node_id))).length;

  // What's next: dismissed ones stay away (on this computer).
  const DISMISS_KEY = "md.nextDismissed";
  const [dismissed, setDismissed] = createSignal<string[]>(
    (() => {
      try {
        return JSON.parse(localStorage.getItem(DISMISS_KEY) ?? "[]") as string[];
      } catch {
        return [];
      }
    })(),
  );
  const dismiss = (id: string) => {
    const next = [...dismissed(), id];
    setDismissed(next);
    try {
      localStorage.setItem(DISMISS_KEY, JSON.stringify(next));
    } catch {
      /* not kept: back next time */
    }
  };

  // What's next: each only while it isn't done.
  const [automations, setAutomations] = createSignal<number | null>(null);
  onMount(() => commands.listAutomations().then((l) => setAutomations(l.length), () => setAutomations(null)));
  type Tip = { id: string; icon: IconName; tone: Tone; title: string; body: string; run: () => void };
  const tips = (): Tip[] => {
    const out: Tip[] = [];
    if (problemCount() > 0)
      out.push({ id: "fix", icon: "alert", tone: "amber", title: tn("next.fix", problemCount()), body: t("next.fixBody"), run: props.onHealth });
    if (state.peers.length < 2)
      out.push({ id: "add", icon: "plus", tone: "cyan", title: t("next.add"), body: t("next.addBody"), run: () => setAdding(true) });
    const unverified = state.peers.filter((p) => !isVerified(p.node_id)).length;
    if (unverified > 0)
      out.push({ id: "verify", icon: "verify", tone: "green", title: tn("next.verify", unverified), body: t("next.verifyBody"), run: props.onAllDevices });
    if (state.syncPairs.length === 0)
      out.push({ id: "sync", icon: "folder-sync", tone: "blue", title: t("next.sync"), body: t("next.syncBody"), run: () => props.onSettings("settings-sync") });
    if (automations() === 0)
      out.push({ id: "automation", icon: "workflow", tone: "violet", title: t("next.automation"), body: t("next.automationBody"), run: props.onAutomations });
    // A problem to fix can't be dismissed for good; the rest can.
    return out.filter((x) => x.id === "fix" || !dismissed().includes(x.id));
  };
  const tip = () => tips()[0];
  // "N more suggestions" opens the rest under the first one.
  const [allTips, setAllTips] = createSignal(false);
  // The strip: the devices the big card doesn't show.
  const others = () => devices().filter((p) => p.node_id !== target());

  return (
    <section class="page page-fit dash-page">
      <header class="page-head ov-head">
        <div class="grow">
          <h1>{greeting()}</h1>
          <Show when={state.peers.length > 0}>
            <p class="muted ov-status">
              {t("dash.statusLine", { online: online(), total: state.peers.length })}
              {" · "}
              <Show when={problemCount() > 0} fallback={<span class="tone-green">{t("dash.allHealthy")}</span>}>
                <button class="link ov-status-fix" onClick={props.onHealth}>
                  {tn("dash.toFix", problemCount())}
                </button>
              </Show>
            </p>
          </Show>
        </div>
        <AddDeviceButton onAdd={() => setAdding(true)} onMap={props.onMap} />
        <PageHelp topic="getting-started" />
      </header>

      <SetupCard onOpen={props.onSetup} />

      <Show when={target()}>
        {(node) => <MainDevice node={node()} pick={pick()} onOpen={props.onOpen} />}
      </Show>

      <div class="ov-cols">
        <div class="ov-left">
          <section class="tile dash-card" aria-labelledby="ov-devices">
            <div class="dash-head">
              <Icon name="devices" tone="cyan" />
              <h2 id="ov-devices">{t("dash.yourDevices")}</h2>
              <button class="link small dash-more" onClick={props.onAllDevices}>
                {t("dash.viewAll")}
                <Icon name="arrow-right" size={14} />
              </button>
            </div>
            <div class="ov-strip">
              <For each={others().slice(0, STRIP)}>
                {(p) => {
                  const s = () => linkStateOf(p.node_id);
                  return (
                    <button class="ov-device" onClick={() => props.onOpen(p.node_id)}>
                      <DeviceArt node={p.node_id} icon={peerIcon(p.node_id)} size={52} />
                      <span class="ov-device-text">
                        <strong>{peerName(p.node_id)}</strong>
                        <span class={`small ov-device-state tone-${presenceTone(s())}`}>
                          <span class="hero-dot" aria-hidden="true" />
                          {presenceLabel(s())}
                          <Show when={state.status[p.node_id]?.battery != null}>
                            <span class="muted"> · {state.status[p.node_id]!.battery}%</span>
                          </Show>
                        </span>
                      </span>
                    </button>
                  );
                }}
              </For>
              <Show when={others().length > STRIP}>
                <button class="ov-device ov-more" onClick={props.onAllDevices}>
                  {t("dash.more", { n: others().length - STRIP })}
                </button>
              </Show>
            </div>
          </section>
          <RecentActivity limit={3} onViewAll={props.onActivity} />
        </div>
        <section class="tile dash-card ov-next" aria-labelledby="ov-next">
          <div class="dash-head">
            <Icon name="quick" tone="violet" />
            <h2 id="ov-next">{t("next.title")}</h2>
          </div>
          <Show when={tip()} fallback={<p class="muted small">{t("next.none")}</p>}>
            {(x) => (
              <div class="ov-tip-one">
                <button class="ov-tip" onClick={x().run}>
                  <IconChip name={x().icon} tone={x().tone} />
                  <span class="grow">
                    <strong>{x().title}</strong>
                    <span class="muted small">{x().body}</span>
                  </span>
                  <Icon name="chevron-right" />
                </button>
                <Show when={x().id !== "fix"}>
                  <button class="btn btn-ghost btn-sm ov-tip-dismiss" onClick={() => dismiss(x().id)}>
                    {t("next.dismiss")}
                  </button>
                </Show>
                <Show when={tips().length > 1}>
                  <Show when={allTips()}>
                    <For each={tips().slice(1)}>
                      {(o) => (
                        <div class="ov-tip-more">
                          <button class="ov-tip" onClick={o.run}>
                            <IconChip name={o.icon} tone={o.tone} />
                            <span class="grow">
                              <strong>{o.title}</strong>
                              <span class="muted small">{o.body}</span>
                            </span>
                            <Icon name="chevron-right" />
                          </button>
                          <Show when={o.id !== "fix"}>
                            <button class="btn btn-ghost btn-sm ov-tip-dismiss" onClick={() => dismiss(o.id)}>
                              {t("next.dismiss")}
                            </button>
                          </Show>
                        </div>
                      )}
                    </For>
                  </Show>
                  <button
                    class="btn btn-ghost btn-sm ov-tip-toggle"
                    aria-expanded={allTips()}
                    onClick={() => setAllTips(!allTips())}
                  >
                    <Icon name="chevron-down" class={allTips() ? "icon-flip" : undefined} />
                    {allTips() ? t("next.fewer") : tn("next.more", tips().length - 1)}
                  </button>
                </Show>
              </div>
            )}
          </Show>
        </section>
      </div>

      <Show when={adding()}>
        <AddDialog onClose={() => setAdding(false)} />
      </Show>
    </section>
  );
}

/** The main device as a big card: its picture, name, presence with the
 *  route (or last seen), battery, and Send file / Clipboard / Screen /
 *  Ring. Screen wakes it first when it isn't online. */
function MainDevice(props: { node: string; pick: MenuItem[]; onOpen: (node: string, tab?: string, tile?: string) => void }) {
  const s = () => linkStateOf(props.node);
  const live = () => isLive(s());
  const st = () => state.status[props.node];
  const seen = () => state.presence[props.node]?.last_seen_ago_s;
  const screen = () => props.onOpen(props.node, "remote", "screen");
  return (
    <section
      class="tile ov-hero ov-hero-open"
      aria-labelledby="ov-hero-name"
      title={t("palette.open", { name: peerName(props.node) })}
      onClick={(e) => {
        // The whole card opens the device; its own buttons and menu keep
        // their actions. The name stays the keyboard's way in.
        if ((e.target as HTMLElement).closest("button, a, input, [role=menu], [role=menuitem]")) return;
        props.onOpen(props.node);
      }}
    >
      <button class="ov-hero-art" onClick={() => props.onOpen(props.node)} aria-label={peerName(props.node)} tabIndex={-1}>
        <DeviceArt node={props.node} icon={peerIcon(props.node)} size={64} />
      </button>
      <div class="ov-hero-main">
        <div class="ov-hero-top">
          <h2 id="ov-hero-name">
            <button type="button" class="device-open" onClick={() => props.onOpen(props.node)}>
              {peerName(props.node)}
            </button>
          </h2>
          <Show when={props.pick.length > 1}>
            <MenuButton label={t("home.target", { name: peerName(props.node) })} triggerClass="btn btn-ghost btn-sm btn-icon" items={props.pick}>
              <Icon name="chevron-down" size={16} />
            </MenuButton>
          </Show>
        </div>
        <p class="hero-status">
          <span class={`hero-presence tone-${presenceTone(s())}`}>
            <span class="hero-dot" aria-hidden="true" />
            {presenceLabel(s())}
          </span>
          <RouteChip route={routeFor(props.node)} />
          <Show when={live() && st()?.battery != null}>
            <span class="home-stat" title={t("info.battery")}>
              <Icon name="battery" size={14} />
              {st()!.battery}%
            </span>
          </Show>
          <Show when={!live() && seen() != null}>
            <span class="muted small">{t("home.lastSeen", { ago: timeAgo(Date.now() - seen()! * 1000) })}</span>
          </Show>
        </p>
        <div class="ov-hero-actions">
          <button class="btn btn-soft" onClick={() => quickSendFile(props.node)}>
            <Icon name="send-file" />
            {t("quick.sendFile")}
          </button>
          <button class="btn btn-soft" onClick={() => quickSendClipboard(props.node)}>
            <Icon name="send-clip" />
            {t("quick.clipboard")}
          </button>
          <Show
            when={live()}
            fallback={<WakeButton node={props.node} class="btn btn-primary wake-btn" />}
          >
            <Show when={st()?.actions.includes("screen")}>
              <button class="btn btn-soft" onClick={screen}>
                <Icon name="screen" />
                {t("quick.screen")}
              </button>
            </Show>
          </Show>
          <button class="btn btn-soft" onClick={() => quickRing(props.node)}>
            <Icon name="ring" />
            {t("control.ring")}
          </button>
        </div>
      </div>
    </section>
  );
}
