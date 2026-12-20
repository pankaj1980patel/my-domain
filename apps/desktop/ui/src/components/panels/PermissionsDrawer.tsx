// Permissions (drawer): what this device may do on this computer (the
// switches of PermissionsTile) and the permission lines of the health check
// for it, each with its fix button (HealthRow).

import { For, Show } from "solid-js";
import { PermissionsTile } from "../PeerPermissions";
import { HealthRow } from "../../screens/Health";
import { deviceProblems } from "../../lib/health";
import { panelNav } from "./nav";
import { t } from "../../i18n";

export default function PermissionsDrawer(props: { node: string; onClose: () => void }) {
  const lines = () => deviceProblems(props.node).filter((c) => c.id === "permission" || c.id === "allowed");
  return (
    <div class="rp-perms">
      <PermissionsTile node={props.node} />
      <Show when={lines().length}>
        <h3 class="rp-sub">{t("rpanel.needsGrant")}</h3>
        <ul class="health-list">
          <For each={lines()}>{(c) => <HealthRow check={c} nav={panelNav()} />}</For>
        </ul>
      </Show>
    </div>
  );
}
