// A TV's remote on this computer, on the TV's page (its form says "tv" and
// it lists "key"), laid out like the phone's (TvRemoteTile.kt on Android)
// and like a hand remote: Power and a box to type into the TV on top; a
// round D-pad with OK in the middle; Back, Home and Menu; the volume and
// channel rockers with Mute and Settings between them; and the media keys.
// Each press is the TV's `key` action (TvRemotePlan names on Android), the
// box its `text` action, played there by TvRemote.kt (Shizuku, else the
// Accessibility helper, else the audio manager for volume and media).
//
// Arrows and the rockers repeat while held; OK held is a long press (its
// item menu). Presses go one after another, in order, and a held key's
// repeats are dropped while the TV is behind, so letting go stops it at
// once. This keyboard works too while the remote has focus: the arrows,
// Enter (OK), Esc (Back), Backspace, Space (play / pause), + and − (volume).

import { createSignal, onCleanup, Show } from "solid-js";
import { peerName, runAction } from "../../lib/core";
import { friendlyError } from "../../lib/words";
import { linkStateOf, toast } from "../../components/ui";
import { Icon, type IconName } from "../../components/Icon";
import { t, type Key } from "../../i18n";

/** How long a key is held before it repeats, and how often then. */
const REPEAT_AFTER_MS = 400;
const REPEAT_EVERY_MS = 120;
/** OK held this long is a long press. */
const LONG_MS = 600;

