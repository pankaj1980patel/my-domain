// What another device last said about itself: battery, storage, memory,
// processor, how long it has been on and whether it's on Do Not Disturb. Each row is shown only when its
// field is in the status (phones send no processor use; older versions
// send no uptime), and the tile only when there's something to show. Under
// the battery bar, its last 24 hours (BatteryChart).

import { Index, Show } from "solid-js";
import { peerName, state, type DeviceStatus, type Space } from "../../lib/core";
import { humanSize } from "../../lib/words";
import { t, tn } from "../../i18n";
import BatteryChart from "./BatteryChart";
import { Icon, type IconName } from "../../components/Icon";

/** One line: a label, an optional bar (percent full) and the value; the
 *  battery's has its graph under it. */
type Row = { icon: IconName; label: string; value: string; pct?: number; battery?: boolean };

export default function InfoTile(props: { node: string }) {
  const rows = () => rowsOf(state.status[props.node]);
  return (
    <Show when={rows().length}>
      <article class="tile">
        <h2>{t("info.title")}</h2>
        <p class="muted small">{t("info.hint", { name: peerName(props.node) })}</p>
        {/* A phone holding back heavy work (folder sync, photo backup). */}
        <Show when={state.status[props.node]?.saving}>
          <p class="pill" title={t("info.savingHint", { name: peerName(props.node) })}>
            <span class="dot" aria-hidden="true" />
            {t("info.saving")}
          </p>
        </Show>
        <dl class="info-rows">
          {/* By place, not by object: a new status updates the rows in
              place, so the battery graph isn't rebuilt each time. */}
          <Index each={rows()}>
            {(r) => (
              <div class="info-row">
                <dt class="info-label">
                  <Icon name={r().icon} size={18} class="ctl-icon" />
                  {r().label}
                </dt>
                <dd class="small">{r().value}</dd>
                {/* The bar repeats the value above (hidden from screen
                    readers); the battery graph has its own summary. In a
                    <dd> so the list stays valid. */}
                <Show when={r().pct !== undefined || r().battery}>
                  <dd class="info-extra">
                    <Show when={r().pct !== undefined}>
                      <div class="progress" aria-hidden="true">
                        <span style={{ width: `${r().pct}%` }} />
                      </div>
                    </Show>
                    <Show when={r().battery}>
                      <BatteryChart node={props.node} />
                    </Show>
                  </dd>
                </Show>

              </div>
            )}
          </Index>
        </dl>
      </article>
    </Show>
  );
}

function rowsOf(st: DeviceStatus | undefined): Row[] {
  if (!st) return [];
  const rows: Row[] = [];
  if (st.battery !== undefined) {
    const level = st.battery;
    rows.push({
      icon: "battery",
      label: t("info.battery"),
      value: st.charging ? t("info.batteryCharging", { level }) : t("info.batteryLevel", { level }),
      pct: level,
      battery: true,
    });
  }
  // Disk and memory bars show how full they are.
  const space = (icon: IconName, label: string, s: Space | undefined) => {
    if (!s) return;
    rows.push({
      icon,
      label,
      value: t("info.free", { free: humanSize(s.free), total: humanSize(s.total) }),
      pct: Math.round(((s.total - s.free) / s.total) * 100),
    });
  };
  space("storage", t("info.storage"), st.storage);
  space("memory", t("info.memory"), st.ram);
  if (st.cpu !== undefined) rows.push({ icon: "cpu", label: t("info.cpu"), value: t("info.cpuBusy", { pct: st.cpu }), pct: st.cpu });
  if (st.uptimeS !== undefined) {
    // It answered at `ts`: count the time since then too.
    const secs = st.uptimeS + Math.max(0, Math.round((Date.now() - st.ts) / 1000));
    rows.push({ icon: "clock", label: t("info.uptime"), value: uptimeText(secs) });
  }
  if (st.dnd !== undefined) rows.push({ icon: "moon", label: t("info.dnd"), value: st.dnd ? t("info.dndOn") : t("info.dndOff") });
  return rows;
}

/** 300 -> "5 minutes", 12000 -> "3 h 20 min", 190000 -> "2 days, 4 h". */
function uptimeText(secs: number): string {
  const mins = Math.floor(secs / 60);
  const hours = Math.floor(mins / 60);
  const days = Math.floor(hours / 24);
  if (days > 0) return tn("info.upDays", days, { h: hours % 24 });
  if (hours > 0) return t("info.upHours", { h: hours, m: mins % 60 });
  return tn("info.upMinutes", mins);
}
