// Now playing and media controls (backend `media_ctl.rs`, mdcore
// `features::media`): what plays on another of your devices (artwork,
// title, artist, app, where it is) with previous / play-pause / next, a
// seek bar and its volume, and which app to show when several play. While
// the tile is open it asks the device to keep it posted (`media_watch`
// every few minutes); the position runs on here between updates. A device
// whose app is older shows what plays, without controls.

import { createMemo, createSignal, For, onCleanup, onMount, Show } from "solid-js";
import { clock, mediaCommand, peerName, positionAt, runAction, state, watchMedia } from "../../lib/core";
import { toast } from "../../components/ui";
import { friendlyError } from "../../lib/words";
import { t } from "../../i18n";
import { HelpLink } from "../../help/HelpLink";
import { Icon } from "../../components/Icon";

/** How often to ask to stay posted (the device keeps a watcher 10 min). */
const WATCH_EVERY_MS = 4 * 60_000;

export default function NowPlayingTile(props: { node: string }) {
  const name = () => peerName(props.node);
  const p = () => state.playing[props.node];
  const controls = () => !!state.status[props.node]?.mediaCtl;
  const [tick, setTick] = createSignal(Date.now());
  // While dragging the seek bar: where it is (the position doesn't jump back).
  const [dragging, setDragging] = createSignal<number | null>(null);

  onMount(() => {
    if (controls()) watchMedia(props.node);
    const watch = setInterval(() => controls() && watchMedia(props.node), WATCH_EVERY_MS);
    const clockTick = setInterval(() => setTick(Date.now()), 1000);
    onCleanup(() => {
      clearInterval(watch);
      clearInterval(clockTick);
    });
  });

  const pos = createMemo(() => {
    const cur = p();
    return cur ? positionAt(cur, tick()) : undefined;
  });
  const shownPos = () => dragging() ?? pos() ?? 0;
  // While dragging the volume bar: the level it is at.
  const [volDrag, setVolDrag] = createSignal<number | null>(null);
  const st = () => state.status[props.node];
  const canMute = () => !!st()?.actions.includes("mute");
  const volume = () => volDrag() ?? p()?.volume ?? st()?.volume;
  // The level as a percent, when the scale is known (a phone's is its own).
  const volumeText = () => {
    const v = volume();
    const max = p()?.volumeMax;
    if (v === undefined) return t("media.volume");
    return t("media.volumeNow", { level: max ? Math.round((v * 100) / max) : v });
  };
  // Beside the bar: just the percent ("40%"), as the words are in its label.
  const volumeShort = () => volumeText().replace(/^\D+/, "");
  const muted = () => !!st()?.muted || volume() === 0;
  const mute = () =>
    runAction(props.node, "mute", { on: !st()?.muted }).catch((e) => toast(friendlyError(e), "error"));
  const cmd = (action: string, value?: number, session?: string) =>
    void mediaCommand(props.node, action, value, session);

  return (
    <article class="tile now-playing">
      <h2>
        {t("media.title")}
        <HelpLink topic="audio" />
      </h2>
      <Show
        when={p()}
        fallback={
          <div class="row np-head">
            <div class="np-art np-art-empty" aria-hidden="true">
              <Icon name="music" size={28} />
            </div>
            <p class="muted small">{t("media.nothing", { device: name() })}</p>
          </div>
        }
      >
        {(cur) => (
          <>
            <div class="row np-head">
              <Show
                when={cur().art}
                fallback={
                  <div class="np-art np-art-empty" aria-hidden="true">
                    <Icon name="music" size={28} />
                  </div>
                }
              >
                <img class="np-art" src={cur().art} alt={t("media.art", { title: cur().title })} />
              </Show>
              <div class="np-text">
                <strong class="np-title">{cur().title}</strong>
                <Show when={cur().artist}>
                  <span class="small">{cur().artist}</span>
                </Show>
                <span class="muted small row np-app">
                  <Show when={cur().icon}>
                    <img class="np-icon" src={cur().icon} alt="" />
                  </Show>
                  {cur().playing
                    ? t("media.playingIn", { app: cur().app ?? name() })
                    : t("media.pausedIn", { app: cur().app ?? name() })}
                </span>
              </div>
            </div>

            <Show when={controls() && cur().duration}>
              <div class="np-seek">
                <input
                  type="range"
                  min="0"
                  max={cur().duration}
                  step="1000"
                  value={shownPos()}
                  disabled={cur().canSeek === false}
                  aria-label={t("media.seek")}
                  aria-valuetext={clock(shownPos())}
                  onInput={(e) => setDragging(Number(e.currentTarget.value))}
                  onChange={async (e) => {
                    const to = Number(e.currentTarget.value);
                    // Stay where it was dropped until the device has the command.
                    await mediaCommand(props.node, "seek", to, cur().session);
                    setDragging(null);
                  }}
                />
                <div class="row small muted np-times">
                  <span>{clock(shownPos())}</span>
                  <span>{clock(cur().duration ?? 0)}</span>
                </div>
              </div>
            </Show>
          </>
        )}
      </Show>

      <Show
        when={controls()}
        fallback={
          <p class="muted small row np-note">
            <Icon name="info" size={14} /> {t("media.olderApp", { device: name() })}
          </p>
        }
      >
        <div class="row np-buttons" role="group" aria-label={t("media.controls")}>
          <button
            class="btn btn-soft np-skip"
            disabled={p()?.canPrev === false}
            aria-label={t("media.previous")}
            title={t("media.previous")}
            onClick={() => cmd("previous", undefined, p()?.session)}
          >
            <Icon name="skip-back" size={18} />
          </button>
          <button
            class="btn btn-primary np-play"
            aria-label={p()?.playing ? t("media.pause") : t("media.play")}
            title={p()?.playing ? t("media.pause") : t("media.play")}
            onClick={() => cmd(p()?.playing ? "pause" : "play", undefined, p()?.session)}
          >
            <Icon name={p()?.playing ? "pause" : "play"} size={20} />
          </button>
          <button
            class="btn btn-soft np-skip"
            disabled={p()?.canNext === false}
            aria-label={t("media.next")}
            title={t("media.next")}
            onClick={() => cmd("next", undefined, p()?.session)}
          >
            <Icon name="skip-forward" size={18} />
          </button>
        </div>

        <Show
          when={!st()?.volumeFixed}
          fallback={
            <p class="muted small row np-note">
              <Icon name="info" size={14} /> {t("media.volumeFixed")}
            </p>
          }
        >
          <div class="row small np-volume">
            <button
              class="btn btn-ghost btn-sm"
              aria-label={t("media.volumeDown")}
              title={t("media.volumeDown")}
              onClick={() => cmd("volume_down")}
            >
              <Icon name={muted() ? "volume-x" : "volume-low"} size={18} />
            </button>
            <Show when={p()?.volumeMax} fallback={<span class="muted np-vol-text" style={{ flex: "1 1 auto" }}>{volumeText()}</span>}>
              <input
                type="range"
                min="0"
                max={p()?.volumeMax}
                step="1"
                value={volume() ?? 0}
                aria-label={t("media.volume")}
                aria-valuetext={volumeText()}
                onInput={(e) => setVolDrag(Number(e.currentTarget.value))}
                onChange={async (e) => {
                  await mediaCommand(props.node, "volume_set", Number(e.currentTarget.value));
                  setVolDrag(null);
                }}
              />
              <span class="muted np-vol-text">{volumeShort()}</span>
            </Show>
            <button
              class="btn btn-ghost btn-sm"
              aria-label={t("media.volumeUp")}
              title={t("media.volumeUp")}
              onClick={() => cmd("volume_up")}
            >
              <Icon name="speaker" size={18} />
            </button>
            <Show when={canMute()}>
              <button
                class="btn btn-ghost btn-sm"
                aria-pressed={!!st()?.muted}
                aria-label={st()?.muted ? t("control.unmute") : t("control.mute")}
                title={st()?.muted ? t("control.unmute") : t("control.mute")}
                onClick={mute}
              >
                <Icon name="volume-x" size={18} />
              </button>
            </Show>
          </div>
          <Show when={st()?.audioBlocked}>
            <p class="muted small row np-note">
              <Icon name="info" size={14} /> {t("media.volumeBlocked")}
            </p>
          </Show>
        </Show>

        <Show when={(p()?.sessions.length ?? 0) > 1}>
          <label class="row small np-sessions">
            <Icon name="music" size={16} />
            <span class="muted">{t("media.session")}</span>
            <select onChange={(e) => cmd("session", undefined, e.currentTarget.value)}>
              <For each={p()?.sessions}>
                {(s) => (
                  <option value={s.id} selected={s.id === p()?.session}>
                    {(s.app ?? s.id) + (s.title ? " · " + s.title : "") + (s.playing ? " (" + t("media.playingMark") + ")" : "")}
                  </option>
                )}
              </For>
            </select>
          </label>
        </Show>
      </Show>
    </article>
  );
}