export default function TvRemote(props: { node: string }) {
  const live = () => {
    const s = linkStateOf(props.node);
    return s === "direct" || s === "relay";
  };
  const name = () => peerName(props.node);

  // One press at a time, in order.
  let chain: Promise<unknown> = Promise.resolve();
  let pending = 0;
  const send = (action: "key" | "text", args: Record<string, unknown>, again = false) => {
    if (!live()) return;
    if (again && pending >= 2) return;
    pending++;
    chain = chain
      .then(() => runAction(props.node, action, args))
      .catch((e) => toast(friendlyError(e), "error"))
      .finally(() => pending--);
  };
  const press = (key: string, opts: { again?: boolean; long?: boolean } = {}) =>
    send("key", opts.long ? { key, long: true } : { key }, opts.again);

  // Held keys: repeat (arrows, rockers) or a long press (OK).
  let holdTimer: ReturnType<typeof setTimeout> | undefined;
  let repeatTimer: ReturnType<typeof setInterval> | undefined;
  let okHeld: { long: boolean } | undefined;
  const letGo = () => {
    clearTimeout(holdTimer);
    clearInterval(repeatTimer);
    holdTimer = repeatTimer = undefined;
  };
  onCleanup(letGo);
  const repeating = (key: string) => ({
    onPointerDown: (e: PointerEvent) => {
      if (e.button !== 0 || !live()) return;
      (e.currentTarget as HTMLElement).setPointerCapture(e.pointerId);
      letGo();
      press(key);
      holdTimer = setTimeout(() => {
        repeatTimer = setInterval(() => press(key, { again: true }), REPEAT_EVERY_MS);
      }, REPEAT_AFTER_MS);
    },
    onPointerUp: letGo,
    onPointerCancel: letGo,
    onLostPointerCapture: letGo,
    // A keyboard press of the button itself (Space or Enter on it).
    onClick: (e: MouseEvent) => {
      if (e.detail === 0) press(key);
    },
  });
  // The hold ended without a press (cancelled, or the capture was taken).
  const dropOk = () => {
    okHeld = undefined;
    letGo();
  };
  const okKey = {
    onPointerDown: (e: PointerEvent) => {
      if (e.button !== 0 || !live()) return;
      (e.currentTarget as HTMLElement).setPointerCapture(e.pointerId);
      letGo();
      okHeld = { long: false };
      holdTimer = setTimeout(() => {
        if (!okHeld) return;
        okHeld.long = true;
        press("dpad_center", { long: true });
      }, LONG_MS);
    },
    onPointerUp: () => {
      const held = okHeld;
      okHeld = undefined;
      letGo();
      if (held && !held.long) press("dpad_center");
    },
    onPointerCancel: dropOk,
    // After a pointerup too, when there is nothing left to drop.
    onLostPointerCapture: dropOk,
    onClick: (e: MouseEvent) => {
      if (e.detail === 0) press("dpad_center");
    },
  };

  // This keyboard on the remote.
  const KEYS: Record<string, string> = {
    ArrowUp: "dpad_up", ArrowDown: "dpad_down", ArrowLeft: "dpad_left", ArrowRight: "dpad_right",
    Enter: "dpad_center", NumpadEnter: "dpad_center", Escape: "back", Backspace: "del",
    Space: "play_pause", Equal: "volume_up", NumpadAdd: "volume_up", Minus: "volume_down", NumpadSubtract: "volume_down",
  };
  const keyDown = (e: KeyboardEvent) => {
    // The type box keeps its own keys, and buttons keep Enter and Space.
    const at = e.target as HTMLElement;
    if (at instanceof HTMLInputElement) return;
    if (at instanceof HTMLButtonElement && (e.code === "Enter" || e.code === "Space")) return;
    if (e.metaKey || e.ctrlKey || e.altKey) return;
    const key = KEYS[e.code];
    if (!key) return;
    e.preventDefault();
    press(key, { again: e.repeat });
  };

  const [text, setText] = createSignal("");
  const sendText = (e: Event) => {
    e.preventDefault();
    const s = text();
    if (!s) return;
    send("text", { text: s });
    setText("");
  };

  const Btn = (p: { icon: IconName; label: Key; keyName: string; cls?: string; caption?: boolean; repeat?: boolean }) => (
    <button
      type="button"
      class={`tvr-key ${p.cls ?? ""}`}
      title={t(p.label)}
      aria-label={t(p.label)}
      disabled={!live()}
      {...(p.repeat ? repeating(p.keyName) : { onClick: () => press(p.keyName) })}
    >
      <Icon name={p.icon} size={20} />
      <Show when={p.caption}>
        <span class="tvr-cap">{t(p.label)}</span>
      </Show>
    </button>
  );
  const Rocker = (p: { label: Key; up: string; down: string; upLabel: Key; downLabel: Key; upIcon: IconName; downIcon: IconName }) => (
    <div class="tvr-rocker" role="group" aria-label={t(p.label)}>
      <button type="button" class="tvr-rock" title={t(p.upLabel)} aria-label={t(p.upLabel)} disabled={!live()} {...repeating(p.up)}>
        <Icon name={p.upIcon} size={20} />
      </button>
      <span class="tvr-rock-label">{t(p.label)}</span>
      <button type="button" class="tvr-rock" title={t(p.downLabel)} aria-label={t(p.downLabel)} disabled={!live()} {...repeating(p.down)}>
        <Icon name={p.downIcon} size={20} />
      </button>
    </div>
  );

  return (
    <div class="tvr" classList={{ "tvr-off": !live() }} tabIndex={0} onKeyDown={keyDown} aria-label={t("tvr.label", { name: name() })}>
      <Show when={!live()}>
        <p class="muted small tvr-note">{t("tvr.offline", { name: name() })}</p>
      </Show>
      <div class="tvr-top">
        <Btn icon="power" label="tvr.power" keyName="power" cls="tvr-power" />
        <form class="tvr-type" onSubmit={sendText}>
          <Icon name="keyboard" size={16} />
          <input
            class="input"
            value={text()}
            onInput={(e) => setText(e.currentTarget.value)}
            placeholder={t("tvr.typePlaceholder")}
            aria-label={t("tvr.type", { name: name() })}
            disabled={!live()}
            maxLength={500}
          />
          <button type="submit" class="btn btn-ghost btn-sm btn-icon" title={t("tvr.typeSend")} aria-label={t("tvr.typeSend")} disabled={!live() || !text()}>
            <Icon name="send" size={16} />
          </button>
        </form>
      </div>

      <div class="tvr-pad" role="group" aria-label={t("tvr.dpad")}>
        <button type="button" class="tvr-arrow tvr-up" title={t("tvr.up")} aria-label={t("tvr.up")} disabled={!live()} {...repeating("dpad_up")}>
          <Icon name="chevron-up" size={22} />
        </button>
        <button type="button" class="tvr-arrow tvr-left" title={t("tvr.left")} aria-label={t("tvr.left")} disabled={!live()} {...repeating("dpad_left")}>
          <Icon name="chevron-left" size={22} />
        </button>
        <button type="button" class="tvr-ok" title={t("tvr.okHint")} aria-label={t("tvr.ok")} disabled={!live()} {...okKey}>
          {t("tvr.ok")}
        </button>
        <button type="button" class="tvr-arrow tvr-right" title={t("tvr.right")} aria-label={t("tvr.right")} disabled={!live()} {...repeating("dpad_right")}>
          <Icon name="chevron-right" size={22} />
        </button>
        <button type="button" class="tvr-arrow tvr-down" title={t("tvr.down")} aria-label={t("tvr.down")} disabled={!live()} {...repeating("dpad_down")}>
          <Icon name="chevron-down" size={22} />
        </button>
      </div>

      <div class="tvr-mid">
        <Rocker label="tvr.vol" up="volume_up" down="volume_down" upLabel="tvr.volUp" downLabel="tvr.volDown" upIcon="plus" downIcon="minus" />
        <div class="tvr-keys">
          <Btn icon="arrow-left" label="tvr.back" keyName="back" caption />
          <Btn icon="house" label="tvr.home" keyName="home" caption />
          <Btn icon="menu" label="tvr.menu" keyName="menu" caption />
          <Btn icon="volume-x" label="tvr.mute" keyName="mute" caption />
          <Btn icon="settings" label="tvr.settings" keyName="settings" caption />
        </div>
        <Rocker label="tvr.ch" up="channel_up" down="channel_down" upLabel="tvr.chUp" downLabel="tvr.chDown" upIcon="chevron-up" downIcon="chevron-down" />
      </div>

      <div class="tvr-media" role="group" aria-label={t("tvr.media")}>
        <Btn icon="rewind" label="tvr.rewind" keyName="rewind" repeat />
        <Btn icon="skip-back" label="tvr.previous" keyName="previous" />
        <Btn icon="play" label="tvr.playPause" keyName="play_pause" />
        <Btn icon="skip-forward" label="tvr.next" keyName="next" />
        <Btn icon="fast-forward" label="tvr.fastForward" keyName="fast_forward" repeat />
      </div>
      <p class="muted small tvr-note">
        <Icon name="keyboard" size={14} /> {t("tvr.keysHint")}
      </p>
    </div>
  );
}
