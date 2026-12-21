// The file viewer: a file of another device's shared folder, fetched to a
// temporary folder (lib/preview.ts) and shown here: a picture, a video or
// song (played), a PDF, or text. Download keeps it for good; Esc, the
// backdrop or Close shut it.

import { createEffect, createResource, Match, onCleanup, Show, Switch } from "solid-js";
import { Portal } from "solid-js/web";
import { convertFileSrc } from "@tauri-apps/api/core";
import { commands } from "../bindings";
import { closePreview, preview } from "../lib/preview";
import { peerName, unwrap } from "../lib/core";
import { friendlyError, humanSize } from "../lib/words";
import { toast } from "./ui";
import { Icon } from "./Icon";
import { t } from "../i18n";

/** Text longer than this is cut (a log can be huge). */
const TEXT_MAX = 512 * 1024;

export function FilePreview() {
  createEffect(() => {
    if (!preview()) return;
    const esc = (e: KeyboardEvent) => e.key === "Escape" && closePreview();
    window.addEventListener("keydown", esc);
    onCleanup(() => window.removeEventListener("keydown", esc));
  });
  const src = () => {
    const p = preview();
    return p?.state === "ready" && p.path ? convertFileSrc(p.path) : undefined;
  };
  const [text] = createResource(
    () => (preview()?.kind === "text" ? src() : undefined),
    async (url) => {
      const body = await (await fetch(url)).text();
      return body.length > TEXT_MAX ? body.slice(0, TEXT_MAX) + "\n…" : body;
    },
  );
  const download = async () => {
    const p = preview();
    if (!p) return;
    try {
      await unwrap(commands.downloadFile(p.node, p.root, p.file));
      toast(t("browse.started", { file: p.name, name: peerName(p.node) }), "ok");
    } catch (err) {
      toast(friendlyError(err), "error");
    }
  };
  return (
    <Show when={preview()}>
      {(p) => (
        <Portal>
          <div class="send-to-backdrop preview-backdrop" onClick={(e) => e.target === e.currentTarget && closePreview()}>
            <div class="preview-dialog" role="dialog" aria-modal="true" aria-label={t("preview.title", { file: p().name })}>
              <header class="preview-head">
                <Icon name="eye" size={18} />
                <div class="preview-title">
                  <strong title={p().name}>{p().name}</strong>
                  <span class="muted small">
                    {humanSize(p().size)} · {t("preview.from", { name: peerName(p().node) })}
                  </span>
                </div>
                <button class="btn btn-soft btn-sm" onClick={() => void download()}>
                  <Icon name="download" />
                  {t("browse.download")}
                </button>
                <button class="btn btn-ghost btn-sm btn-icon" aria-label={t("preview.close")} title={t("preview.close")} onClick={closePreview}>
                  <Icon name="close" />
                </button>
              </header>
              <div class="preview-body">
                <Switch>
                  <Match when={p().state === "failed"}>
                    <p class="preview-note">
                      <Icon name="alert" size={28} />
                      {t("preview.failed", { why: p().error ?? "" })}
                    </p>
                  </Match>
                  <Match when={p().state === "loading"}>
                    <div class="preview-note" role="status">
                      <Icon name="link-connecting" size={28} class="feat-spin" />
                      <span>{t("preview.loading", { name: peerName(p().node) })}</span>
                      <Show when={p().size > 0}>
                        <progress max={p().size} value={p().done} />
                      </Show>
                    </div>
                  </Match>
                  <Match when={p().kind === "image"}>
                    <img class="preview-media" src={src()} alt={p().name} />
                  </Match>
                  <Match when={p().kind === "video"}>
                    <video class="preview-media" src={src()} controls autoplay />
                  </Match>
                  <Match when={p().kind === "audio"}>
                    <div class="preview-note">
                      <Icon name="music" size={36} />
                      <audio src={src()} controls autoplay />
                    </div>
                  </Match>
                  <Match when={p().kind === "pdf"}>
                    <iframe class="preview-frame" src={src()} title={p().name} />
                  </Match>
                  <Match when={p().kind === "text"}>
                    <pre class="preview-text">{text() ?? ""}</pre>
                  </Match>
                </Switch>
              </div>
            </div>
          </div>
        </Portal>
      )}
    </Show>
  );
}
