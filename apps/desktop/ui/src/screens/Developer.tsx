// Hidden Developer screen: everything technical lives here, out of the way.

import { createResource, createSignal, For, Show } from "solid-js";
import { commands } from "../bindings";
import { refreshDevices, state, unwrap, useDevLog } from "../lib/core";
import { diag, diagnose } from "../lib/diag";
import { friendlyError } from "../lib/words";
import { overlay, reports, setOverlay } from "../lib/videoStats";
import { toast } from "../components/ui";
import { Icon } from "../components/Icon";
import { t } from "../i18n";

export default function Developer(props: { onBack: () => void }) {
  const [stats, { refetch }] = createResource(() => commands.linkStats());
  const [name, setName] = createSignal("");
  const [ip, setIp] = createSignal("");
  const [port, setPort] = createSignal("");
  const [filter, setFilter] = createSignal("");
  // The raw connection report (the device page shows it in plain words).
  const [diagNode, setDiagNode] = createSignal(Object.keys(diag.reports)[0] ?? "");
  const [diagBusy, setDiagBusy] = createSignal(false);

  const devLog = useDevLog();
  const events = () => devLog().filter((e) => !filter() || e.name.includes(filter())).slice(0, 200);

  return (
    <section class="page">
      <button class="link back" onClick={props.onBack}>
        ← {t("dev.back")}
      </button>
      <header class="page-head">
        <span class="head-tile" aria-hidden="true">
          <Icon name="code" size={26} tone="blue" />
        </span>
        <div class="grow">
          <h1>{t("dev.title")}</h1>
        </div>
      </header>

      <article class="tile">
        <h2>{t("dev.thisDevice")}</h2>
        <dl class="kv">
          <dt>{t("dev.node")}</dt>
          <dd>{state.me?.node_id}</dd>
          <dt>{t("dev.lanIp")}</dt>
          <dd>{state.me?.ip}</dd>
          <dt>{t("dev.quicPort")}</dt>
          <dd>{state.me?.quic_port}</dd>
          <dt>{t("dev.ipv6")}</dt>
          <dd>{state.me?.ipv6 ?? t("dev.none")}</dd>
          <dt>{t("dev.routerMapping")}</dt>
          <dd>{state.me?.mapped_quic ?? t("dev.none")}</dd>
          <dt>{t("dev.server")}</dt>
          <dd>{state.account.server}</dd>
        </dl>
        <div class="row">
          <button
            class="btn btn-ghost btn-sm"
            onClick={async () => {
              try {
                const fs = await unwrap(commands.firewallCheck());
                toast(fs.inbound_blocked ? t("dev.inboundBlocked") : t("dev.inboundAllowed"), fs.inbound_blocked ? "error" : "ok");
              } catch (e) {
                toast(friendlyError(e), "error");
              }
            }}
          >
            {t("dev.firewall")}
          </button>
          <button
            class="btn btn-ghost btn-sm"
            onClick={async () => {
              try {
                await unwrap(commands.fcmSelftest());
                toast(t("dev.fcmSent"), "info");
              } catch (e) {
                toast(friendlyError(e), "error");
              }
            }}
          >
            {t("dev.fcm")}
          </button>
          <button class="btn btn-ghost btn-sm" onClick={() => refreshDevices().catch((e) => toast(friendlyError(e), "error"))}>
            {t("dev.refreshServer")}
          </button>
          <button class="btn btn-ghost btn-sm" onClick={() => commands.scanLan()}>
            {t("dev.scanLan")}
          </button>
        </div>
      </article>

      <article class="tile">
        <h2>{t("dev.links")}</h2>
        <button class="btn btn-ghost btn-sm" onClick={refetch}>
          {t("home.refresh")}
        </button>
        <table class="table">
          <thead>
            <tr>
              <th>{t("dev.device")}</th>
              <th>{t("dev.transport")}</th>
              <th>{t("dev.rtt")}</th>
              <th>{t("dev.loss")}</th>
              <th>{t("dev.quality")}</th>
            </tr>
          </thead>
          <tbody>
            <For each={stats() ?? []} fallback={<tr><td colSpan={5} class="muted">{t("dev.noLinks")}</td></tr>}>
              {(l) => (
                <tr>
                  <td>{state.peers.find((p) => p.node_id === l.node_id)?.name ?? l.node_id}</td>
                  <td>{l.transport}</td>
                  <td>{l.rtt_ms != null ? `${l.rtt_ms} ms` : "–"}</td>
                  <td>{l.loss_pct != null ? `${l.loss_pct.toFixed(1)} %` : "–"}</td>
                  <td>{l.label}</td>
                </tr>
              )}
            </For>
          </tbody>
        </table>
      </article>

      <article class="tile">
        <h2>{t("dev.video")}</h2>
        <label class="row">
          <input type="checkbox" checked={overlay()} onChange={(e) => setOverlay(e.currentTarget.checked)} />
          {t("dev.videoOverlay")}
        </label>
        <p class="muted small">{t("dev.videoHint")}</p>
        <table class="table">
          <thead>
            <tr>
              <th>{t("dev.device")}</th>
              <th>{t("dev.videoDelay")}</th>
              <th>{t("dev.videoFps")}</th>
              <th>{t("dev.videoDrops")}</th>
              <th>{t("dev.videoKeyAsks")}</th>
            </tr>
          </thead>
          <tbody>
            <For each={Object.keys(reports)} fallback={<tr><td colSpan={5} class="muted">{t("dev.videoNone")}</td></tr>}>
              {(node) => (
                <tr>
                  <td>{state.peers.find((p) => p.node_id === node)?.name ?? node}</td>
                  <td>
                    {reports[node].p50 ?? "–"} / {reports[node].p95 ?? "–"} ms
                    <span class="muted"> · {new Date(reports[node].at).toLocaleTimeString()}</span>
                  </td>
                  <td>{reports[node].fps}</td>
                  <td>
                    {reports[node].lost} / {reports[node].skipped} / {reports[node].replaced}
                  </td>
                  <td>{reports[node].keyAsks}</td>
                </tr>
              )}
            </For>
          </tbody>
        </table>
      </article>

      <article class="tile">
        <h2>{t("dev.report")}</h2>
        <div class="row">
          <select value={diagNode()} onChange={(e) => setDiagNode(e.currentTarget.value)} aria-label={t("dev.device")}>
            <option value="">{t("dev.chooseDevice")}</option>
            <For each={state.peers}>{(p) => <option value={p.node_id}>{p.name}</option>}</For>
          </select>
          <button
            class="btn btn-ghost btn-sm"
            disabled={!diagNode() || diagBusy()}
            onClick={async () => {
              setDiagBusy(true);
              try {
                await diagnose(diagNode());
              } catch (e) {
                toast(friendlyError(e), "error");
              } finally {
                setDiagBusy(false);
              }
            }}
          >
            {diagBusy() ? t("dev.checking") : t("dev.runCheck")}
          </button>
        </div>
        <Show when={diagNode() && diag.reports[diagNode()]} fallback={<p class="muted small">{t("dev.noReport")}</p>}>
          <pre class="run-output">{JSON.stringify(diag.reports[diagNode()], null, 2)}</pre>
        </Show>
        <Show when={diagNode() && diag.speed[diagNode()]}>
          <pre class="run-output">{JSON.stringify(diag.speed[diagNode()], null, 2)}</pre>
        </Show>
      </article>

      <article class="tile">
        <h2>{t("dev.peers")}</h2>
        <table class="table">
          <thead>
            <tr>
              <th>{t("dev.name")}</th>
              <th>{t("dev.node")}</th>
              <th>{t("dev.address")}</th>
              <th>{t("dev.source")}</th>
              <th>{t("dev.nat")}</th>
            </tr>
          </thead>
          <tbody>
            <For each={state.peers}>
              {(p) => (
                <tr>
                  <td>{p.name}</td>
                  <td class="mono">{p.node_id.slice(0, 12)}</td>
                  <td class="mono">
                    {p.ip}:{p.quic_port}
                    <Show when={p.mapped_quic}> · {p.mapped_quic}</Show>
                  </td>
                  <td>{p.source}</td>
                  <td>{p.nat}</td>
                </tr>
              )}
            </For>
          </tbody>
        </table>
      </article>

      <article class="tile">
        <h2>{t("dev.addByAddress")}</h2>
        <form
          class="row"
          onSubmit={async (e) => {
            e.preventDefault();
            try {
              await unwrap(commands.addManualPeer(name(), ip(), Number(port())));
              toast(t("dev.added", { ip: ip() }), "ok");
            } catch (err) {
              toast(friendlyError(err), "error");
            }
          }}
        >
          <input placeholder={t("dev.name")} aria-label={t("dev.name")} value={name()} onInput={(e) => setName(e.currentTarget.value)} />
          <input placeholder={t("dev.ipAddress")} aria-label={t("dev.ipAddress")} value={ip()} onInput={(e) => setIp(e.currentTarget.value)} />
          <input
            placeholder={t("dev.quicPort")}
            aria-label={t("dev.quicPort")}
            value={port()}
            onInput={(e) => setPort(e.currentTarget.value)}
            inputmode="numeric"
          />
          <button class="btn btn-soft" type="submit" disabled={!ip() || !port()}>
            {t("dev.add")}
          </button>
        </form>
      </article>

      <article class="tile">
        <h2>{t("dev.eventLog")}</h2>
        <div class="row">
          <input
            placeholder={t("dev.filterEvents")}
            aria-label={t("dev.filterEvents")}
            value={filter()}
            onInput={(e) => setFilter(e.currentTarget.value)}
          />

          <button
            class="btn btn-ghost btn-sm"
            onClick={() => navigator.clipboard.writeText(JSON.stringify(devLog(), null, 2)).then(() => toast(t("dev.copied"), "ok"))}
          >
            {t("dev.copyAll")}
          </button>
        </div>
        <ul class="log">
          <For each={events()}>
            {(e) => (
              <li>
                <time>{new Date(e.ts).toLocaleTimeString()}</time> <strong>{e.name}</strong>{" "}
                <span class="mono">{JSON.stringify(e.payload).slice(0, 240)}</span>
              </li>
            )}
          </For>
        </ul>
      </article>
    </section>
  );
}
