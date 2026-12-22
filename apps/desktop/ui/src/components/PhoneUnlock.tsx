// A phone's screen tile: unlock it from here (you type its PIN, draw its
// pattern or type its password; it's sent once and never kept, and the
// phone's helper enters it), and the adb commands for sharing its screen
// without Android's prompt.

import { createEffect, createResource, createRoot, createSignal, For, Show } from "solid-js";
import { Portal } from "solid-js/web";
import { Icon } from "./Icon";
import { copyText, peerName, requestStatus, runAction, state, unwrap } from "../lib/core";
import { commands } from "../bindings";
import { bioName, canUnlock, closeUnlock, openUnlock, phoneLocked, unlockAsking } from "../lib/unlockGate";
import { toast } from "./ui";
import { friendlyError } from "../lib/words";
import { t } from "../i18n";

/** How long an unlock may take on the phone (waking, the helper entering it). */
const UNLOCK_WAIT_MS = 15_000;

type Kind = "pin" | "pattern" | "password";

/** Unlock: the phone is locked; what you enter goes to it once. With a
 *  fingerprint reader here it can be kept behind the fingerprint (after it
 *  worked once), and then one touch unlocks the phone. */
/** [ask]: ask for Touch ID at once when one is kept (the Unlock window,
 *  opened by you); the panel that shows on a page whenever the phone is
 *  locked waits for its button. */
