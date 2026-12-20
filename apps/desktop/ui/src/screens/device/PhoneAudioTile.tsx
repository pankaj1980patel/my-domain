// The phone's media audio (music, videos, podcasts; never calls) on this
// computer's speakers (backend `phone_audio.rs`, mdcore
// `features::audio_share`). "Play this phone's audio here" asks the phone:
// its owner says yes there, then Android's own prompt. Or the phone starts
// it ("Play on <this computer>"): then this tile shows it playing. While it
// plays: the output, the volume, how it's going (buffered, underruns) and
// Stop. One phone at a time.

import { createSignal, For, onCleanup, onMount, Show } from "solid-js";
import { listen } from "@tauri-apps/api/event";
import { commands, type AudioOutputs, type PhoneAudioStatus } from "../../bindings";
import { peerName } from "../../lib/core";
import { friendlyError } from "../../lib/words";
import { toast } from "../../components/ui";
import { t } from "../../i18n";
import { HelpLink } from "../../help/HelpLink";
import { NearbyBadge } from "../../components/NearbyBadge";
import { AudioRouteBadge, AudioRoutePicker } from "../../components/AudioRoute";
import { Icon } from "../../components/Icon";
import { CtlRow } from "../../components/CtlRow";

export default function PhoneAudioTile(props: { node: string }) {
  const [st, setSt] = createSignal<PhoneAudioStatus | null>(null);
  const [outs, setOuts] = createSignal<AudioOutputs>({ outputs: [], default_output: null });
  const [stopped, setStopped] = createSignal<string | null>(null);
  const [busy, setBusy] = createSignal(false);
  const name = () => peerName(props.node);
  const mine = () => st()?.node === props.node;
  const other = () => !!st()?.node && st()?.node !== props.node;

  // Recent trouble: the dropouts and late pieces of the last ~10 s, from
  // the counts polled twice a second.
  let trail: number[] = [];
  // When it started catching up (it shows only if that lasts a moment).
  let bufSince = 0;
  const [volBefore, setVolBefore] = createSignal(100);
  const track = (s: PhoneAudioStatus) => {
    if (s.node !== props.node) {
      trail = [];
      bufSince = 0;
      return;
    }
    trail.push(s.underruns + s.late);
    if (trail.length > 20) trail.shift();
    if (s.state !== "buffering") bufSince = 0;
    else if (!bufSince) bufSince = Date.now();
  };
  const refresh = () =>
    commands.phoneAudioStatus().then((s) => {
      track(s);
      setSt(s);
    }, () => {});
  const refreshOutputs = () => commands.phoneAudioOutputs().then(setOuts, () => {});
  let poll: ReturnType<typeof setInterval> | undefined;
  let unlisten: (() => void) | undefined;
  onMount(async () => {
    refresh();
    refreshOutputs();
    // Started, stopped (here, on the phone, or the link went), playing.
    unlisten = await listen<PhoneAudioStatus>("phone-audio", (e) => {
      const was = mine();
      track(e.payload);
      setSt(e.payload);
      if (was && !e.payload.node && e.payload.error) setStopped(reason(e.payload.error));
      if (e.payload.node === props.node) setStopped(null);
    });
    // How it's going: twice a second while it plays here.
    poll = setInterval(() => {
      if (mine()) refresh();
    }, 500);
  });
  onCleanup(() => {
    unlisten?.();
    if (poll) clearInterval(poll);
  });

  const start = async () => {
    setBusy(true);
    setStopped(null);
    const r = await commands.phoneAudioStart(props.node);
    setBusy(false);
    if (r.status === "error") toast(friendlyError(r.error), "error");
    refresh();
  };
  const stop = () => commands.phoneAudioStop().then(refresh);
  const setOutput = (v: string) => commands.phoneAudioSetOutput(v || null).then(refresh);
  // Why it stopped: a short code from the backend, or plain text.
  const reason = (code: string) =>
    ["stalled", "no_answer", "link_lost", "declined"].includes(code)
      ? t(`phoneAudio.err.${code}` as "phoneAudio.err.stalled", { name: name() })
      : friendlyError(code);
  const quality = () => {
    const s = st();
    if (!s || trail.length === 0) return "smooth";
    // Reading `st()` above keeps this following each poll.
    const recent = s.underruns + s.late - trail[0];
    return recent <= 0 ? "smooth" : recent <= 3 ? "gaps" : "choppy";
  };
  const muted = () => (st()?.volume ?? 100) === 0;
  const toggleMute = () => {
    if (muted()) setVolume(volBefore() || 100);
    else {
      setVolBefore(st()?.volume ?? 100);
      setVolume(0);
    }
  };
  const setVolume = (v: number) => {
    setSt((s) => (s ? { ...s, volume: v } : s));
    commands.phoneAudioSetVolume(v);
  };
  // A chosen output that isn't there now still shows, so the choice is kept.
  const outputs = () => {
    const list = outs().outputs;
    const o = st()?.output;
    return o && !list.includes(o) ? [o, ...list] : list;
  };
  const stateText = () => {
    const s = st();
    if (!s) return "";
    if (s.state === "waiting") return t("phoneAudio.waiting", { name: name() });
    if (s.state === "buffering" && bufSince && Date.now() - bufSince > 1500) return t("phoneAudio.buffering");
    return t("phoneAudio.playing", { name: name() });
  };

  return (
    <article class="tile">
      <h2>
        {t("phoneAudio.title")}
        <HelpLink topic="audio" />
      </h2>
      <p class="muted small">{t("phoneAudio.hint")}</p>
      <Show when={mine()}>
        <div class="phone-audio stack">
          <div class="row phone-audio-top">
            <p class="small" aria-live="polite">
              {stateText()}
            </p>
            <button class="btn btn-sm" onClick={stop}>
              <Icon name="close" />
              {st()?.state === "waiting" ? t("phoneAudio.cancel") : t("phoneAudio.stop")}
            </button>
          </div>
          <Show when={st()?.state !== "waiting"}>
            <p class={`small phone-audio-quality q-${quality()}`}>
              <Icon name={quality() === "smooth" ? "check" : "alert"} />
              {t(`phoneAudio.quality.${quality()}` as "phoneAudio.quality.smooth")}
            </p>
            <details class="small">
              <summary class="muted">{t("phoneAudio.details")}</summary>
              <p class="muted small phone-audio-stats">
                {t("phoneAudio.stats", {
                  ms: st()?.buffered_ms ?? 0,
                  khz: Math.round((st()?.rate ?? 0) / 100) / 10,
                  underruns: st()?.underruns ?? 0,
                })}
              </p>
              <p class="muted small phone-audio-stats">
                {t("phoneAudio.detailStats", {
                  target: st()?.target_ms ?? 0,
                  concealed: st()?.concealed_ms ?? 0,
                  recovered: st()?.recovered ?? 0,
                  plc: st()?.plc ?? 0,
                  late: st()?.late ?? 0,
                  ppm: st()?.drift_ppm ?? 0,
                })}
              </p>
              <p class="muted small">{t("phoneAudio.phoneVolume")}</p>
            </details>
          </Show>
          <NearbyBadge node={props.node} />
          <AudioRouteBadge node={props.node} />
          <CtlRow icon="speaker" label={t("phoneAudio.output")}>
            <select aria-label={t("phoneAudio.output")} onFocus={refreshOutputs} onChange={(e) => setOutput(e.currentTarget.value)}>
              <option value="" selected={!st()?.output}>
                {outs().default_output
                  ? t("phoneAudio.defaultNamed", { name: outs().default_output! })
                  : t("phoneAudio.default")}
              </option>
              <For each={outputs()}>
                {(d) => (
                  <option value={d} selected={st()?.output === d}>
                    {d}
                  </option>
                )}
              </For>
            </select>
          </CtlRow>
          <CtlRow icon={muted() ? "volume-x" : "volume-low"} label={t("phoneAudio.volume")}>
            <button
              class="btn btn-ghost btn-sm"
              aria-label={muted() ? t("phoneAudio.unmute") : t("phoneAudio.mute")}
              title={muted() ? t("phoneAudio.unmute") : t("phoneAudio.mute")}
              onClick={toggleMute}
            >
              <Icon name={muted() ? "volume-x" : "speaker"} />
            </button>
            <input
              class="ctl-range"
              type="range"
              min="0"
              max="100"
              step="1"
              aria-label={t("phoneAudio.volume")}
              value={st()?.volume ?? 100}
              onInput={(e) => setVolume(Number(e.currentTarget.value))}
            />
            <span class="small muted phone-audio-vol">{st()?.volume ?? 100}%</span>
          </CtlRow>
        </div>
      </Show>
      <Show when={other()}>
        <p class="muted small">{t("phoneAudio.other", { name: peerName(st()!.node!) })}</p>
      </Show>
      <Show when={!mine() && stopped()}>
        <p class="small phone-audio-error" role="status">
          <Icon name="alert" />
          {stopped()}
        </p>
      </Show>
      <Show when={!mine()}>
        <div class="row">
          <button class="btn btn-primary" disabled={busy()} onClick={start}>
            <Icon name="speaker" />
            {t("phoneAudio.start")}
          </button>
        </div>
      </Show>
      <AudioRoutePicker node={props.node} />
    </article>
  );
}
