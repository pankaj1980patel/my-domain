// The phone's camera on this computer (backend `phone_screen.rs`, mdcore
// `features::camera`): look at something across the room, or use the phone
// as a document camera. "Ask to see its camera" asks the phone; its owner
// says yes there (every time), and the phone shows that its camera is on
// until it stops. While it shows: switch camera, torch, zoom, take a photo (a
// full-size picture that arrives in Downloads as a file), full screen,
// stop. The pictures are drawn on a canvas and never kept.

import { Icon } from "../../components/Icon";
import { createSignal, onCleanup, Show } from "solid-js";
import { listen } from "@tauri-apps/api/event";
import { subscribeMedia } from "../../lib/mediaStream";
import { commands } from "../../bindings";
import { peerName, setState } from "../../lib/core";
import { friendlyError } from "../../lib/words";
import { toast } from "../../components/ui";
import { t } from "../../i18n";
import { NearbyBadge } from "../../components/NearbyBadge";
import { focusSoon, rememberFocus, trapTab } from "../../lib/a11y";
import { HelpLink } from "../../help/HelpLink";
import { holdBusy } from "../../lib/busyButtons";

type Offer = { from: string; on: boolean; front: boolean; torch: boolean | null; reason: string | null };

/** What the phone said when its camera went off, for a toast. */
function offReason(reason: string | null, name: string): string {
  switch (reason) {
    case "declined":
      return t("camera.declined", { name });
    case "locked":
      return t("camera.locked", { name });
    case "no_permission":
      return t("camera.noPermission", { name });
    case "busy":
      return t("camera.busy", { name });
    case "error":
      return t("camera.error", { name });
    default:
      return t("camera.stopped", { name });
  }
}