export function PhoneUnlock(props: { node: string; onDone?: () => void; ask?: boolean }) {
  const [kept, { refetch }] = createResource(() => props.node, (n) => commands.unlockSaved(n));
  const [remember, setRemember] = createSignal(false);
  const reason = () => t("unlock.bioReason", { name: peerName(props.node) });
  /** Did it take? Ask the phone, then say so (and keep it, when asked). */
  // The phone's core sends its status to the computers that asked for it
  // lately, whenever it changes (features::device::push_status): one ask
  // now puts this one on that list, then `locked` is only watched. It gives
  // up after UNLOCK_WAIT_MS: by then the helper has tried and said so.
  const check = (keep?: { kind: Kind; secret: string }) => {
    setPhase("unlocking");
    requestStatus(props.node).catch(() => {});
    const done = async () => {
      setPhase(null);
      toast(t("unlock.done"), "ok");
      if (keep) {
        try {
          if (await unwrap(commands.unlockSave(props.node, keep.kind, keep.secret, t("unlock.bioKeepReason", { name: peerName(props.node) }))))
            toast(t("unlock.bioKept", { bio: bioName() }), "ok");
          else toast(t("unlock.bioNotKept", { bio: bioName() }), "info");
        } catch (e) {
          toast(friendlyError(e), "error");
        }
        refetch();
      }
      props.onDone?.();
    };
    createRoot((dispose) => {
      const timer = setTimeout(() => {
        dispose();
        setPhase(null);
        toast(t("unlock.stillLocked"), "error");
      }, UNLOCK_WAIT_MS);
      createEffect(() => {
        if (state.status[props.node]?.locked !== false) return;
        clearTimeout(timer);
        dispose();
        void done();
      });
    });
  };
  const withFinger = async () => {
    setBusy(true);
    setPhase("bio");
    try {
      if (await unwrap(commands.unlockWithSaved(props.node, reason()))) check();
      else setPhase(null);
    } catch (e) {
      setPhase(null);
      toast(friendlyError(e), "error");
    } finally {
      setBusy(false);
    }
  };
  // One is kept: ask for the fingerprint as soon as this opens (once; the
  // button stays for another try, typing for when it won't do).
  // Only with this window in front: a prompt over another app is a
  // fingerprint request out of nowhere (the button is there for later).
  let asked = false;
  createEffect(() => {
    if (!props.ask || asked || !kept()?.saved || busy()) return;
    if (document.hidden || !document.hasFocus()) return;
    asked = true;
    void withFinger();
  });
  const forget = async () => {
    await commands.unlockForget(props.node);
    refetch();
  };
  const kindKey = `unlock.kind.${props.node}`;
  // Only which kind the phone uses is remembered, never what you type.
  const [kind, setKindNow] = createSignal<Kind>((localStorage.getItem(kindKey) as Kind) ?? "pin");
  const setKind = (k: Kind) => {
    setKindNow(k);
    localStorage.setItem(kindKey, k);
    setSecret("");
    setDots([]);
  };
  const [secret, setSecret] = createSignal("");
  const [dots, setDots] = createSignal<number[]>([]);
  const [busy, setBusy] = createSignal(false);
  /** What's happening now, shown under the title: Touch ID is asking, or
   *  it went to the phone and we wait for it to say it's unlocked. */
  const [phase, setPhase] = createSignal<"bio" | "unlocking" | null>(null);
  const working = () => busy() || phase() !== null;

  const ready = () => (kind() === "pattern" ? dots().length >= 4 : secret().length >= (kind() === "pin" ? 4 : 1));
  const send = async () => {
    if (!ready() || working()) return;
    const value = kind() === "pattern" ? dots().join(",") : secret();
    const keep = remember() && kept()?.biometrics ? { kind: kind(), secret: value } : undefined;
    // Cleared at once: nothing stays on this side.
    setSecret("");
    setDots([]);
    setBusy(true);
    try {
      setPhase("unlocking");
      await runAction(props.node, "unlock", { kind: kind(), secret: value });
      // Did it work? Ask the phone how it is now (and keep it if it did).
      check(keep);
    } catch (e) {
      setPhase(null);
      // A link or offline problem says so; anything else is the helper.
      const msg = String((e as Error)?.message ?? e);
      toast(/not connected|offline|no link|connecting|unreachable/i.test(msg) ? friendlyError(e) : t("unlock.failed"), "error");
    } finally {
      setBusy(false);
    }
  };

  return (
    <div class="unlock-panel">
      <div class="row unlock-head">
        <Icon name="lock" size={18} />
        <strong>{t("unlock.title")}</strong>
      </div>
      <Show when={phase()}>
        {(p) => (
          <div class="row unlock-status" role="status" aria-live="polite">
            <span class="unlock-spin" aria-hidden="true" />
            {p() === "bio" ? t("unlock.askingBio", { bio: bioName() }) : t("unlock.unlocking", { name: peerName(props.node) })}
          </div>
        )}
      </Show>
      <Show when={kept()?.saved}>
        <div class="row unlock-bio">
          <button class="btn btn-primary" classList={{ "is-busy": phase() !== null }} disabled={working()} onClick={withFinger}>
            <Icon name="fingerprint" />
            {t("unlock.withBio", { bio: bioName() })}
          </button>
          <button class="btn btn-ghost btn-sm" onClick={forget}>
            {t("unlock.bioForget")}
          </button>
        </div>
        <p class="muted small">{t("unlock.orType")}</p>
      </Show>
      <div class="row unlock-kinds" role="radiogroup" aria-label={t("unlock.kind")}>
        <For each={["pin", "pattern", "password"] as Kind[]}>
          {(k) => (
            <button class="filter-chip" role="radio" aria-checked={kind() === k} aria-pressed={kind() === k} onClick={() => setKind(k)}>
              {t(`unlock.${k}` as "unlock.pin")}
            </button>
          )}
        </For>
      </div>
      <Show when={kind() === "pattern"} fallback={
        <form class="row unlock-form" onSubmit={(e) => { e.preventDefault(); send(); }}>
          <input
            class="input"
            type="password"
            autocomplete="off"
            inputMode={kind() === "pin" ? "numeric" : "text"}
            placeholder={t(kind() === "pin" ? "unlock.pinHint" : "unlock.passwordHint")}
            aria-label={t(kind() === "pin" ? "unlock.pinHint" : "unlock.passwordHint")}
            value={secret()}
            maxLength={64}
            onInput={(e) => setSecret(kind() === "pin" ? e.currentTarget.value.replace(/\D/g, "") : e.currentTarget.value)}
          />
          <button class="btn btn-primary btn-sm" type="submit" classList={{ "is-busy": phase() === "unlocking" }} disabled={!ready() || working()}>
            <Icon name="unlock" />
            {t("unlock.go")}
          </button>
        </form>
      }>
        <PatternPad dots={dots()} onChange={setDots} />
        <div class="row unlock-form">
          <button class="btn btn-ghost btn-sm" disabled={dots().length === 0} onClick={() => setDots([])}>
            {t("unlock.clear")}
          </button>
          <button class="btn btn-primary btn-sm" classList={{ "is-busy": phase() === "unlocking" }} disabled={!ready() || working()} onClick={send}>
            <Icon name="unlock" />
            {t("unlock.go")}
          </button>
        </div>
      </Show>
      <Show when={kept()?.biometrics && !kept()?.saved}>
        <label class="row unlock-remember small">
          <input type="checkbox" checked={remember()} onChange={(e) => setRemember(e.currentTarget.checked)} />
          {t("unlock.bioRemember", { bio: bioName() })}
        </label>
      </Show>
      <p class="muted small">{kept()?.saved || remember() ? t("unlock.bioHint", { bio: bioName() }) : t("unlock.hint")}</p>
    </div>
  );
}

