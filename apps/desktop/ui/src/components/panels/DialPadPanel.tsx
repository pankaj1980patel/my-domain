// Dial pad (drawer). A phone (it shares its call log): the Calls card of
// PhoneTiles itself (dial pad, call button, recent calls), without its frame.
// A device that only lists the `dial` action (no phone data): just the
// number field, the keypad (Keypad of CallOverlay) and Call (callNumber), with
// no recent calls.

import { createSignal, Show } from "solid-js";
import { PhoneCallsTile, callNumber } from "../../screens/device/PhoneTiles";
import { Keypad } from "../CallOverlay";
import { linkStateOf } from "../ui";
import { peerName, state } from "../../lib/core";
import { Icon } from "../Icon";
import { t } from "../../i18n";

export default function DialPadPanel(props: { node: string; onClose: () => void }) {
  const online = () => ["direct", "relay"].includes(linkStateOf(props.node));
  const [number, setNumber] = createSignal("");
  return (
    <div class="rp-dialpad">
      <Show when={online()} fallback={<p class="muted small rp-note">{t("rpanel.offline", { name: peerName(props.node) })}</p>}>
        <Show
          when={state.status[props.node]?.phoneData}
          fallback={
            <form
              class="rp-dial"
              onSubmit={(e) => {
                e.preventDefault();
                void callNumber(props.node, number());
              }}
            >
              <input
                type="tel"
                inputmode="tel"
                class="rp-dial-input"
                aria-label={t("calls.number")}
                placeholder={t("phone.enterNumber")}
                value={number()}
                onInput={(e) => setNumber(e.currentTarget.value)}
              />
              <Keypad id="rp-dial-keys" onKey={(k) => setNumber(number() + k)} />
              <button class="btn btn-primary" type="submit" disabled={!number().trim()}>
                <Icon name="phone" size={18} />
                {t("phone.call")}
              </button>
            </form>
          }
        >
          <PhoneCallsTile node={props.node} />
        </Show>
      </Show>
    </div>
  );
}
