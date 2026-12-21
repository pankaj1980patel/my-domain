// Preview a file of another device's shared folder without downloading it:
// the core fetches it into a temporary folder (emptied at the next start,
// see mdcore `Engine::preview_file`), then `preview-ready` gives its path
// and the viewer (components/FilePreview.tsx) shows it from there.
//
// A preview's transfer events (`file-progress`, `file-failed`) are its own:
// core.ts leaves them out of the transfers and the activity (`isPreview`).

import { createSignal } from "solid-js";
import { listen } from "@tauri-apps/api/event";
import { commands } from "../bindings";
import { unwrap } from "./core";
import { friendlyError } from "./words";

/** The largest file previewed (the core's `PREVIEW_MAX`). */
export const PREVIEW_MAX = 200 * 1024 * 1024;

export type PreviewKind = "image" | "video" | "audio" | "pdf" | "text" | "none";

const KIND_EXT: Record<Exclude<PreviewKind, "none">, string[]> = {
  image: ["jpg", "jpeg", "png", "gif", "webp", "bmp", "svg", "avif", "heic", "heif"],
  video: ["mp4", "webm", "mov", "m4v"],
  audio: ["mp3", "m4a", "aac", "wav", "flac", "ogg", "opus"],
  pdf: ["pdf"],
  text: ["txt", "md", "csv", "json", "xml", "log", "yaml", "yml", "toml", "ini", "conf", "js", "ts", "tsx", "py", "rs", "kt", "java", "c", "h", "cpp", "go", "sh", "html", "css", "srt", "vtt"],
};

/** What the viewer can show for a file of this name. */
export function previewKind(name: string): PreviewKind {
  const ext = name.includes(".") ? name.slice(name.lastIndexOf(".") + 1).toLowerCase() : "";
  for (const [k, list] of Object.entries(KIND_EXT)) if (list.includes(ext)) return k as PreviewKind;
  return "none";
}

/** Can this file be previewed (its kind, and not too big)? */
export const canPreview = (name: string, size: number) => previewKind(name) !== "none" && size <= PREVIEW_MAX;

export type Preview = {
  id?: string;
  node: string;
  root: string;
  /** Inside `root`. */
  file: string;
  name: string;
  size: number;
  kind: PreviewKind;
  state: "loading" | "ready" | "failed";
  done: number;
  path?: string;
  error?: string;
};

const [current, setCurrent] = createSignal<Preview | null>(null);
export const preview = current;
const ids = new Set<string>();
/** A transfer id of a preview: not a download, so not listed as one. */
export const isPreview = (id: string) => ids.has(id);

let listening: Promise<unknown> | undefined;
function listenOnce() {
  listening ??= Promise.all([
    listen<{ id: string; done: number }>("file-progress", (e) => {
      const p = current();
      if (p?.id === e.payload.id && p.state === "loading") setCurrent({ ...p, done: e.payload.done });
    }),
    listen<{ id: string; reason: string }>("file-failed", (e) => {
      const p = current();
      if (p?.id === e.payload.id) setCurrent({ ...p, state: "failed", error: e.payload.reason });
    }),
    listen<{ id: string; path: string }>("preview-ready", (e) => {
      const p = current();
      if (p?.id === e.payload.id) setCurrent({ ...p, state: "ready", path: e.payload.path });
    }),
  ]);
  return listening;
}

/** Open the viewer on a file of `node`'s shared folder `root`. */
export async function openPreview(node: string, root: string, file: string, name: string, size: number) {
  await listenOnce();
  const p: Preview = { node, root, file, name, size, kind: previewKind(name), state: "loading", done: 0 };
  setCurrent(p);
  try {
    const id = await unwrap(commands.previewFile(node, root, file));
    ids.add(id);
    // Still the one open (not closed or replaced meanwhile)?
    if (current() === p) setCurrent({ ...p, id });
  } catch (err) {
    if (current() === p) setCurrent({ ...p, state: "failed", error: friendlyError(err) });
  }
}

export const closePreview = () => setCurrent(null);

// Mock UI only: `?preview=1` opens a picture's preview (for screenshots).
if (import.meta.env.MODE === "mock" && new URLSearchParams(location.search).has("preview")) {
  setTimeout(() => void openPreview("pixel8", "Pictures", "Camera/IMG_2041.jpg", "IMG_2041.jpg", 3_200_000), 800);
}