/** A 3×3 pattern: press on a dot and drag through the others (each once),
 *  as on the phone. Dots are 1-9, row by row. */
function PatternPad(props: { dots: number[]; onChange: (d: number[]) => void }) {
  let svg: SVGSVGElement | undefined;
  const [drawing, setDrawing] = createSignal(false);
  const [tip, setTip] = createSignal<{ x: number; y: number } | null>(null);
  const at = (d: number) => ({ x: 50 + ((d - 1) % 3) * 100, y: 50 + Math.floor((d - 1) / 3) * 100 });
  const point = (e: PointerEvent) => {
    const r = svg!.getBoundingClientRect();
    return { x: ((e.clientX - r.left) / r.width) * 300, y: ((e.clientY - r.top) / r.height) * 300 };
  };
  const hit = (p: { x: number; y: number }) => {
    for (let d = 1; d <= 9; d++) {
      const c = at(d);
      if (Math.hypot(c.x - p.x, c.y - p.y) < 34) return d;
    }
    return 0;
  };
  let last: { x: number; y: number } | null = null;
  /** The dot added as the phone would: a dot passed over between two
   *  samples is caught too, and a dot jumped over in a straight line (1 to
   *  3 passes 2) comes in between, unless it's already in. */
  const take = (dots: number[], d: number) => {
    if (!d || dots.includes(d)) return dots;
    const prev = dots[dots.length - 1];
    if (prev) {
      const a = at(prev);
      const b = at(d);
      const mid = hit({ x: (a.x + b.x) / 2, y: (a.y + b.y) / 2 });
      const straight = (a.x - b.x) % 200 === 0 && (a.y - b.y) % 200 === 0;
      if (straight && mid && mid !== prev && mid !== d && !dots.includes(mid)) dots = [...dots, mid];
    }
    return [...dots, d];
  };
  const add = (p: { x: number; y: number }) => {
    let dots = props.dots;
    const from = last ?? p;
    // Every few units along the way since the last sample.
    const steps = Math.max(1, Math.ceil(Math.hypot(p.x - from.x, p.y - from.y) / 8));
    for (let i = 1; i <= steps; i++) {
      dots = take(dots, hit({ x: from.x + ((p.x - from.x) * i) / steps, y: from.y + ((p.y - from.y) * i) / steps }));
    }
    last = p;
    if (dots !== props.dots) props.onChange(dots);
  };
  return (
    <svg
      ref={svg}
      class="pattern-pad"
      viewBox="0 0 300 300"
      role="img"
      aria-label={t("unlock.patternHint", { n: props.dots.length })}
      onPointerDown={(e) => {
        e.currentTarget.setPointerCapture(e.pointerId);
        props.onChange([]);
        setDrawing(true);
        const p = point(e);
        const d = hit(p);
        props.onChange(d ? [d] : []);
        last = p;
        setTip(p);
      }}
      onPointerMove={(e) => {
        if (!drawing()) return;
        const p = point(e);
        add(p);
        setTip(p);
      }}
      onPointerUp={() => {
        last = null;
        setDrawing(false);
        setTip(null);
      }}
    >
      <polyline
        class="pattern-line"
        points={[...props.dots.map((d) => at(d)), ...(drawing() && tip() ? [tip()!] : [])].map((p) => `${p.x},${p.y}`).join(" ")}
      />
      <For each={[1, 2, 3, 4, 5, 6, 7, 8, 9]}>
        {(d) => (
          <circle class="pattern-dot" classList={{ on: props.dots.includes(d) }} cx={at(d).x} cy={at(d).y} r={props.dots.includes(d) ? 14 : 10} />
        )}
      </For>
    </svg>
  );
}

/** The "i" next to the tile's title: the adb commands that turn screen
 *  sharing without Android's prompt on and off (and the helper's
 *  turn-itself-back-on-after-updates permission). */
