// Pure helpers for the Browse card: what a device's reason means, what a
// name may be, and how a folder is sorted and filtered. Mirrors Android's
// RemoteFilesPlan so both screens say the same things.

import type { IconName } from "../../components/Icon";

export type Entry = { name: string; dir: boolean; size: number; modified: number };

export type SortKey = "name" | "date" | "size";

/** What a device's reason (or the core's) means. */
export type Reason =
  | "notAllowed"
  | "taken"
  | "notEmpty"
  | "notFound"
  | "notShared"
  | "badName"
  | "itself"
  | "access"
  | "notOpenable"
  | "busy"
  | "hasShare"
  | "noAnswer"
  | "other";

export function reasonOf(raw: string | null | undefined): Reason {
  const r = (raw ?? "").toLowerCase();
  if (!r) return "other";
  if (r.includes("not_allowed") || r.includes("not allowed")) return "notAllowed";
  if (r === "not_openable") return "notOpenable";
  if (r === "busy") return "busy";
  if (r === "no answer") return "noAnswer";
  if (r.includes("shared folder is inside")) return "hasShare";
  if (r.includes("name is taken") || r.includes("already exists")) return "taken";
  if (r.includes("isn't empty")) return "notEmpty";
  if (r.includes("isn't shared")) return "notShared";
  if (r.includes("name isn't allowed")) return "badName";
  if (r.includes("into itself")) return "itself";
  if (r.includes("not found") || r.includes("missing")) return "notFound";
  if (r.includes("permission denied") || r.includes("can't read") || r.includes("couldn't do that")) return "access";
  return "other";
}

/** A name for something new (a rename, a new folder): what the device
 *  accepts: plain, not hidden, none of `/ \ : * ? " < > |`. */
export function validName(name: string): boolean {
  if (!name || name !== name.trim() || name.length > 200 || name.startsWith(".") || name.endsWith(".")) return false;
  // eslint-disable-next-line no-control-regex
  return !/[\u0000-\u001f\u007f/\\:*?"<>|]/.test(name);
}

export const child = (path: string, name: string) => (path ? `${path}/${name}` : name);
export const parent = (path: string) => (path.includes("/") ? path.slice(0, path.lastIndexOf("/")) : "");

/** Folders first, then by `key`. */
export function sorted(entries: Entry[], key: SortKey, asc: boolean): Entry[] {
  const dir = asc ? 1 : -1;
  const by = (a: Entry, b: Entry) => {
    if (key === "size") return a.size - b.size || a.name.localeCompare(b.name);
    if (key === "date") return a.modified - b.modified || a.name.localeCompare(b.name);
    return a.name.localeCompare(b.name, undefined, { sensitivity: "base", numeric: true });
  };
  return [...entries].sort((a, b) => (a.dir !== b.dir ? (a.dir ? -1 : 1) : dir * by(a, b)));
}

export function filtered(entries: Entry[], query: string): Entry[] {
  const q = query.trim().toLowerCase();
  return q ? entries.filter((e) => e.name.toLowerCase().includes(q)) : entries;
}

export type Kind = "folder" | "image" | "video" | "audio" | "document" | "archive" | "other";

const EXT: Record<Exclude<Kind, "folder" | "other">, string[]> = {
  image: ["jpg", "jpeg", "png", "gif", "webp", "heic", "heif", "bmp", "svg", "avif", "raw", "dng"],
  video: ["mp4", "mkv", "webm", "mov", "avi", "3gp", "m4v", "flv", "wmv"],
  audio: ["mp3", "m4a", "aac", "wav", "flac", "ogg", "opus", "wma", "amr", "mid"],
  document: ["pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "txt", "md", "csv", "rtf", "odt", "ods", "epub", "json", "xml", "html"],
  archive: ["zip", "rar", "7z", "tar", "gz", "bz2", "xz", "apk", "iso", "dmg"],
};

export function kindOf(e: Entry): Kind {
  if (e.dir) return "folder";
  const ext = e.name.includes(".") ? e.name.slice(e.name.lastIndexOf(".") + 1).toLowerCase() : "";
  for (const [k, list] of Object.entries(EXT)) if (list.includes(ext)) return k as Kind;
  return "other";
}

/** Each kind's icon and colour (the same colours as Android's file manager). */
export const ICON_OF: Record<Kind, IconName> = {
  folder: "files",
  image: "image",
  video: "video",
  audio: "music",
  document: "file-text",
  archive: "archive",
  other: "file",
};
export const HUE_OF: Record<Kind, Hue> = {
  folder: "cyan",
  image: "violet",
  video: "red",
  audio: "amber",
  document: "green",
  archive: "blue",
  other: "muted",
};
export type Hue = "cyan" | "violet" | "red" | "amber" | "green" | "blue" | "muted";

/** The home view's coloured shortcuts. */
export type Category = "downloads" | "images" | "camera" | "videos" | "audio" | "documents";
export type Shortcut = { category: Category; root: string; path: string };
export const CATEGORY_LOOK: Record<Category, { icon: IconName; hue: Hue }> = {
  downloads: { icon: "download", hue: "blue" },
  images: { icon: "image", hue: "violet" },
  camera: { icon: "camera", hue: "cyan" },
  videos: { icon: "video", hue: "red" },
  audio: { icon: "music", hue: "amber" },
  documents: { icon: "file-text", hue: "green" },
};

/** The shared folder that is a device's whole storage: a phone's "Storage"
 *  (all files access) or a computer's "Home"; undefined if neither. */
export function wholeRoot(roots: string[]): string | undefined {
  return ["Storage", "Home"].find((r) => roots.includes(r));
}

/** Which shortcuts a device offers, from its shared folders (`roots`) and,
 *  if it shares its whole storage, the folders at the top of it (`top`,
 *  undefined while unknown). One whose folder isn't there is left out.
 *  Mirrors Android's RemoteFilesPlan.shortcuts (plus Camera). */
export function shortcuts(roots: string[], top: string[] | undefined): Shortcut[] {
  const whole = wholeRoot(roots);
  const find = (...names: string[]): { root: string; path: string } | undefined => {
    for (const n of names) if (roots.includes(n)) return { root: n, path: "" };
    if (whole && top) {
      for (const n of names) {
        const hit = top.find((t) => t.toLowerCase() === n.toLowerCase());
        if (hit) return { root: whole, path: hit };
      }
    }
    return undefined;
  };
  const camera = roots.includes("Camera")
    ? { root: "Camera", path: "" }
    : whole && top?.some((t) => t === "DCIM")
      ? { root: whole, path: "DCIM/Camera" }
      : undefined;
  const list: Array<[Category, { root: string; path: string } | undefined]> = [
    ["downloads", find("Downloads", "Download") ?? find("my-domain")],
    ["images", find("Pictures", "Images")],
    ["camera", camera],
    ["videos", find("Videos", "Movies")],
    ["audio", find("Music", "Audio")],
    ["documents", find("Documents")],
  ];
  return list.filter((x): x is [Category, { root: string; path: string }] => !!x[1]).map(([category, at]) => ({ category, ...at }));
}

/** Percent of `total` used, given `free` (undefined: not known). */
export function usedPercent(free: number | undefined, total: number | undefined): number | undefined {
  if (free === undefined || total === undefined || total <= 0) return undefined;
  return Math.round(((total - Math.min(Math.max(free, 0), total)) * 100) / total);
}
