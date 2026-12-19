// Wake: the one way to reach a device that's asleep or offline, from any
// screen. It connects, which pushes the device awake (mdcore's connect
// ladder sends the push), and, for a computer that may be woken over the
// network, sends the Wake-on-LAN packet too. A toast says what's happening
// ("Waking I2405 via push…") and when it's connected; `then` runs once it
// is (e.g. "Wake I2405 and view screen").

import { createSignal } from "solid-js";
import { commands } from "../bindings";
import { connect, peerName, state } from "./core";
import { isLive } from "./words";
import { linkStateOf, toast } from "../components/ui";
import { t } from "../i18n";

/** How long it waits for the device to come online. */
const WAIT_MS = 60_000;
/** How often it tries again meanwhile. */
const RETRY_MS = 10_000;

const [wakingSet, setWakingSet] = createSignal<ReadonlySet<string>>(new Set());
/** Is a wake for `node` running here? */
export const isWaking = (node: string) => wakingSet().has(node);
const mark = (node: string, on: boolean) =>
  setWakingSet((s) => {
    const n = new Set(s);
    if (on) n.add(node);
    else n.delete(node);
    return n;
  });

/** Reachable now? */
export const isOnlineNow = (node: string) => isLive(linkStateOf(node));

/** Wake `node`, then run `then` once it's online. Already online: `then`
 *  runs at once. */
export async function wake(node: string, then?: () => void): Promise<boolean> {
  if (isOnlineNow(node)) {
    then?.();
    return true;
  }
  const name = peerName(node);
  if (isWaking(node)) return false;
  mark(node, true);
  toast(t("wake.viaPush", { name }), "info");
  // A computer that said it may be woken over the network: the packet too.
  commands.canWake(node).then(
    (can) => {
      if (can) commands.wakeDevice(node).catch(() => {});
    },
    () => {},
  );
  connect(node).catch(() => {});
  const ok = await new Promise<boolean>((done) => {
    const started = Date.now();
    const retry = setInterval(() => {
      const s = linkStateOf(node);
      if (s !== "connecting" && s !== "waking") connect(node).catch(() => {});
    }, RETRY_MS);
    const check = setInterval(() => {
      if (isOnlineNow(node)) finish(true);
      else if (Date.now() - started > WAIT_MS) finish(false);
    }, 250);
    const finish = (r: boolean) => {
      clearInterval(retry);
      clearInterval(check);
      done(r);
    };
  });
  mark(node, false);
  if (ok) {
    toast(t("wake.connected", { name }), "ok");
    then?.();
  } else {
    toast(t(state.presence[node]?.state === "asleep" ? "wake.stillAsleep" : "wake.noAnswerPush", { name }), "error");
  }
  return ok;
}
