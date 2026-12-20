// "Print <file> from <phone>?" (print.rs, `print-ask`): shown only with
// "Ask before printing" on. Print says yes; Don't print (or Escape) says
// no and the phone hears it was declined. Two minutes without an answer is
// a no (`print-ask-done` then takes the prompt away).

import { createSignal, onCleanup, onMount, Show } from "solid-js";
import { rememberFocus, trapTab } from "../lib/a11y";
import { Portal } from "solid-js/web";
import { listen } from "@tauri-apps/api/event";
import { commands } from "../bindings";
import { peerName } from "../lib/core";
import { t } from "../i18n";

type Ask = { id: string; node_id: string; name: string; printer: string; copies: number };

export function PrintAsk() {
  // Several jobs can ask at once: keep them all, show the oldest.
  const [asks, setAsks] = createSignal<Ask[]>([]);
  const ask = () => asks()[0] ?? null;
  const drop = (id: string) => setAsks((l) => l.filter((x) => x.id !== id));
  const offs: (() => void)[] = [];
  let restore: (() => void) | undefined;
  onMount(() => {
    listen<Ask>("print-ask", (e) => {
      restore ??= rememberFocus();
      setAsks((l) => (l.some((x) => x.id === e.payload.id) ? l : [...l, e.payload]));
    })
      .then((u) => offs.push(u))
      .catch(() => {});
    listen<string>("print-ask-done", (e) => {
      drop(e.payload);
      if (!asks().length) {
        restore?.();
        restore = undefined;
      }
    })
      .then((u) => offs.push(u))
      .catch(() => {});
  });
  onCleanup(() => offs.forEach((f) => f()));

  const answer = (yes: boolean) => {
    const a = ask();
    if (a) drop(a.id);
    if (!asks().length) {
      restore?.();
      restore = undefined;
    }
    if (a) commands.printAnswer(a.id, yes).catch(() => {});
  };

  let box: HTMLElement | undefined;
  return (
    <Show when={ask()} keyed>
      {(a) => (
        <Portal>
          <div class="send-to-backdrop">
            <div
              class="send-to"
              role="alertdialog"
              aria-modal="true"
              aria-labelledby="print-ask-title"
              aria-describedby="print-ask-body"
              ref={(el) => (box = el)}
              onKeyDown={(e) => {
                if (e.key === "Escape") {
                  e.preventDefault();
                  answer(false);
                } else trapTab(e, box);
              }}
            >
              <h2 id="print-ask-title">{t("print.askTitle", { name: a.name, device: peerName(a.node_id) })}</h2>
              <p id="print-ask-body" class="muted small">
                {t(a.copies > 1 ? "print.askBodyCopies" : "print.askBody", { printer: a.printer, n: a.copies })}
              </p>
              <p class="muted small">{t("print.askTimeout")}</p>
              <Show when={asks().length > 1}>
                <p class="muted small">{t("print.askMore", { n: asks().length - 1 })}</p>
              </Show>
              <div class="row">
                <button class="btn btn-primary" type="button" ref={(el) => setTimeout(() => el.focus())} onClick={() => answer(true)}>
                  {t("print.yes")}
                </button>
                <button class="btn btn-ghost" type="button" onClick={() => answer(false)}>
                  {t("print.no")}
                </button>
              </div>
            </div>
          </div>
        </Portal>
      )}
    </Show>
  );
}
