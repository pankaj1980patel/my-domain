// Now playing (popover): title, where, previous / play-pause / next and the
// volume. Same data (state.playing) and commands as NowPlayingTile.

import { onCleanup, onMount, Show } from "solid-js";
import { mediaCommand, peerName, state, watchMedia } from "../../lib/core";
import { linkStateOf } from "../ui";
import { t } from "../../i18n";
import { Icon } from "../Icon";
import VolumePanel from "./VolumePanel";

export default function MediaPanel(props: { node: string; onClose: () => void }) {
  const p = () => state.playing[props.node];
  const online = () => ["direct", "relay"].includes(linkStateOf(props.node));
  const controls = () => online() && !!state.status[props.node]?.mediaCtl;
  onMount(() => {
    if (controls()) watchMedia(props.node);
    const id = setInterval(() => controls() && watchMedia(props.node), 4 * 60_000);
    onCleanup(() => clearInterval(id));
  });
  const cmd = (a: string) => void mediaCommand(props.node, a, undefined, p()?.session);
  return (
    <div class="rp-media">
      <Show
        when={p()}
        fallback={
          <p class="muted small row rp-note">
            <Icon name="music" size={16} /> {t("media.nothing", { device: peerName(props.node) })}
          </p>
        }
      >
        {(cur) => (
          <div class="row rp-np">
            <Show when={cur().art} fallback={<div class="np-art np-art-empty rp-art" aria-hidden="true"><Icon name="music" size={22} /></div>}>
              <img class="np-art rp-art" src={cur().art} alt={t("media.art", { title: cur().title })} />
            </Show>
            <div class="rp-np-text">
              <strong class="rp-title">{cur().title}</strong>
              <Show when={cur().artist}>
                <span class="small">{cur().artist}</span>
              </Show>
              <span class="muted small">
                {cur().playing ? t("media.playingIn", { app: cur().app ?? peerName(props.node) }) : t("media.pausedIn", { app: cur().app ?? peerName(props.node) })}
              </span>
            </div>
          </div>
        )}
      </Show>
      <div class="row rp-buttons" role="group" aria-label={t("media.controls")}>
        <button class="btn btn-soft btn-icon" disabled={!controls() || p()?.canPrev === false} aria-label={t("media.previous")} title={t("media.previous")} onClick={() => cmd("previous")}>
          <Icon name="skip-back" size={18} />
        </button>
        <button
          class="btn btn-primary btn-icon"
          disabled={!controls()}
          aria-label={p()?.playing ? t("media.pause") : t("media.play")}
          title={p()?.playing ? t("media.pause") : t("media.play")}
          onClick={() => cmd(p()?.playing ? "pause" : "play")}
        >
          <Icon name={p()?.playing ? "pause" : "play"} size={20} />
        </button>
        <button class="btn btn-soft btn-icon" disabled={!controls() || p()?.canNext === false} aria-label={t("media.next")} title={t("media.next")} onClick={() => cmd("next")}>
          <Icon name="skip-forward" size={18} />
        </button>
      </div>
      <VolumePanel node={props.node} onClose={props.onClose} />
    </div>
  );
}
