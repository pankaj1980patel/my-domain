// Lost mode for a phone: your message (and a number to call) full screen
// over its lock screen, one loud ring, and where it is if location sharing is
// on there. The phone stays locked. Shown when the phone lists `lost`; its
// status says `lost: true` while it's on.

import { createEffect, createSignal, Show } from "solid-js";
import { peerName, runAction, state } from "../../lib/core";
import { friendlyError } from "../../lib/words";
import { toast } from "../../components/ui";
import { t } from "../../i18n";
import { focusSoon } from "../../lib/a11y";
import { Icon } from "../../components/Icon";
import { CtlRow } from "../../components/CtlRow";
import { HelpLink } from "../../help/HelpLink";

/** The phone keeps this much of the message. */
const MAX_MESSAGE = 500;

/** [bare]: its rows only, inside another card (Overview's Find card). */
export default function LostModeTile(props: { node: string; bare?: boolean }) {
  const st = () => state.status[props.node];
  const name = () => peerName(props.node);
  const [open, setOpen] = createSignal(false);
  const [message, setMessage] = createSignal("");
  const [contact, setContact] = createSignal("");
  const [busy, setBusy] = createSignal(false);
  // A start or stop that is waiting for the phone to be reachable. It ends
  // when the phone's status says what was asked.
  const [pending, setPending] = createSignal<"on" | "off" | undefined>();
  createEffect(() => {
    const p = pending();
    if ((p === "on" && st()?.lost) || (p === "off" && !st()?.lost)) setPending(undefined);
  });
  // Keyboard: opening the form puts focus in the message; closing it puts
  // focus back on what's there instead (Lost mode…, or Stop once it's on).
  let openButton: HTMLButtonElement | undefined;
  let messageBox: HTMLTextAreaElement | undefined;
  let stopButton: HTMLButtonElement | undefined;
  const openForm = () => {
    setOpen(true);
    focusSoon(() => messageBox);
  };
  const closeForm = () => {
    setOpen(false);
    focusSoon(() => [stopButton, openButton].find((el) => el?.isConnected));
  };

  const start = async (e: Event) => {
    e.preventDefault();
    setBusy(true);
    try {
      const via = await runAction(props.node, "lost", { on: true, message: message().trim(), contact: contact().trim() });
      toast(via === "queued" ? t("lost.queued", { name: name() }) : t("lost.started", { name: name() }), "ok");
      setPending(via === "queued" ? "on" : undefined);
      closeForm();
    } catch (err) {
      toast(friendlyError(err), "error");
    } finally {
      setBusy(false);
    }
  };
  const stop = () =>
    runAction(props.node, "lost", { on: false })
      .then((via) => {
        if (via === "queued") {
          setPending("off");
          toast(t("lost.stopQueued", { name: name() }), "ok");
        } else toast(t("lost.stopped", { name: name() }));
      })
      .catch((e) => toast(friendlyError(e), "error"));
  // Stop asking: forget the waiting start (it may still arrive; Stop then ends it).
  const cancelPending = () => setPending(undefined);

  return (
    <Show when={st()?.actions.includes("lost")}>
      <section class={props.bare ? "lost-rows" : "tile control-group"} aria-label={props.bare ? t("lost.title") : undefined}>
        <Show when={!props.bare}>
          <div class="dash-head">
            <Icon name="lock" tone="red" />
            <h3>{t("lost.title")}</h3>
            <HelpLink topic="ring-lock-lost" />
          </div>
        </Show>
        <Show
          when={st()?.lost}
          fallback={
            <Show
              when={open()}
              fallback={
                <>
                  <CtlRow icon={props.bare ? "lock" : "sms"} label={props.bare ? t("lost.title") : t("lost.rowLabel")} hint={props.bare ? t("lost.bareHint") : t("lost.hint", { name: name() })}>
                    <button class="btn btn-soft btn-sm" ref={openButton} onClick={openForm}>
                      <Icon name="lock" />
                      {t("lost.open")}
                    </button>
                  </CtlRow>
                  <Show when={pending() === "on"}>
                    <div class="lost-banner row" role="status">
                      <span class="grow">
                        <Icon name="clock" size={16} /> <span class="small">{t("lost.pending", { name: name() })}</span>
                      </span>
                      <button class="btn btn-ghost btn-sm" onClick={cancelPending}>
                        <Icon name="close" />
                        {t("lost.cancel")}
                      </button>
                    </div>
                  </Show>
                </>
              }
            >
              <form
                class="stack"
                aria-label={t("lost.title")}
                onSubmit={start}
                onKeyDown={(e) => {
                  if (e.key === "Escape") {
                    e.preventDefault();
                    closeForm();
                  }
                }}
              >
                <label class="field">
                  <span>{t("lost.message")}</span>
                  <textarea
                    ref={messageBox}
                    class="lost-message"
                    rows="3"
                    maxLength={MAX_MESSAGE}
                    placeholder={t("lost.messagePlaceholder")}
                    value={message()}
                    onInput={(e) => setMessage(e.currentTarget.value)}
                  />
                </label>
                <label class="field">
                  <span>{t("lost.contact")}</span>
                  <input
                    type="tel"
                    maxLength={20}
                    placeholder={t("lost.contactPlaceholder")}
                    value={contact()}
                    onInput={(e) => setContact(e.currentTarget.value)}
                  />
                </label>
                <p class="muted small">{t("lost.startHint")}</p>
                <div class="row">
                  <button class="btn btn-primary" type="submit" disabled={busy()}>
                    <Icon name="lock" />
                    {t("lost.start")}
                  </button>
                  <button class="btn btn-ghost" type="button" onClick={closeForm}>
                    <Icon name="close" />
                    {t("lost.cancel")}
                  </button>
                </div>
              </form>
            </Show>
          }
        >
          <div class="lost-banner row" role="status">
            <span class="grow">
              <strong>{t("lost.on")}</strong>
              <span class="muted small lost-banner-hint">{t("lost.onHint", { name: name() })}</span>
              <Show when={st()?.lostMessage}>
                <span class="small lost-banner-hint">{t("lost.sentMessage", { message: st()!.lostMessage! })}</span>
              </Show>
              <Show when={pending() === "off"}>
                <span class="small lost-banner-hint">{t("lost.pendingOff", { name: name() })}</span>
              </Show>
            </span>
            <button class="btn btn-danger-soft btn-sm" ref={stopButton} onClick={stop}>
              <Icon name="close" />
              {t("lost.stop")}
            </button>
          </div>
        </Show>
      </section>
    </Show>
  );
}
