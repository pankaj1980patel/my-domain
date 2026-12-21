// Browse another device's shared folders: look, download, and (when that
// device has allowed this computer to change files) upload, make folders,
// rename, copy, move, delete and open there, like Android's remote files.
// Only shown when the device says it can be browsed (`shared_folders` in
// its status). The listing is asked for with listFolder and answered by a
// `folder-listing` event carrying the same request id; a change is asked
// with a remote* command and answered by `folder-op-done` with its id; an
// upload is an ordinary file send with a destination folder
// (`file-sent` / `file-failed`). The device decides: without its owner's
// "change files" yes every change comes back `not_allowed`.

import { createEffect, createSignal, For, on, onCleanup, onMount, Show } from "solid-js";
import { listen } from "@tauri-apps/api/event";
import { getCurrentWebview } from "@tauri-apps/api/webview";
import { commands } from "../../bindings";
import { openFile, peerName, setState, state, unwrap } from "../../lib/core";
import { friendlyError, humanSize } from "../../lib/words";
import { toast } from "../../components/ui";
import { askConfirm } from "../../components/Confirm";
import { t } from "../../i18n";
import { Icon } from "../../components/Icon";
import { child, filtered, ICON_OF, kindOf, parent, reasonOf, sorted, validName } from "./browseOps";
import type { Entry, SortKey } from "./browseOps";
import "../../styles/browse.css";
import { canPreview, openPreview, previewKind } from "../../lib/preview";

/** The `folder-listing` event: one page of a folder, or why there's none. */
type Listing = {
  from: string;
  req: string;
  root: string;
  path: string;
  entries: Entry[];
  next?: number | null;
  error?: string | null;
};

export default function BrowseTile(props: { node: string }) {
  const shown = () => state.status[props.node]?.sharedFolders !== undefined;
  return (
    <Show when={shown()}>
      <Browser node={props.node} />
    </Show>
  );
}

