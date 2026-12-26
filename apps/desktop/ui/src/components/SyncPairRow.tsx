// One synced folder: how it stands (in sync, syncing N files, conflicts,
// paused, a problem), when it was last in sync, and Pause / Sync now / Open
// folder / Remove. Shown on the device's page and in Settings; an invitation
// (`invited`) gets Accept (pick where it goes) and Decline instead.

import { createSignal, Show } from "solid-js";
import {
  peerName,
  pickFolder,
  syncAccept,
  syncNow,
  syncOpenFolder,
  syncPause,
  syncRemove,
  type SyncPair,
} from "../lib/core";
import { foundId, isFound } from "../lib/search";
import { friendlyError, timeAgo } from "../lib/words";
import { toast } from "./ui";
import { t, tn, type Key } from "../i18n";
import { Icon, type IconName } from "./Icon";

const MODE_KEYS: Record<string, Key> = {
  both: "sync.mode.both",
  send: "sync.mode.send",
  receive: "sync.mode.receive",
};

export function modeLabel(mode: string): string {
  return t(MODE_KEYS[mode] ?? "sync.mode.both");
}

/** What the pair is doing, in words. */
function stateLine(p: SyncPair): string {
  const name = peerName(p.peer);
  switch (p.state) {
    case "invited":
      return t("sync.state.invited");
    case "pending":
      return t("sync.state.pending", { name });
    case "paused":
      return t("sync.state.paused");
    case "error":
      return t("sync.state.error", { error: p.error ?? "" });
    case "syncing":
      return tn("sync.state.syncing", Math.max(1, p.syncing));
    case "waiting":
      return t("sync.state.waiting", { name });
    default:
      return t("sync.state.inSync");
  }
}

/** The short word in the badge (the long line goes in the tooltip). */
function badgeText(p: SyncPair): string {
  const name = peerName(p.peer);
  switch (p.state) {
    case "error":
      return t("sync.badge.error");
    case "pending":
      return t("sync.badge.pending", { name });
    case "waiting":
      return t("sync.badge.waiting", { name });
    default:
      return stateLine(p);
  }
}

const BADGE_ICON: Record<string, IconName> = {
  in_sync: "ok",
  syncing: "refresh",
  paused: "pause",
  pending: "clock",
  invited: "clock",
  waiting: "link-offline",
  error: "alert",
};

