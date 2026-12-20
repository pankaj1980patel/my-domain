// Synced folders with this device: the ones there are (and invitations from
// it), and "Sync a folder…": pick a folder here and how it syncs; the device
// is asked and picks where it goes there. Only offered once its status says
// its app can sync (`sync`), so an older app is never asked.

import { createSignal, For, Show } from "solid-js";
import { peerName, pickFolder, state, syncCreate } from "../../lib/core";
import { friendlyError } from "../../lib/words";
import { toast } from "../../components/ui";
import { modeLabel, SyncPairRow } from "../../components/SyncPairRow";
import { HelpLink } from "../../help/HelpLink";
import { t, type Key } from "../../i18n";
import { Icon } from "../../components/Icon";

const MODES = ["both", "send", "receive"] as const;
const MODE_ICON = { both: "reconnect", send: "arrow-up-right", receive: "arrow-down-left" } as const;

/** A home folder or a drive root: too much to keep in sync. */
function tooBig(path: string): boolean {
  const p = path.replace(/[\\/]+$/, "");
  return (
    p === "" ||
    /^[A-Za-z]:$/.test(p) ||
    /^\/(Users|home)\/[^/]+$/.test(p) ||
    /^[A-Za-z]:\\Users\\[^\\]+$/.test(p)
  );
}

export default function SyncTile(props: { node: string }) {
  const [path, setPath] = createSignal<string | null>(null);
  const [mode, setMode] = createSignal<string>("both");
  const [busy, setBusy] = createSignal(false);
  const name = () => peerName(props.node);
  const pairs = () => state.syncPairs.filter((p) => p.peer === props.node);
  const supported = () => state.status[props.node]?.sync === true;
  // No status yet (just started, or it hasn't answered): not "too old".
  const tooOld = () => !!state.status[props.node] && !supported();

  const choose = async () => {
    const picked = await pickFolder().catch(() => null);
    if (picked) setPath(picked);
  };
  const start = async () => {
    const p = path();
    if (!p) return;
    setBusy(true);
    try {
      await syncCreate(props.node, p, mode());
      toast(t("sync.asked", { name: name() }), "ok");
      setPath(null);
      setMode("both");
    } catch (e) {
      toast(friendlyError(e), "error");
    } finally {
      setBusy(false);
    }
  };

  return (
    <article class="tile">
      <div class="tile-head sync-tile-head">
        <h2>{t("sync.title")}</h2>
        <Show when={supported() && !path()}>
          <button class="btn btn-soft btn-sm" onClick={choose}>
            <Icon name="plus" />
            {t("sync.add")}
          </button>
        </Show>
      </div>
      <Show when={tooOld()}>
        <p class="muted small">{t("sync.needsUpdate", { name: name() })}</p>
      </Show>
      <Show when={pairs().length === 0}>
        <p class="muted small">
          {t("sync.hint", { name: name() })} <HelpLink topic="synced-folders" />
        </p>
      </Show>
      <Show when={pairs().length}>
        <ul class="sync-pairs">
          <For each={pairs()}>{(p) => <SyncPairRow pair={p} />}</For>
        </ul>
      </Show>
      <Show when={supported()}>
        <Show when={path()}>
          {(chosen) => (
            <div class="stack sync-new">
              <strong>{t("sync.newTitle", { name: name() })}</strong>
              <p class="small sync-pair-path" title={chosen()}>
                {t("sync.chosen", { path: chosen() })}
              </p>
              <Show when={tooBig(chosen())}>
                <p class="small sync-warn">
                  <Icon name="alert" /> {t("sync.bigFolder")}
                </p>
              </Show>
              <fieldset class="sync-modes">
                <legend class="small muted">{t("sync.modeLabel")}</legend>
                <For each={MODES}>
                  {(m) => (
                    <label class="row small">
                      <input
                        type="radio"
                        name={`sync-mode-${props.node}`}
                        value={m}
                        checked={mode() === m}
                        onChange={() => setMode(m)}
                      />
                      <Icon name={MODE_ICON[m]} />
                      <span>
                        {modeLabel(m)}
                        <span class="sync-mode-hint small">{t(`sync.mode.${m}.hint` as Key, { name: name() })}</span>
                      </span>
                    </label>
                  )}
                </For>
              </fieldset>
              <div class="row">
                <button class="btn btn-primary btn-sm" disabled={busy()} onClick={start}>
                  <Icon name="folder-sync" />
                  {t("sync.start")}
                </button>
                <button class="btn btn-ghost btn-sm" disabled={busy()} onClick={choose}>
                  <Icon name="folder-open" />
                  {t("sync.otherFolder")}
                </button>
                <button class="btn btn-ghost btn-sm" disabled={busy()} onClick={() => setPath(null)}>
                  <Icon name="close" />
                  {t("sync.cancel")}
                </button>
              </div>
            </div>
          )}
        </Show>
      </Show>
    </article>
  );
}
