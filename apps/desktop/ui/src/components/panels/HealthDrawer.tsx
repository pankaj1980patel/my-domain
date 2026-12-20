// Health (drawer): the health lines for this device with their fixes, and
// Run check. Same report (lib/health.ts) and rows (HealthRow) as Health.

import { For, Show } from "solid-js";
import { report, runHealth, running } from "../../lib/health";
import { HealthRow } from "../../screens/Health";
import { Icon } from "../Icon";
import { panelNav } from "./nav";
import { t } from "../../i18n";

export default function HealthDrawer(props: { node: string; onClose: () => void }) {
  const checks = () => report()?.checks.filter((c) => c.node_id === props.node) ?? [];
  const problems = () => checks().filter((c) => c.level === "bad" || c.level === "warn");
  return (
    <div class="rp-health">
      <div class="row rp-health-head">
        <Icon name={problems().length ? "alert" : "verify"} tone={problems().length ? "amber" : "green"} size={18} />
        <strong>{problems().length ? t("dash.healthBad") : t("dash.healthGood")}</strong>
        <button class="btn btn-soft btn-sm rp-run" disabled={running()} onClick={() => runHealth(true)}>
          {running() ? t("health.running") : t("dash.runCheck")}
        </button>
      </div>
      <Show when={checks().length} fallback={<p class="muted small rp-note">{t("rpanel.noChecks")}</p>}>
        <ul class="health-list">
          <For each={checks()}>{(c) => <HealthRow check={c} nav={panelNav()} />}</For>
        </ul>
      </Show>
    </div>
  );
}
