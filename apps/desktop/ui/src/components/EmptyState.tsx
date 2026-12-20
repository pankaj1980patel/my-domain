// The one empty state: an icon, a short title (six words at most) and at
// most one button. `children` can replace the button (e.g. a menu button).

import { Show, type JSX } from "solid-js";
import { Icon, type IconName } from "./Icon";

export function EmptyState(props: {
  icon: IconName;
  title: string;
  /** One short sentence saying what to do or what this is. */
  body?: string;
  action?: { label: string; icon?: IconName; onClick: () => void };
  children?: JSX.Element;
}) {
  return (
    <div class="empty-state" role="status">
      <span class="empty-state-icon" aria-hidden="true">
        <Icon name={props.icon} size={32} />
      </span>
      <h2 class="empty-state-title">{props.title}</h2>
      <Show when={props.body}>
        <p class="empty-state-body muted">{props.body}</p>
      </Show>
      <Show when={props.action}>
        {(a) => (
          <button type="button" class="btn btn-primary" onClick={() => a().onClick()}>
            <Show when={a().icon}>{(i) => <Icon name={i()} size={18} />}</Show>
            {a().label}
          </button>
        )}
      </Show>
      {props.children}
    </div>
  );
}
