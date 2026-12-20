// Panels: small, accessible sheets opened by id for a device from any
// screen. `openPanel("volume", node, button)`; PanelHost (mounted once in
// App.tsx) draws the open one.

import { createComponent, createSignal, type Component, type JSX } from "solid-js";
import type { PanelId } from "../../lib/deviceFeatures";
import { peerName } from "../../lib/core";
import { t, type Key } from "../../i18n";
import { Panel, type PanelKind } from "./Panel";
import VolumePanel from "./VolumePanel";
import MediaPanel from "./MediaPanel";
import DialPadPanel from "./DialPadPanel";
import PermissionsDrawer from "./PermissionsDrawer";
import DetailsDrawer from "./DetailsDrawer";
import HealthDrawer from "./HealthDrawer";
import "../../styles/panels.css";

export { Panel, type PanelKind } from "./Panel";
export { setPanelNav } from "./nav";

export const PANELS: Record<PanelId, Component<{ node: string; onClose: () => void }>> = {
  volume: VolumePanel,
  media: MediaPanel,
  dialpad: DialPadPanel,
  permissions: PermissionsDrawer,
  details: DetailsDrawer,
  health: HealthDrawer,
};

const KIND: Record<PanelId, PanelKind> = {
  volume: "popover",
  media: "popover",
  dialpad: "drawer",
  permissions: "drawer",
  details: "drawer",
  health: "drawer",
};

const [current, setCurrent] = createSignal<{ id: PanelId; node: string; anchor?: HTMLElement }>();

/** Open panel `id` for device `node`; a popover sits by `anchor`, and focus
 *  returns to it on close. One panel at a time. */
export function openPanel(id: PanelId, node: string, anchor?: HTMLElement): void {
  setCurrent({ id, node, anchor: anchor ?? (document.activeElement as HTMLElement | undefined) });
}

export function closePanel(): void {
  setCurrent(undefined);
}

/** Mount once (App.tsx): draws the open panel. */
export function PanelHost(): JSX.Element {
  return (() => {
    const c = current();
    if (!c) return null;
    return createComponent(Panel, {
      kind: KIND[c.id],
      open: true,
      onClose: closePanel,
      title: t(`rpanel.title.${c.id}` as Key, { name: peerName(c.node) }),
      anchor: c.anchor,
      get children() {
        return createComponent(PANELS[c.id], { node: c.node, onClose: closePanel });
      },
    });
  }) as unknown as JSX.Element;
}

// Mock mode only: open panels from the console, `__openPanel("volume", node)`.
if (import.meta.env.MODE === "mock") {
  (window as unknown as { __openPanel: typeof openPanel }).__openPanel = openPanel;
}
