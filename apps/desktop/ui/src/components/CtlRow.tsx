// One control row of a device card (Find & control): an icon, what it is
// (with an optional line under it), and its control on the right. Every row
// of those cards uses it, so they line up and read the same way.

import { Show, type JSX } from "solid-js";
import { Icon, type IconName } from "./Icon";

export function CtlRow(props: {
  icon: IconName;
  label: JSX.Element;
  hint?: JSX.Element;
  children?: JSX.Element;
  /** The control takes the row's full width under the label (sliders). */
  wide?: boolean;
}) {
  return (
    <div class="ctl-row" classList={{ "ctl-wide": props.wide }}>
      <Icon name={props.icon} size={18} class="ctl-icon" />
      <span class="ctl-text">
        <span class="ctl-label">{props.label}</span>
        <Show when={props.hint}>
          <span class="ctl-hint">{props.hint}</span>
        </Show>
      </span>
      <div class="ctl-ctrl">{props.children}</div>
    </div>
  );
}

/** A row that is one switch: the whole row toggles it. */
export function CtlSwitch(props: {
  icon: IconName;
  label: JSX.Element;
  hint?: JSX.Element;
  checked: boolean;
  disabled?: boolean;
  title?: string;
  onChange: (on: boolean) => void;
}) {
  return (
    <label class="ctl-row ctl-switch" classList={{ "is-disabled": props.disabled }} title={props.title}>
      <Icon name={props.icon} size={18} class="ctl-icon" />
      <span class="ctl-text">
        <span class="ctl-label">{props.label}</span>
        <Show when={props.hint}>
          <span class="ctl-hint">{props.hint}</span>
        </Show>
      </span>
      <span class="ctl-ctrl">
        <input
          type="checkbox"
          role="switch"
          checked={props.checked}
          disabled={props.disabled}
          onChange={(e) => props.onChange(e.currentTarget.checked)}
        />
      </span>
    </label>
  );
}