export default function CameraTile(props: { node: string }) {
  // off: not asked; asking: waiting for the phone's owner; on: it shows.
  const [phase, setPhase] = createSignal<"off" | "asking" | "on">("off");
  const [hasFrame, setHasFrame] = createSignal(false);
  const [full, setFull] = createSignal(false);
  const [front, setFront] = createSignal(false);
  const [torch, setTorch] = createSignal<boolean | null>(null);
  // No picture for a while: the one shown is old.
  const [stale, setStale] = createSignal(false);
  let lastFrame = 0;
  let watchdog: ReturnType<typeof setInterval> | undefined;
  const name = () => peerName(props.node);
  let canvas: HTMLCanvasElement | undefined;
  let stage: HTMLDivElement | undefined;
  let exitFullButton: HTMLButtonElement | undefined;
  let toggleButton: HTMLButtonElement | undefined;
  let restoreFull: (() => void) | undefined;
  let renew: ReturnType<typeof setInterval> | undefined;
  let unlisten: (() => void)[] = [];

  const enterFull = () => {
    restoreFull = rememberFocus();
    setFull(true);
    focusSoon(() => exitFullButton);
  };
  const exitFull = () => {
    setFull(false);
    restoreFull?.();
    restoreFull = undefined;
  };

  // Draw each picture as it comes; a newer one replaces it before it's
  // drawn if pictures arrive faster than they decode.
  let latest = 0;
  const draw = (jpeg: Uint8Array) => {
    lastFrame = Date.now();
    if (stale()) setStale(false);
    // Hidden: nobody sees it, so don't decode it. The camera stays on (the
    // phone asks its owner again after a stop).
    if (document.hidden) return;
    const n = ++latest;
    createImageBitmap(new Blob([jpeg as BlobPart], { type: "image/jpeg" })).then(
      (bmp) => {
        if (n !== latest || !canvas) return bmp.close();
        if (canvas.width !== bmp.width || canvas.height !== bmp.height) {
          canvas.width = bmp.width;
          canvas.height = bmp.height;
        }
        canvas.getContext("2d")?.drawImage(bmp, 0, 0);
        bmp.close();
        if (!hasFrame()) setHasFrame(true);
      },
      () => {},
    );
  };

  const watch = async (on: boolean) => {
    const r = await commands.phoneCameraWatch(props.node, on);
    if (r.status === "error") throw new Error(r.error);
  };
  const stop = (tell = true) => {
    if (renew) clearInterval(renew);
    renew = undefined;
    if (watchdog) clearInterval(watchdog);
    watchdog = undefined;
    setStale(false);
    unlisten.forEach((f) => f());
    unlisten = [];
    if (tell && phase() !== "off") watch(false).catch(() => {});
    const wasFull = full();
    setPhase("off");
    setHasFrame(false);
    setFull(false);
    setTorch(null);
    restoreFull = undefined;
    if (wasFull) focusSoon(() => toggleButton);
    latest++;
  };
  // It stopped because the phone locked: offer to ask the phone for this
  // computer to keep seeing it while locked (its owner answers there).
  const [lockedStop, setLockedStop] = createSignal(false);
  const [askedLocked, setAskedLocked] = createSignal(false);
  const askLocked = async () => {
    const r = await commands.requestPeerPermission(props.node, "camera_locked");
    if (r.status === "ok") {
      setAskedLocked(true);
      toast(t("camera.askedLocked", { name: name() }), "info");
    } else if (/perm_request/.test(String(r.error))) {
      // An older my-domain on the phone: only its own switch.
      toast(t("camera.askLockedOld", { name: name() }), "info");
    } else {
      toast(friendlyError(r.error), "error");
    }
  };
  const start = async () => {
    if (phase() !== "off") return;
    setLockedStop(false);
    setAskedLocked(false);
    setPhase("asking");
    try {
      unlisten.push(
        subscribeMedia((f) => {
          if (f.kind !== 4 || f.from !== props.node || phase() === "off") return;
          if (phase() !== "on") setPhase("on");
          draw(f.data);
        }),
        // The phone's answer, its state (camera, torch), or it went off.
        await listen<Offer>("camera-offer", (e) => {
          const o = e.payload;
          if (o.from !== props.node || phase() === "off") return;
          if (o.on) {
            setPhase("on");
            setFront(o.front);
            switched?.();
            setTorch(o.torch);
          } else {
            stop(false);
            setLockedStop(o.reason === "locked");
            toast(offReason(o.reason, name()), "info");
          }
        }),
      );
      await watch(true);
      // Turned off while the request was on its way.
      if (phase() === "off") return;
      renew = setInterval(() => watch(true).catch(() => {}), 10_000);
      watchdog = setInterval(() => {
        if (document.hidden || !hasFrame() || stale() || Date.now() - lastFrame <= 8000) return;
        setStale(true);
        watch(true).catch(() => {});
      }, 2000);
    } catch (err) {
      stop(false);
      toast(friendlyError(err), "error");
    }
  };

  const control = (op: "switch" | "torch" | "photo" | "zoom", on = false) =>
    commands.phoneCameraControl(props.node, op, on).then((r) => {
      if (r.status === "error") toast(friendlyError(r.error), "error");
      return r.status === "ok";
    });
  // The other camera: the button spins until the phone says it's on (its
  // offer names the camera), 8 s at most.
  let switched: (() => void) | undefined;
  const switchCamera = (e: MouseEvent) => {
    const was = front();
    const wait = new Promise<void>((done) => {
      const timer = setTimeout(() => finish(), 8000);
      const finish = () => {
        clearTimeout(timer);
        switched = undefined;
        done();
      };
      switched = () => {
        if (front() !== was) finish();
      };
    });
    holdBusy(e.currentTarget as HTMLElement, control("switch").then((ok) => (ok ? wait : undefined)));
  };
  const takePhoto = async () => {
    setState("cameraPhotos", props.node, Date.now());
    if (await control("photo")) toast(t("camera.taking", { name: name() }), "info");
  };

  const leaveFull = (e: KeyboardEvent) => {
    if (e.key === "Escape" && full()) exitFull();
  };
  window.addEventListener("keydown", leaveFull);
  // Shown again: give the next picture its time before calling it lost.
  const onVisibility = () => {
    if (!document.hidden) lastFrame = Date.now();
  };
  document.addEventListener("visibilitychange", onVisibility);
  onCleanup(() => {
    window.removeEventListener("keydown", leaveFull);
    document.removeEventListener("visibilitychange", onVisibility);
    stop();
  });

  const buttons = () => (
    <>
      <button class="btn btn-ghost btn-sm" onClick={switchCamera} disabled={phase() !== "on"}>
        <Icon name="switch-camera" />
        {front() ? t("camera.useBack") : t("camera.useFront")}
      </button>
      <Show when={torch() !== null}>
        <button
          class="btn btn-ghost btn-sm"
          aria-pressed={torch() === true}
          onClick={() => control("torch", !torch())}
          disabled={phase() !== "on"}
        >
          <Icon name={torch() ? "flashlight-off" : "flashlight"} />
          {torch() ? t("camera.torchOff") : t("camera.torchOn")}
        </button>
      </Show>
      <span class="cam-zoom" role="group" aria-label={t("camera.zoom")}>
        <button class="btn btn-ghost btn-sm btn-icon" onClick={() => control("zoom", false)} disabled={phase() !== "on"} aria-label={t("camera.zoomOut")} title={t("camera.zoomOut")}>
          <Icon name="zoom-out" />
        </button>
        <button class="btn btn-ghost btn-sm btn-icon" onClick={() => control("zoom", true)} disabled={phase() !== "on"} aria-label={t("camera.zoomIn")} title={t("camera.zoomIn")}>
          <Icon name="zoom-in" />
        </button>
      </span>
      <button class="btn btn-soft btn-sm" onClick={takePhoto} disabled={phase() !== "on"}>
        <Icon name="shutter" />
        {t("camera.photo")}
      </button>
    </>
  );

  return (
    <article class="tile">
      <h2>
        {t("camera.title")} <HelpLink topic="screen" />
      </h2>
      <p class="muted small">{t("camera.hint")}</p>
      <Show when={phase() !== "off"}>
        <NearbyBadge node={props.node} />
        <div
          class="screen-stage camera-stage"
          classList={{ "screen-stage-full": full() }}
          ref={stage}
          role={full() ? "dialog" : undefined}
          aria-modal={full() ? "true" : undefined}
          aria-label={full() ? t("camera.title") : undefined}
          onKeyDown={(e) => full() && trapTab(e, stage)}
        >
          <Show when={full()}>
            <div class="screen-stage-bar">
              <strong>{t("camera.title")}</strong>
              <span class="grow" />
              {buttons()}
              <button class="btn btn-ghost btn-sm" ref={exitFullButton} onClick={exitFull}>
                <Icon name="shrink" />
                {t("phoneScreen.exitFull")}
              </button>
              <button class="btn btn-ghost btn-sm" onClick={() => stop()}>
                <Icon name="video-off" />
                {t("screen.stop")}
              </button>
            </div>
          </Show>
          <Show when={!hasFrame()}>
            <p class="muted small" role="status">
              {phase() === "asking" ? t("camera.waiting", { name: name() }) : t("camera.starting")}
            </p>
          </Show>
          <Show when={hasFrame() && stale()}>
            <div class="screen-wait screen-lost" role="status">
              <p class="small screen-warn">
                <Icon name="alert" size={16} />
                {t("screen.lost")}
              </p>
              <button
                class="btn btn-soft btn-sm"
                onClick={() => {
                  lastFrame = Date.now();
                  setStale(false);
                  watch(true).catch(() => {});
                }}
              >
                <Icon name="refresh" />
                {t("screen.watchAgain")}
              </button>
            </div>
          </Show>
          <canvas
            ref={canvas}
            class="screen-view"
            classList={{ "screen-hidden": !hasFrame(), "screen-stale": stale() }}
            role="img"
            aria-label={t("a11y.cameraView", { name: name() })}
          />
        </div>
        <Show when={!full()}>
          <div class="row camera-controls">{buttons()}</div>
        </Show>
      </Show>
      <Show when={phase() === "off" && lockedStop()}>
        <div class="row">
          <p class="muted small grow">{t("camera.lockedNote", { name: name() })}</p>
          <button class="btn btn-ghost btn-sm" onClick={askLocked} disabled={askedLocked()}>
            <Icon name="lock" size={16} /> {t("camera.askLocked")}
          </button>
        </div>
      </Show>
      <div class="row">
        <Show when={phase() !== "off"}>
          <button class="btn btn-ghost btn-sm" onClick={enterFull} disabled={!hasFrame()}>
            <Icon name="expand" />
            {t("phoneScreen.full")}
          </button>
        </Show>
        <Show when={phase() !== "off"}>
          <button ref={toggleButton} class="btn btn-ghost btn-sm" onClick={() => stop()}>
            <Icon name="video-off" />
            {t("screen.stop")}
          </button>
        </Show>
      </div>
      <Show when={phase() === "off"}>
        {/* Nothing showing yet: an empty stage with the one thing to do. */}
        <div class="stage-empty">
          <span class="stage-empty-icon" aria-hidden="true">
            <Icon name="camera" size={28} />
          </span>
          <button ref={toggleButton} class="btn btn-primary" onClick={() => start()}>
            <Icon name="camera" />
            {t("camera.ask")}
          </button>
        </div>
      </Show>
    </article>
  );
}
