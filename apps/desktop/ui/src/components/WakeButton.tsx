// Wake as a button, on any screen where a device isn't online: a push
// (and the network wake-up for a computer that allows it, lib/wake.ts),
// "Waking…" with a spinner while it runs, then `then` once it's online.

import { Show } from "solid-js";
import { peerName } from "../lib/core";
import { isWaking, wake } from "../lib/wake";
import { Icon } from "./Icon";
import { t } from "../i18n";

/** Wake, with "Waking…" while it runs (any device that isn't online). */
export function WakeButton(props: { node: string; label?: string; then?: () => void; class?: string }) {
  return (
    <button
      class={props.class ?? "btn btn-sm btn-soft wake-btn"}
      disabled={isWaking(props.node)}
      aria-busy={isWaking(props.node)}
      title={t("wake.hintPush", { name: peerName(props.node) })}
      onClick={() => wake(props.node, props.then)}
    >
      <Show when={isWaking(props.node)} fallback={<Icon name="connect" size={16} />}>
        <span class="wake-spin" aria-hidden="true" />
      </Show>
      <span class="btn-label">{isWaking(props.node) ? t("wake.waking") : props.label ?? t("wake.button")}</span>
    </button>
  );
}