export function SyncPairRow(props: { pair: SyncPair; showDevice?: boolean }) {
  const [busy, setBusy] = createSignal(false);
  const [confirming, setConfirming] = createSignal(false);
  const p = () => props.pair;
  const name = () => peerName(p().peer);
  const run = (f: () => Promise<void>, done?: string) => async () => {
    setBusy(true);
    try {
      await f();
      if (done) toast(done, "ok");
    } catch (e) {
      toast(friendlyError(e), "error");
    } finally {
      setBusy(false);
    }
  };
  const accept = run(async () => {
    const path = await pickFolder();
    if (!path) return;
    await syncAccept(p().id, path);
    toast(t("sync.accepted", { folder: p().name, name: name() }), "ok");
  });
  const remove = run(async () => {
    const invited = p().state === "invited";
    const folder = p().name;
    await syncRemove(p().id);
    setConfirming(false);
    if (!invited) toast(t("sync.removed", { folder }), "ok");
  });

  return (
    <li
      class="sync-pair"
      id={foundId("folders", p().id)}
      tabIndex={-1}
      aria-label={t("sync.aria", { folder: p().name, state: stateLine(p()) })}
      classList={{
        "sync-pair-problem": p().state === "error",
        "sync-pair-invited": p().state === "invited",
        "found-target": isFound("folders", p().id),
      }}
    >
      <div class="sync-pair-head">
        <strong class="sync-pair-name" title={p().name}>{p().name}</strong>
        <span class={`sync-badge sync-badge-${p().state}`} title={stateLine(p())}>
          <Icon name={BADGE_ICON[p().state] ?? "ok"} />
          <span class="sync-badge-text">{badgeText(p())}</span>
        </span>
      </div>
      <Show when={p().state === "error" && p().error}>
        <p class="small sync-pair-error">{p().error}</p>
      </Show>
      <Show when={p().state === "waiting"}>
        <p class="muted small">{t("sync.waitingHint", { name: name() })}</p>
      </Show>
      <Show
        when={p().state === "invited"}
        fallback={
          <>
            <p class="muted small sync-pair-path" title={p().path}>
              {props.showDevice ? t("sync.pathWith", { path: p().path, name: name() }) : p().path}
            </p>
            <p class="muted small">
              {modeLabel(p().mode)}
              <Show when={p().files > 0}> · {tn("sync.files", p().files)}</Show>
              <Show when={p().conflicts > 0}>
                {" · "}
                <span class="sync-note" title={t("sync.conflictsHint")}>
                  {tn("sync.conflicts", p().conflicts)}
                </span>
              </Show>
              <Show when={p().skipped > 0}>
                {" · "}
                <span class="sync-note" title={t("sync.skippedHint")}>
                  {tn("sync.skipped", p().skipped)}
                </span>
              </Show>
              <Show when={p().renamed > 0}>
                {" · "}
                <span class="sync-note" title={t("sync.renamedHint")}>{tn("sync.renamed", p().renamed)}</span>
              </Show>
              <Show when={(p().last_synced ?? 0) > 0}> · {t("sync.lastSynced", { when: timeAgo((p().last_synced ?? 0) * 1000) })}</Show>
            </p>
          </>
        }
      >
        <p class="small">{t("sync.invitedLine", { name: name(), folder: p().name, mode: modeLabel(p().mode) })}</p>
      </Show>
      <Show
        when={!confirming()}
        fallback={
          <div class="sync-confirm stack">
            <p class="small">{t("sync.removeConfirm", { folder: p().name, name: name() })}</p>
            <div class="row">
              <button class="btn btn-ghost btn-sm sync-remove" disabled={busy()} onClick={remove}>
                <Icon name="remove" />
                {t("sync.remove")}
              </button>
              <button class="btn btn-ghost btn-sm" onClick={() => setConfirming(false)}>
                <Icon name="close" />
                {t("sync.cancel")}
              </button>
            </div>
          </div>
        }
      >
        <div class="row sync-actions">
          <Show
            when={p().state === "invited"}
            fallback={
              <>
                <Show when={p().state !== "pending"}>
                  <button
                    class="btn btn-ghost btn-sm"
                    disabled={busy()}
                    onClick={run(() => syncPause(p().id, !p().paused))}
                  >
                    <Icon name={p().paused ? "play" : "pause"} />
                    {p().paused ? t("sync.resume") : t("sync.pause")}
                  </button>
                  <Show when={!p().paused}>
                    <button
                      class="btn btn-ghost btn-sm"
                      disabled={busy()}
                      title={p().state === "waiting" ? stateLine(p()) : undefined}
                      onClick={run(() => syncNow(p().id), t("sync.nowStarted"))}
                    >
                      <Icon name="refresh" />
                      {t("sync.now")}
                    </button>
                  </Show>
                  <button class="btn btn-ghost btn-sm" disabled={busy()} onClick={run(() => syncOpenFolder(p().id))}>
                    <Icon name="folder-open" />
                    {t("sync.open")}
                  </button>
                </Show>
                {/* Icon only, so the row stays on one line in a narrow column. */}
                <button
                  class="btn btn-ghost btn-sm btn-icon sync-remove"
                  disabled={busy()}
                  aria-label={t("sync.remove")}
                  title={t("sync.remove")}
                  onClick={() => setConfirming(true)}
                >
                  <Icon name="remove" />
                </button>
              </>
            }
          >
            <button class="btn btn-primary btn-sm" disabled={busy()} onClick={accept}>
              <Icon name="check" />
              {t("sync.accept")}
            </button>
            <button class="btn btn-ghost btn-sm" disabled={busy()} onClick={remove}>
              <Icon name="close" />
              {t("sync.decline")}
            </button>
          </Show>
        </div>
      </Show>
    </li>
  );
}
