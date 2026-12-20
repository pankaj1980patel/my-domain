// Volume (popover): the slider and mute of NowPlayingTile, with the same
// commands (mediaCommand volume_set / volume_up / volume_down, runAction mute).

import { createSignal, Show } from "solid-js";
import { mediaCommand, peerName, runAction, state } from "../../lib/core";
import { linkStateOf, toast } from "../ui";
import { friendlyError } from "../../lib/words";
import { t } from "../../i18n";
import { Icon } from "../Icon";

export default function VolumePanel(props: { node: string; onClose: () => void }) {
  const st = () => state.status[props.node];
  const p = () => state.playing[props.node];
  const [drag, setDrag] = createSignal<number | null>(null);
  const online = () => ["direct", "relay"].includes(linkStateOf(props.node));
  const controls = () => online() && !!st()?.mediaCtl;
  const volume = () => drag() ?? p()?.volume ?? st()?.volume;
  const max = () => p()?.volumeMax;
  const pct = () => {
    const v = volume();
    if (v === undefined) return undefined;
    return max() ? Math.round((v * 100) / max()!) : v;
  };
  const muted = () => !!st()?.muted || volume() === 0;
  const canMute = () => online() && !!st()?.actions.includes("mute");
  const mute = () => runAction(props.node, "mute", { on: !st()?.muted }).catch((e) => toast(friendlyError(e), "error"));
  const cmd = (a: string) => void mediaCommand(props.node, a);
  return (
    <div class="rp-volume">
      <Show when={online()} fallback={<p class="muted small rp-note">{t("rpanel.offline", { name: peerName(props.node) })}</p>}>
        <Show when={!st()?.volumeFixed} fallback={<p class="muted small rp-note">{t("media.volumeFixed")}</p>}>
          <div class="row rp-vol-row">
            <button class="btn btn-soft btn-icon" disabled={!controls()} aria-label={t("media.volumeDown")} title={t("media.volumeDown")} onClick={() => cmd("volume_down")}>
              <Icon name={muted() ? "volume-x" : "volume-low"} size={18} />
            </button>
            <Show
              when={max()}
              fallback={<span class="rp-vol-text">{pct() !== undefined ? t("media.volumeNow", { level: pct()! }) : t("media.volume")}</span>}
            >
              <input
                type="range"
                class="rp-slider"
                min="0"
                max={max()}
                step="1"
                value={volume() ?? 0}
                disabled={!controls()}
                aria-label={t("media.volume")}
                aria-valuetext={t("media.volumeNow", { level: pct() ?? 0 })}
                onInput={(e) => setDrag(Number(e.currentTarget.value))}
                onChange={async (e) => {
                  await mediaCommand(props.node, "volume_set", Number(e.currentTarget.value));
                  setDrag(null);
                }}
              />
              <span class="muted small rp-vol-pct">{pct()}%</span>
            </Show>
            <button class="btn btn-soft btn-icon" disabled={!controls()} aria-label={t("media.volumeUp")} title={t("media.volumeUp")} onClick={() => cmd("volume_up")}>
              <Icon name="speaker" size={18} />
            </button>
          </div>
          <Show when={canMute()}>
            <button class="btn btn-soft rp-mute" aria-pressed={!!st()?.muted} onClick={mute}>
              <Icon name="volume-x" size={16} />
              {st()?.muted ? t("control.unmute") : t("control.mute")}
            </button>
          </Show>
          <Show when={!controls()}>
            <p class="muted small rp-note">{t("media.olderApp", { device: peerName(props.node) })}</p>
          </Show>
          <Show when={st()?.audioBlocked}>
            <p class="muted small rp-note">{t("media.volumeBlocked")}</p>
          </Show>
        </Show>
      </Show>
    </div>
  );
}