function Browser(props: { node: string }) {
  const [open, setOpen] = createSignal(false);
  // Where we are: `root` "" is the list of shared folders, `path` is inside it.
  const [root, setRoot] = createSignal("");
  const [path, setPath] = createSignal("");
  const [entries, setEntries] = createSignal<Entry[]>([]);
  const [next, setNext] = createSignal<number>();
  const [error, setError] = createSignal<string>();
  const [loading, setLoading] = createSignal(false);
  // Downloads started here, by file location, to show them as under way.
  const [downloads, setDownloads] = createSignal<Record<string, string>>({});
  const name = () => peerName(props.node);

  // Does the device take changes (an older app doesn't)? Whether it
  // *allows* them is its owner's yes, learned from the first answer.
  const [canChange, setCanChange] = createSignal(false);
  const [query, setQuery] = createSignal("");
  const [sortKey, setSortKey] = createSignal<SortKey>("name");
  const [asc, setAsc] = createSignal(true);
  const [selecting, setSelecting] = createSignal(false);
  const [picked, setPicked] = createSignal<Set<string>>(new Set());
  const [clip, setClip] = createSignal<{ root: string; items: string[]; move: boolean }>();
  const [form, setForm] = createSignal<{ kind: "rename" | "mkdir"; target?: Entry; text: string }>();
  const [working, setWorking] = createSignal(false);
  // Under a drag: a folder's name, or "here" for the folder shown.
  const [dropOver, setDropOver] = createSignal<string>();
  let searchBox: HTMLInputElement | undefined;

  const shown = () => sorted(filtered(entries(), query()), sortKey(), asc());
  const isPicked = (e: Entry) => picked().has(e.name);
  const chosen = () => entries().filter((e) => picked().has(e.name));
  const clearPick = () => {
    setPicked(new Set<string>());
    setSelecting(false);
  };
  const togglePick = (e: Entry) =>
    setPicked((cur) => {
      const n = new Set(cur);
      if (!n.delete(e.name)) n.add(e.name);
      return n;
    });

  // Answers to changes: a `folder-op-done` can beat the command's own
  // return, so unclaimed ones wait.
  type Req = ReturnType<typeof commands.listFolder>;
  type Done = { ok: boolean; error?: string | null };
  const waiters = new Map<string, (d: Done) => void>();
  const doneEarly = new Map<string, Done>();
  const waitOp = (req: string) =>
    new Promise<Done>((resolve) => {
      const early = doneEarly.get(req);
      if (early) {
        doneEarly.delete(req);
        return resolve(early);
      }
      const tm = setTimeout(() => {
        waiters.delete(req);
        resolve({ ok: false, error: "no answer" });
      }, 60000);
      waiters.set(req, (d) => {
        clearTimeout(tm);
        resolve(d);
      });
    });

  /** A device's reason for a refused change, in plain words. */
  const why = (raw: string | null | undefined) => {
    const n = name();
    switch (reasonOf(raw)) {
      case "notAllowed":
        return t("browse.op.notAllowed", { name: n });
      case "taken":
        return t("browse.op.taken");
      case "notEmpty":
        return t("browse.op.notEmpty");
      case "notFound":
        return t("browse.error.notFound");
      case "notShared":
        return t("browse.error.notShared", { name: n });
      case "badName":
        return t("browse.op.badName");
      case "itself":
        return t("browse.op.itself");
      case "access":
        return t("browse.op.access", { name: n });
      case "notOpenable":
        return t("browse.op.notOpenable");
      case "busy":
        return t("browse.op.busy", { name: n });
      case "hasShare":
        return t("browse.op.hasShare");
      case "noAnswer":
        return t("browse.noAnswer", { name: n });
      default:
        return t("browse.op.other", { name: n, reason: raw ?? "" });
    }
  };

  /** Ask for one change and wait for the device's answer: undefined when it
   *  was done, else why not. */
  const perform = async (ask: () => Req) => {
    try {
      const done = await waitOp(await unwrap(ask()));
      return done.ok ? undefined : why(done.error);
    } catch (e) {
      return friendlyError(e);
    }
  };

  /** One change per item, one after the other; stops at the first refusal. */
  const runAll = async (items: string[], ask: (item: string) => Req, doneText: string) => {
    if (!items.length || working()) return;
    setWorking(true);
    let failed: string | undefined;
    let ok = 0;
    for (const item of items) {
      failed = await perform(() => ask(item));
      if (failed) break;
      ok++;
    }
    setWorking(false);
    if (ok) reload();
    if (failed) toast(ok ? t("browse.op.partial", { n: ok, reason: failed }) : failed, "error");
    else toast(doneText, "ok");
    return !failed;
  };

  const reload = () => ask(root(), path());

  // The request we're waiting for; replies to older ones are dropped. A
  // reply can beat listFolder's answer, so unclaimed ones wait in `early`.
  let want: string | undefined;
  let append = false;
  let timer: ReturnType<typeof setTimeout> | undefined;
  const early = new Map<string, Listing>();

  const stopTimer = () => {
    if (timer) clearTimeout(timer);
    timer = undefined;
  };
  const take = (l: Listing) => {
    want = undefined;
    stopTimer();
    setLoading(false);
    // A later page that fails keeps what is already shown.
    if (l.error && append) {
      toast(t("browse.error.other", { name: name(), reason: l.error }), "error");
      return;
    }
    if (l.error) {
      setError(l.error);
      setEntries([]);
      setNext(undefined);
      return;
    }
    setError(undefined);
    setEntries((cur) => (append ? [...cur, ...(l.entries ?? [])] : (l.entries ?? [])));
    setNext(l.next ?? undefined);
  };

  const ask = async (r: string, p: string, offset = 0) => {
    want = undefined;
    append = offset > 0;
    setLoading(true);
    if (!append) {
      // Another folder: what was picked, typed or half-done there is gone.
      if (r !== root() || p !== path()) {
        clearPick();
        setQuery("");
        setForm(undefined);
      }
      setRoot(r);
      setPath(p);
      setEntries([]);
      setNext(undefined);
      setError(undefined);
      void commands.filesSupported(props.node).then(setCanChange, () => {});
    }
    try {
      const req = await unwrap(commands.listFolder(props.node, r, p, offset));
      want = req;
      // A device that is off never answers: say so after a while.
      stopTimer();
      timer = setTimeout(() => {
        if (want !== req) return;
        want = undefined;
        setLoading(false);
        if (append) toast(t("browse.noAnswer", { name: name() }), "error");
        else setError("no answer");
      }, 30000);
      const got = early.get(req);
      early.clear();
      if (got) take(got);
    } catch (e) {
      setLoading(false);
      toast(friendlyError(e), "error");
    }
  };

  // --- uploads: files from this computer into a folder there ---
  const uploads = new Set<string>();
  const seen = new Map<string, string | null>();
  const openWhenDone = new Set<string>();
  let uploaded = 0;
  let uploadDest = "";
  /** An upload ended: `reason` null if it went in. A fast one can end
   *  before its id is known here, so unclaimed ends wait in `seen`. */
  const settle = (id: string, reason: string | null) => {
    if (!uploads.delete(id)) {
      if (seen.size > 200) seen.clear();
      seen.set(id, reason);
      return;
    }
    if (reason === null) uploaded++;
    else toast(why(reason), "error");
    if (uploads.size) return;
    if (uploaded) {
      toast(t("browse.upload.done", { n: uploaded, name: name() }), "ok");
      if (uploadDest === `${root()}/${path()}`) reload();
    }
    uploaded = 0;
  };
  /** The folder a drag is over: a folder row's name, "here" for the shown
   *  folder, nothing when it's not over this card. */
  const dropZone = (px: number, py: number) => {
    const r = window.devicePixelRatio || 1;
    const el = document.elementFromPoint(px / r, py / r);
    if (!el?.closest("[data-browse-drop]")) return undefined;
    return el.closest<HTMLElement>("[data-folder]")?.dataset.folder ?? "here";
  };
  const sendUp = async (paths: string[], at: string) => {
    let r = root();
    let p = path();
    if (at !== "here") {
      if (r) p = child(p, at);
      else {
        r = at;
        p = "";
      }
    }
    if (!r) return toast(t("browse.upload.pickFolder"), "info");
    uploadDest = `${r}/${p}`;
    let n = 0;
    for (const f of paths) {
      try {
        const id = await unwrap(commands.uploadFile(props.node, f, r, p));
        uploads.add(id);
        n++;
        if (seen.has(id)) {
          const end = seen.get(id) ?? null;
          seen.delete(id);
          settle(id, end);
        }
      } catch (e) {
        toast(friendlyError(e), "error");
      }
    }
    if (n) toast(t("browse.upload.started", { n, name: name() }), "ok");
  };
  const pickUp = async () => {
    const paths = await commands.pickFiles();
    if (paths.length) void sendUp(paths, "here");
  };

  // --- changes there ---
  const downloadAll = async (items: Entry[], open = false) => {
    const files = items.filter((e) => !e.dir);
    if (!files.length) return toast(t("browse.foldersOnly"), "info");
    for (const e of files) await download(e, open, files.length > 1);
    if (files.length > 1) toast(t("browse.startedMany", { n: files.length, name: name() }), "ok");
    if (files.length < items.length) toast(t("browse.skippedFolders"), "info");
  };
  const remove = async (items: Entry[]) => {
    if (!items.length) return;
    const one = items.length === 1 ? items[0] : undefined;
    const yes = await askConfirm({
      title: one ? t("browse.delete.title", { file: one.name }) : t("browse.delete.manyTitle", { n: items.length }),
      body: t(one ? (one.dir ? "browse.delete.folderBody" : "browse.delete.fileBody") : "browse.delete.manyBody", { name: name() }),
      action: t("browse.delete"),
    });
    if (!yes) return;
    const r = root();
    const p = path();
    const dirs = new Set(items.filter((e) => e.dir).map((e) => e.name));
    const ok = await runAll(
      items.map((e) => e.name),
      (n) => commands.remoteDelete(props.node, r, child(p, n), dirs.has(n)),
      one ? t("browse.deleted", { file: one.name }) : t("browse.deletedMany", { n: items.length }),
    );
    if (ok) clearPick();
  };
  const submitForm = async () => {
    const f = form();
    if (!f) return;
    const text = f.text.trim();
    if (!validName(text) || text === f.target?.name) return;
    const r = root();
    const p = path();
    setForm(undefined);
    setWorking(true);
    const failed =
      f.kind === "rename" && f.target
        ? await perform(() => commands.remoteRename(props.node, r, child(p, f.target!.name), text))
        : await perform(() => commands.remoteMkdir(props.node, r, p, text));
    setWorking(false);
    if (failed) {
      toast(failed, "error");
      setForm({ ...f, text });
    } else {
      toast(t(f.kind === "rename" ? "browse.renamed" : "browse.created", { file: text }), "ok");
      clearPick();
      reload();
    }
  };
  const toClip = (items: Entry[], move: boolean) => {
    setClip({ root: root(), items: items.map((e) => child(path(), e.name)), move });
    clearPick();
    toast(t(move ? "browse.clip.cut" : "browse.clip.copied", { n: items.length }), "info");
  };
  const paste = async () => {
    const c = clip();
    if (!c || !root()) return;
    const r = root();
    const p = path();
    // Moving something to the folder it is in does nothing.
    const items = c.move ? c.items.filter((it) => !(c.root === r && parent(it) === p)) : c.items;
    const ok = await runAll(
      items,
      (it) => commands.remotePaste(props.node, c.root, it, r, p, !c.move),
      t(c.move ? "browse.moved" : "browse.copied", { n: items.length }),
    );
    if (ok || !items.length) setClip(undefined);
  };
  const openThere = async (e: Entry) => {
    const r = root();
    const p = child(path(), e.name);
    const failed = await perform(() => commands.remoteOpen(props.node, r, p));
    if (failed) toast(failed, "error");
    else toast(t("browse.openingThere", { file: e.name, name: name() }), "ok");
  };

  const onKey = (ev: KeyboardEvent) => {
    const tag = (ev.target as HTMLElement).tagName;
    if (tag === "INPUT" && ev.key !== "Escape") return;
    const mod = ev.metaKey || ev.ctrlKey;
    if (ev.key === "Escape") {
      if (form()) setForm(undefined);
      else if (selecting() || picked().size) clearPick();
      else if (query()) setQuery("");
    } else if (mod && ev.key.toLowerCase() === "f") {
      ev.preventDefault();
      searchBox?.focus();
    } else if (mod && ev.key.toLowerCase() === "a" && selecting()) {
      ev.preventDefault();
      setPicked(new Set(shown().map((e) => e.name)));
    } else if (ev.key === "Delete" && canChange() && chosen().length) {
      ev.preventDefault();
      void remove(chosen());
    } else if (ev.key === "F2" && canChange() && chosen().length === 1) {
      ev.preventDefault();
      setForm({ kind: "rename", target: chosen()[0], text: chosen()[0].name });
    }
  };

  // Cleanup is registered before the first await (after one there is no owner,
  // so it would never run): `gone` + the collected unlisten fns.
  let gone = false;
  const unlistens: Array<() => void> = [];
  const keep = (f: () => void) => (gone ? f() : void unlistens.push(f));
  onCleanup(() => {
    gone = true;
    unlistens.splice(0).forEach((f) => f());
    stopTimer();
  });
  onMount(async () => {
    const unlisten = await listen<Listing>("folder-listing", (e) => {
      const l = e.payload;
      if (l.from !== props.node) return;
      if (l.req === want) take(l);
      else if (!want) early.set(l.req, l);
    });
    keep(unlisten);
    const more = await Promise.all([
      listen<{ from: string; req: string; ok: boolean; error?: string | null }>("folder-op-done", (e) => {
        const d = e.payload;
        if (d.from !== props.node) return;
        const w = waiters.get(d.req);
        if (w) {
          waiters.delete(d.req);
          w(d);
        } else doneEarly.set(d.req, d);
      }),
      // An upload went in, or the device refused it.
      listen<{ id: string }>("file-sent", (e) => settle(e.payload.id, null)),
      listen<{ id: string; reason: string }>("file-failed", (e) => settle(e.payload.id, e.payload.reason || "failed")),
      // A download started with "Download and open" has arrived.
      listen<{ id: string; path: string }>("file-received", (e) => {
        if (!openWhenDone.delete(e.payload.id)) return;
        openFile(e.payload.path).catch((err) => toast(friendlyError(err), "error"));
      }),
      getCurrentWebview().onDragDropEvent((ev) => {
        const p = ev.payload;
        if (p.type === "leave") return setDropOver(undefined);
        const at = canChange() ? dropZone(p.position.x, p.position.y) : undefined;
        if (p.type === "drop") {
          setDropOver(undefined);
          if (at !== undefined && p.paths.length) void sendUp(p.paths, at);
        } else setDropOver(at);
      }),
    ]);
    more.forEach(keep);
    if (gone) return;
    void commands.filesSupported(props.node).then(setCanChange, () => {});
    // The tab was chosen: show the folders without another click.
    if (!open()) start();
  });

  // Another device's page: start over.
  createEffect(
    on(
      () => props.node,
      () => {
        want = undefined;
        stopTimer();
        setRoot("");
        setPath("");
        setEntries([]);
        setDownloads({});
        clearPick();
        setClip(undefined);
        setForm(undefined);
        setQuery("");
        setCanChange(false);
        waiters.clear();
        doneEarly.clear();
        uploads.clear();
        start();
      },
      { defer: true },
    ),
  );

  const start = () => {
    setOpen(true);
    ask("", "");
  };

  /** The folders above the current one, for the path line. */
  const crumbs = () => {
    if (!root()) return [];
    const parts = path() ? path().split("/") : [];
    return [
      { label: root(), path: "" },
      ...parts.map((part, i) => ({ label: part, path: parts.slice(0, i + 1).join("/") })),
    ];
  };

  const up = () => {
    if (!root()) return;
    if (!path()) return ask("", "");
    ask(root(), path().split("/").slice(0, -1).join("/"));
  };

  const inside = (e: Entry) => (root() ? (path() ? `${path()}/${e.name}` : e.name) : "");
  const openFolder = (e: Entry) => (root() ? ask(root(), inside(e)) : ask(e.name, ""));
  const key = (file: string) => `${root()}/${file}`;

  const busy = (e: Entry) => {
    const id = downloads()[key(inside(e))];
    const x = id ? state.transfers[id] : undefined;
    return !!x && (x.state === "waiting" || x.state === "receiving");
  };

  const download = async (e: Entry, open = false, quiet = false) => {
    const file = inside(e);
    try {
      const id = await unwrap(commands.downloadFile(props.node, root(), file));
      if (!state.transfers[id]) {
        setState("transfers", id, {
          id,
          node: props.node,
          name: e.name,
          done: 0,
          total: e.size,
          incoming: true,
          state: "waiting",
          ts: Date.now(),
        });
      }
      setDownloads((d) => ({ ...d, [key(file)]: id }));
      if (open) openWhenDone.add(id);
      if (!quiet) toast(t(open ? "browse.startedOpen" : "browse.started", { file: e.name, name: name() }), "ok");
    } catch (err) {
      toast(friendlyError(err), "error");
    }
  };

  /** The device's reason, in plain words. */
  const problem = () => {
    const r = (error() ?? "").toLowerCase();
    if (r === "no answer") return t("browse.noAnswer", { name: name() });
    if (r.includes("isn't shared")) return t("browse.error.notShared", { name: name() });
    if (r.includes("missing")) return t("browse.error.missing", { name: name() });
    if (r.includes("not found") || r.includes("not a folder")) return t("browse.error.notFound");
    if (r.includes("can't read") || r.includes("permission")) return t("browse.error.cantRead", { name: name() });
    return t("browse.error.other", { name: name(), reason: error() ?? "" });
  };

  const date = (secs: number) =>
    secs ? new Date(secs * 1000).toLocaleDateString(undefined, { year: "numeric", month: "short", day: "numeric" }) : "";
  const info = (e: Entry) => {
    const d = date(e.modified);
    return d ? t("browse.fileInfo", { size: humanSize(e.size), date: d }) : humanSize(e.size);
  };

  const sortLabel = () => t(`browse.sort.${sortKey()}`);
  const one = () => (chosen().length === 1 ? chosen()[0] : undefined);

  return (
    <article
      class="tile tile-wide"
      data-browse-drop={canChange() ? "" : undefined}
      classList={{ "bw-drop-here": dropOver() === "here" }}
      onKeyDown={onKey}
    >
      <div class="tile-head">
        <h2>{t("browse.title")}</h2>
        <Show when={open()}>
          <div class="row">
            <button
              class="btn btn-ghost btn-sm"
              disabled={!root() || loading()}
              onClick={up}
              aria-label={t("browse.upLabel")}
              title={t("browse.upLabel")}
            >
              <Icon name="arrow-left" />
              {t("browse.up")}
            </button>
            <button class="btn btn-ghost btn-sm" disabled={loading()} onClick={reload} title={t("browse.refreshTip")}>
              <Icon name="refresh" />
              {t("photos.refresh")}
            </button>
          </div>
        </Show>
      </div>
      <p class="muted small">{t("browse.hint", { name: name() })}</p>
      <Show
        when={open()}
        fallback={
          <button class="btn btn-soft" onClick={start}>
            <Icon name="folder-open" />
            {t("browse.open", { name: name() })}
          </button>
        }
      >
        <nav class="browse-crumbs small" aria-label={t("browse.crumbsLabel")}>
          <button class="link" disabled={!root()} onClick={() => ask("", "")}>
            {t("browse.top")}
          </button>
          <For each={crumbs()}>
            {(c, i) => (
              <>
                <span class="muted" aria-hidden="true">
                  /
                </span>
                <button class="link" disabled={i() === crumbs().length - 1} onClick={() => ask(root(), c.path)}>
                  {c.label}
                </button>
              </>
            )}
          </For>
        </nav>

        <Show when={root() && !error()}>
          <div class="bw-bar">
            <label class="bw-search">
              <span class="sr-only">{t("browse.search")}</span>
              <input
                ref={searchBox}
                type="search"
                value={query()}
                placeholder={t("browse.search")}
                title={t("browse.searchTip")}
                onInput={(e) => setQuery(e.currentTarget.value)}
              />
            </label>
            <label class="bw-sort" title={t("browse.sortTip")}>
              <span class="sr-only">{t("browse.sort")}</span>
              <select value={sortKey()} onChange={(e) => setSortKey(e.currentTarget.value as SortKey)} aria-label={sortLabel()}>
                <option value="name">{t("browse.sort.name")}</option>
                <option value="date">{t("browse.sort.date")}</option>
                <option value="size">{t("browse.sort.size")}</option>
              </select>
            </label>
            <button
              class="btn btn-ghost btn-sm"
              onClick={() => setAsc(!asc())}
              aria-pressed={!asc()}
              title={asc() ? t("browse.sort.asc") : t("browse.sort.desc")}
            >
              <Icon name="chevron-down" class={asc() ? "" : "bw-flip"} />
              {asc() ? t("browse.sort.asc") : t("browse.sort.desc")}
            </button>
            <button
              class="btn btn-ghost btn-sm"
              classList={{ "bw-on": selecting() }}
              aria-pressed={selecting()}
              onClick={() => (selecting() ? clearPick() : setSelecting(true))}
              title={t("browse.selectTip")}
            >
              <Icon name="square-check" />
              {t("browse.select")}
            </button>
            <Show when={canChange()}>
              <button class="btn btn-ghost btn-sm" disabled={working()} onClick={() => setForm({ kind: "mkdir", text: "" })} title={t("browse.newFolderTip")}>
                <Icon name="plus" />
                {t("browse.newFolder")}
              </button>
              <button class="btn btn-soft btn-sm" disabled={working()} onClick={pickUp} title={t("browse.uploadTip", { name: name() })}>
                <Icon name="send-file" />
                {t("browse.upload")}
              </button>
            </Show>
          </div>
          <Show when={!canChange()}>
            <p class="muted small">{t("browse.needsUpdate", { name: name() })}</p>
          </Show>
        </Show>

        <Show when={form()} keyed>
          {(f) => (
            <form
              class="bw-form"
              onSubmit={(e) => {
                e.preventDefault();
                void submitForm();
              }}
            >
              <label class="bw-form-field">
                <span class="small">{f.kind === "rename" ? t("browse.renameLabel", { file: f.target?.name ?? "" }) : t("browse.newFolderLabel")}</span>
                <input
                  type="text"
                  value={f.text}
                  ref={(el) => queueMicrotask(() => (el.focus(), el.select()))}
                  onInput={(e) => setForm({ ...f, text: e.currentTarget.value })}
                  aria-invalid={f.text.trim() !== "" && !validName(f.text.trim())}
                />
              </label>
              <Show when={f.text.trim() !== "" && !validName(f.text.trim())}>
                <span class="small text-error" role="alert">
                  {t("browse.op.badName")}
                </span>
              </Show>
              <button class="btn btn-soft btn-sm" type="submit" disabled={!validName(f.text.trim()) || f.text.trim() === f.target?.name}>
                <Icon name="check" />
                {f.kind === "rename" ? t("browse.rename") : t("browse.create")}
              </button>
              <button class="btn btn-ghost btn-sm" type="button" onClick={() => setForm(undefined)}>
                <Icon name="close" />
                {t("settings.cancel")}
              </button>
            </form>
          )}
        </Show>

        <Show when={clip()} keyed>
          {(c) => (
            <div class="bw-clip" role="status">
              <span class="small grow">{t(c.move ? "browse.clip.moving" : "browse.clip.copying", { n: c.items.length })}</span>
              <button class="btn btn-soft btn-sm" disabled={!root() || working()} onClick={paste} title={root() ? undefined : t("browse.clip.openFirst")}>
                <Icon name="clipboard" />
                {t("browse.paste")}
              </button>
              <button class="btn btn-ghost btn-sm" onClick={() => setClip(undefined)}>
                <Icon name="close" />
                {t("settings.cancel")}
              </button>
            </div>
          )}
        </Show>

        <Show when={selecting()}>
          <div class="bw-bar bw-selbar" role="toolbar" aria-label={t("browse.selectionLabel")}>
            <span class="small bw-count" aria-live="polite">
              {t("browse.selected", { n: picked().size })}
            </span>
            <button class="btn btn-ghost btn-sm" onClick={() => setPicked(new Set(shown().map((e) => e.name)))} title={t("browse.selectAllTip")}>
              <Icon name="check-check" />
              {t("browse.selectAll")}
            </button>
            <button class="btn btn-ghost btn-sm" disabled={!picked().size} onClick={() => void downloadAll(chosen())}>
              <Icon name="download" />
              {t("browse.download")}
            </button>
            <Show when={canChange()}>
              <button class="btn btn-ghost btn-sm" disabled={!picked().size} onClick={() => toClip(chosen(), false)}>
                <Icon name="copy" />
                {t("browse.copy")}
              </button>
              <button class="btn btn-ghost btn-sm" disabled={!picked().size} onClick={() => toClip(chosen(), true)}>
                <Icon name="arrow-right" />
                {t("browse.move")}
              </button>
              <button
                class="btn btn-ghost btn-sm"
                disabled={!one()}
                onClick={() => setForm({ kind: "rename", target: one(), text: one()?.name ?? "" })}
                title={t("browse.renameTip")}
              >
                <Icon name="edit" />
                {t("browse.rename")}
              </button>
              <button class="btn btn-ghost btn-sm bw-danger" disabled={!picked().size || working()} onClick={() => void remove(chosen())} title={t("browse.deleteTip")}>
                <Icon name="delete" />
                {t("browse.delete")}
              </button>
            </Show>
            <button class="btn btn-ghost btn-sm" onClick={clearPick}>
              <Icon name="close" />
              {t("browse.done")}
            </button>
          </div>
        </Show>

        <Show
          when={!error()}
          fallback={
            <div class="stack">
              <p class="small text-error">{problem()}</p>
              <div class="row">
                <button class="btn btn-ghost btn-sm" onClick={reload}>
                  <Icon name="refresh" />
                  {t("browse.retry")}
                </button>
              </div>
            </div>
          }
        >
          <ul class="browse-list bw-list">
            <For each={shown()}>
              {(e) => (
                <li
                  class="browse-row bw-row"
                  classList={{ "bw-picked": isPicked(e), "bw-over": e.dir && dropOver() === e.name }}
                  data-folder={e.dir && canChange() ? e.name : undefined}
                >
                  <Show when={selecting()}>
                    <input
                      type="checkbox"
                      checked={isPicked(e)}
                      onChange={() => togglePick(e)}
                      aria-label={t("browse.pickLabel", { file: e.name })}
                    />
                  </Show>
                  <span class="bw-kind" aria-hidden="true">
                    <Icon name={ICON_OF[kindOf(e)]} />
                  </span>
                  <Show
                    when={e.dir}
                    fallback={
                      <Show
                        when={canPreview(e.name, e.size)}
                        fallback={
                          <div class="browse-name grow">
                            <span class="browse-file" title={e.name}>
                              {e.name}
                            </span>
                            <span class="muted small">{info(e)}</span>
                          </div>
                        }
                      >
                        {/* A click on the name previews it. */}
                        <button
                          class="browse-name browse-preview grow"
                          onClick={() => (selecting() ? togglePick(e) : void openPreview(props.node, root(), inside(e), e.name, e.size))}
                          aria-label={t("preview.label", { file: e.name })}
                          title={e.name}
                        >
                          <span class="browse-file">{e.name}</span>
                          <span class="muted small">{info(e)}</span>
                        </button>
                      </Show>
                    }
                  >
                    <button
                      class="browse-folder grow"
                      onClick={() => (selecting() ? togglePick(e) : openFolder(e))}
                      aria-label={t("browse.openLabel", { folder: e.name })}
                      title={e.name}
                    >
                      <span class="browse-file">{e.name}</span>
                      <span class="muted small">{date(e.modified) || t("browse.folder")}</span>
                    </button>
                  </Show>
                  <Show when={!selecting()}>
                    <div class="bw-actions">
                      <Show when={!e.dir}>
                        <Show when={previewKind(e.name) !== "none"}>
                          <button
                            class="btn btn-ghost btn-sm bw-icon"
                            onClick={() =>
                              canPreview(e.name, e.size)
                                ? void openPreview(props.node, root(), inside(e), e.name, e.size)
                                : toast(t("preview.tooBig", { file: e.name }), "info")
                            }
                            aria-label={t("preview.label", { file: e.name })}
                            title={t("preview.label", { file: e.name })}
                          >
                            <Icon name="eye" />
                          </button>
                        </Show>
                        <button
                          class="btn btn-ghost btn-sm bw-icon"
                          disabled={busy(e)}
                          onClick={() => download(e)}
                          aria-label={busy(e) ? t("browse.downloading") : t("browse.downloadLabel", { file: e.name })}
                          title={busy(e) ? t("browse.downloading") : t("browse.downloadLabel", { file: e.name })}
                        >
                          <Icon name={busy(e) ? "link-connecting" : "download"} class={busy(e) ? "feat-spin" : undefined} />
                        </button>
                        <button
                          class="btn btn-ghost btn-sm bw-icon"
                          disabled={busy(e)}
                          onClick={() => download(e, true)}
                          aria-label={t("browse.downloadOpenLabel", { file: e.name })}
                          title={t("browse.downloadOpenLabel", { file: e.name })}
                        >
                          <Icon name="arrow-down-left" />
                        </button>
                        <Show when={canChange()}>
                          <button
                            class="btn btn-ghost btn-sm bw-icon"
                            onClick={() => openThere(e)}
                            aria-label={t("browse.openThereLabel", { file: e.name, name: name() })}
                            title={t("browse.openThereLabel", { file: e.name, name: name() })}
                          >
                            <Icon name="arrow-up-right" />
                          </button>
                        </Show>
                      </Show>
                      {/* A shared folder itself can't be renamed or deleted. */}
                      <Show when={canChange() && root()}>
                        <button
                          class="btn btn-ghost btn-sm bw-icon"
                          onClick={() => setForm({ kind: "rename", target: e, text: e.name })}
                          aria-label={t("browse.renameLabel", { file: e.name })}
                          title={t("browse.renameLabel", { file: e.name })}
                        >
                          <Icon name="edit" />
                        </button>
                        <button
                          class="btn btn-ghost btn-sm bw-icon bw-danger"
                          onClick={() => void remove([e])}
                          aria-label={t("browse.delete.title", { file: e.name })}
                          title={t("browse.delete.title", { file: e.name })}
                        >
                          <Icon name="delete" />
                        </button>
                      </Show>
                    </div>
                  </Show>
                </li>
              )}
            </For>
          </ul>
          <Show when={loading()}>
            <p class="muted small">{t("browse.loading", { name: name() })}</p>
          </Show>
          <Show when={working()}>
            <p class="muted small" role="status">
              {t("browse.working", { name: name() })}
            </p>
          </Show>
          <Show when={!loading() && entries().length === 0}>
            <p class="muted small">{root() ? t("browse.empty") : t("browse.nothingShared", { name: name() })}</p>
          </Show>
          <Show when={!loading() && entries().length > 0 && shown().length === 0}>
            <p class="muted small">{t("browse.noMatches")}</p>
          </Show>
          <Show when={canChange() && root() && !loading()}>
            <p class="muted small bw-dropnote">{t("browse.dropHint", { name: name() })}</p>
          </Show>
          <Show when={!loading() && next() !== undefined}>
            <button class="btn btn-ghost btn-sm" onClick={() => ask(root(), path(), next())}>
              <Icon name="chevron-down" />
              {t("browse.loadMore")}
            </button>
          </Show>
        </Show>
      </Show>
    </article>
  );
}
