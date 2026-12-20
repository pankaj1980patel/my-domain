// Details (drawer): model, OS, address (as the Overview's device facts) and
// what else is known: how it is linked, when it was last seen, its id.

import { For, Show } from "solid-js";
import { peerModel, peerName, state } from "../../lib/core";
import { osName } from "../../lib/deviceInfo";
import { linkStateOf, routeFor } from "../ui";
import { presenceLabel, timeAgo } from "../../lib/words";
import { t } from "../../i18n";

export default function DetailsDrawer(props: { node: string; onClose: () => void }) {
  const seen = () => state.presence[props.node]?.last_seen_ago_s;
  const rtt = () => state.rtt[props.node];
  const rows = (): [string, string][] => {
    const r: [string, string][] = [[t("rpanel.name"), peerName(props.node)]];
    const model = peerModel(props.node);
    if (model) r.push([t("dash.model"), model]);
    const os = osName(props.node);
    if (os) r.push([t("dash.os"), os]);
    const ip = state.peers.find((x) => x.node_id === props.node)?.ip;
    if (ip && ip !== "0.0.0.0") r.push([t("dash.ip"), ip]);
    r.push([t("rpanel.status"), presenceLabel(linkStateOf(props.node))]);
    const how = routeFor(props.node);
    if (how) r.push([t("rpanel.link"), how.label + (rtt() != null ? ` · ${Math.round(rtt()!)} ms` : "")]);
    if (seen() != null) r.push([t("rpanel.lastSeen"), timeAgo(Date.now() - seen()! * 1000)]);
    r.push([t("rpanel.id"), props.node.slice(0, 16)]);
    return r;
  };
  return (
    <div class="rp-details">
      <dl class="dash-info device-info-list rp-more">
        <For each={rows()}>
          {([k, v]) => (
            <>
              <dt class="muted small">{k}</dt>
              <dd class="small">{v}</dd>
            </>
          )}
        </For>
      </dl>
      <Show when={!state.status[props.node]}>
        <p class="muted small rp-note">{t("dash.notMeasured")}</p>
      </Show>
    </div>
  );
}
