// "Mute this computer while it plays on <phone>" (backend `mute_here.rs`):
// a switch per phone, remembered. The speakers here go quiet while this
// computer's sound plays on that phone and come back when it stops (also
// after a crash, at the next start). Not offered on Windows, or where
// muting would silence the phone too.

import { createSignal, onCleanup, onMount } from "solid-js";
import { listen } from "@tauri-apps/api/event";
import { commands, type MuteHere as MuteHereState } from "../bindings";
import { friendlyError } from "../lib/words";
import { toast } from "./ui";
import { t } from "../i18n";
import { CtlSwitch } from "./CtlRow";

/** Why it can't, in words. */
export function whyText(why: string | null | undefined): string {
  if (why === "windows") return t("muteHere.windows");
  if (why === "silences") return t("muteHere.silences");
  return why ?? "";
}

export function MuteHere(props: { node: string; name: string }) {
  const [st, setSt] = createSignal<MuteHereState | null>(null);
  const refresh = () => commands.muteHere(props.node).then(setSt, () => {});
  let unlisten: (() => void) | undefined;
  onMount(async () => {
    refresh();
    unlisten = await listen("mute-here", refresh);
  });
  onCleanup(() => unlisten?.());
  const toggle = async (on: boolean) => {
    const r = await commands.setMuteHere(props.node, on);
    if (r.status === "error") toast(friendlyError(r.error), "error");
    refresh();
  };
  return (
    <CtlSwitch
      icon="volume-x"
      label={t("muteHere.label", { name: props.name })}
      hint={st()?.why ? whyText(st()?.why) : st()?.active ? <span aria-live="polite">{t("muteHere.active")}</span> : undefined}
      checked={!!st()?.on}
      disabled={st()?.supported === false}
      onChange={toggle}
    />
  );
}