export function PhoneAdbInfo() {
  const [open, setOpen] = createSignal(false);
  const rows: { label: string; cmd: string }[] = [
    { label: "adb.noPromptOn", cmd: "adb shell appops set com.mydomain.android PROJECT_MEDIA allow" },
    { label: "adb.noPromptOff", cmd: "adb shell appops set com.mydomain.android PROJECT_MEDIA default" },
    { label: "adb.volumeOn", cmd: "adb shell appops set com.mydomain.android CONTROL_AUDIO allow && adb shell appops set com.mydomain.android CONTROL_AUDIO_PARTIAL allow" },
    { label: "adb.volumeOff", cmd: "adb shell appops set com.mydomain.android CONTROL_AUDIO default && adb shell appops set com.mydomain.android CONTROL_AUDIO_PARTIAL default" },
    { label: "adb.helperOn", cmd: "adb shell pm grant com.mydomain.android android.permission.WRITE_SECURE_SETTINGS" },
    { label: "adb.helperOff", cmd: "adb shell pm revoke com.mydomain.android android.permission.WRITE_SECURE_SETTINGS" },
  ];
  return (
    <>
      <button
        class="btn btn-ghost btn-sm btn-icon adb-info-btn"
        aria-label={t("adb.title")}
        title={t("adb.title")}
        aria-expanded={open()}
        onClick={() => setOpen(!open())}
      >
        <Icon name="info" size={18} />
      </button>
      <Show when={open()}>
        <div class="adb-info" role="region" aria-label={t("adb.title")}>
          <p class="muted small">{t("adb.hint")}</p>
          <For each={rows}>
            {(r) => (
              <div class="adb-row">
                <span class="small">{t(r.label as "adb.noPromptOn")}</span>
                <code class="adb-cmd">{r.cmd}</code>
                <button
                  class="btn btn-ghost btn-sm btn-icon"
                  aria-label={t("adb.copy")}
                  title={t("adb.copy")}
                  onClick={() => copyText(r.cmd).then(() => toast(t("adb.copied"), "ok"), () => {})}
                >
                  <Icon name="copy" size={16} />
                </button>
              </div>
            )}
          </For>
        </div>
      </Show>
    </>
  );
}

/** The Unlock window: opened by the header's lock, or by a feature that
 *  needs the phone unlocked. It closes by itself once the phone is. */
export function UnlockDialog() {
  createEffect(() => {
    const n = unlockAsking();
    if (n && !phoneLocked(n)) closeUnlock();
  });
  return (
    <Show when={unlockAsking()}>
      {(n) => (
        <Portal>
          <div class="send-to-backdrop" onClick={(e) => e.target === e.currentTarget && closeUnlock()}>
            <div
              class="send-to unlock-dialog"
              role="dialog"
              aria-modal="true"
              aria-label={t("unlock.title")}
              onKeyDown={(e) => {
                if (e.key === "Escape") {
                  e.preventDefault();
                  closeUnlock();
                }
              }}
            >
              <p class="muted small">{t("unlock.needed", { name: peerName(n()) })}</p>
              <PhoneUnlock node={n()} onDone={closeUnlock} ask />
              <div class="row unlock-dialog-foot">
                <button class="btn btn-ghost btn-sm" onClick={closeUnlock}>
                  {t("unlock.close")}
                </button>
              </div>
            </div>
          </div>
        </Portal>
      )}
    </Show>
  );
}

/** The header's lock: locked (click to unlock, when its helper is on) or
 *  unlocked. */
export function LockBadge(props: { node: string }) {
  const locked = () => phoneLocked(props.node);
  const can = () => canUnlock(props.node);
  const name = () => peerName(props.node);
  // Unlocked: a click locks it (its helper presses the lock key).
  const canLock = () => !!state.status[props.node]?.actions.includes("key") && state.status[props.node]?.helper !== false;
  const label = () =>
    !locked()
      ? canLock() ? t("unlock.headLockIt", { name: name() }) : t("unlock.headUnlocked", { name: name() })
      : can() ? t("unlock.headLocked", { name: name() }) : t("unlock.headLockedNoHelper", { name: name() });
  const lock = () =>
    runAction(props.node, "key", { key: "lock" })
      .then(() => toast(t("unlock.locking", { name: name() }), "ok"))
      .catch((e) => toast(friendlyError(e), "error"));
  return (
    <button
      class="btn btn-soft btn-icon lock-badge"
      classList={{ "lock-badge-locked": locked(), "lock-badge-off": locked() ? !can() : !canLock() }}
      aria-label={label()}
      title={label()}
      aria-disabled={locked() ? !can() : !canLock()}
      onClick={() => (locked() ? can() && openUnlock(props.node) : canLock() && void lock())}
    >
      <Icon name={locked() ? "lock" : "unlock"} />
    </button>
  );
}
