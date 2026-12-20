// One accessible panel primitive for popovers, side drawers and dialogs
// (design guide §7: card surface over a dark scrim, subtle border, stronger
// elevation, buttons on raised surfaces). Focus stays inside (trapTab), Esc
// or a click on the scrim closes it, and focus goes back to the opener.

import { createEffect, createSignal, createUniqueId, onCleanup, Show, type JSX } from "solid-js";
import { Portal } from "solid-js/web";
import { focusables, rememberFocus, trapTab } from "../../lib/a11y";
import { t } from "../../i18n";
import { Icon } from "../Icon";

export type PanelKind = "popover" | "drawer" | "dialog";

const GAP = 8;
const MARGIN = 12;

export function Panel(p: {
  kind: PanelKind;
  open: boolean;
  onClose: () => void;
  title: string;
  anchor?: HTMLElement;
  children: JSX.Element;
}) {
  return (
    <Show when={p.open}>
      <PanelBody {...p} />
    </Show>
  );
}

function PanelBody(p: {
  kind: PanelKind;
  onClose: () => void;
  title: string;
  anchor?: HTMLElement;
  children: JSX.Element;
}) {
  const titleId = createUniqueId();
  let box: HTMLDivElement | undefined;
  const [pos, setPos] = createSignal<JSX.CSSProperties>({});

  // Where a popover goes: under its anchor, flipped above when it doesn't
  // fit, kept inside the window sideways.
  const place = () => {
    if (p.kind !== "popover" || !p.anchor || !box) return;
    const a = p.anchor.getBoundingClientRect();
    const w = box.offsetWidth;
    const h = box.offsetHeight;
    let top = a.bottom + GAP;
    if (top + h > innerHeight - MARGIN && a.top - GAP - h >= MARGIN) top = a.top - GAP - h;
    top = Math.max(MARGIN, Math.min(top, innerHeight - h - MARGIN));
    const left = Math.max(MARGIN, Math.min(a.left + a.width / 2 - w / 2, innerWidth - w - MARGIN));
    setPos({ top: `${top}px`, left: `${left}px` });
  };

  const restore = rememberFocus();
  const opener = p.anchor;
  createEffect(() => {
    // Once on the page: place it, then focus the first control.
    requestAnimationFrame(() => {
      place();
      (focusables(box)[0] ?? box)?.focus();
    });
  });
  const onKey = (e: KeyboardEvent) => {
    if (!box) return;
    if (e.key === "Escape") {
      e.preventDefault();
      e.stopPropagation();
      p.onClose();
    } else trapTab(e, box);
  };
  document.addEventListener("keydown", onKey, true);
  addEventListener("resize", place);
  onCleanup(() => {
    document.removeEventListener("keydown", onKey, true);
    removeEventListener("resize", place);
    // The opener (or what had focus), once the panel is gone.
    if (opener?.isConnected) opener.focus();
    else restore();
  });

  return (
    <Portal>
      <div class={`panel-layer panel-${p.kind}`}>
        <div class="panel-scrim" onClick={() => p.onClose()} aria-hidden="true" />
        <div
          ref={box}
          class="panel-box"
          role="dialog"
          aria-modal={p.kind === "popover" ? undefined : "true"}
          aria-labelledby={titleId}
          tabindex="-1"
          style={pos()}
        >
          <header class="panel-head">
            <h2 id={titleId}>{p.title}</h2>
            <button type="button" class="btn btn-ghost btn-icon" aria-label={t("panel.close")} title={t("panel.close")} onClick={() => p.onClose()}>
              <Icon name="close" size={18} />
            </button>
          </header>
          <div class="panel-body">{p.children}</div>
        </div>
      </div>
    </Portal>
  );
}
