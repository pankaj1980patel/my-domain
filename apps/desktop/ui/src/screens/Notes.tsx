// Notes: a small notepad that's the same on all your devices (`lib/notes.ts`).
// The list on the left (search over titles and text, every word; pinned
// first, then the most recently changed), the open note on the right. A
// note saves itself a moment after you stop typing, and goes to your other
// devices from there. A note changed on two devices at once keeps both
// texts: the one that lost is a separate note, marked as a conflict copy.
// A note can remind you at a time ("Remind me"): every device with it shows
// the reminder; a bell marks it in the list, and "Upcoming" lists those
// still to come, soonest first.

import { Icon } from "../components/Icon";
import { createEffect, createMemo, createSignal, For, on, onCleanup, Show } from "solid-js";
import {
  addItem,
  bodyBytes,
  checklistCount,
  clearTicked,
  removeLine,
  checklistLines,
  deleteNote,
  fromLocalInput,
  laterToday,
  MAX_BODY,
  nextWeek,
  noteMatches,
  notes,
  pendingReminder,
  reminderDue,
  reminderTime,
  restoreNote,
  saveNote,
  setReminder,
  sortedNotes,
  toLocalInput,
  toggleLine,
  tomorrowMorning,
  upcomingNotes,
  type Note,
  type NoteFields,
  type Snooze,
} from "../lib/notes";
import { Bell, done, snooze, SnoozeButtons } from "../components/NoteReminders";
import { friendlyError, niceName, timeAgo } from "../lib/words";
import { toast } from "../components/ui";
import { EmptyState } from "../components/EmptyState";
import { LABEL_COLORS } from "../components/DeviceLabel";
import { t, type Key } from "../i18n";
import { ToolTabs, type Tool } from "../components/ToolTabs";

/** How long after the last keystroke a note saves itself. */
const SAVE_AFTER_MS = 600;

/** What to open: a note (`id`), or a new one (`id` null). `at` makes the
 *  same request again open it again. */
export type NoteRequest = { id: string | null; at: number };

/** Now, every half minute: what's due changes with it. */
function useNow() {
  const [now, setNow] = createSignal(Date.now());
  const timer = window.setInterval(() => setNow(Date.now()), 30_000);
  onCleanup(() => clearInterval(timer));
  return now;
}

export default function Notes(props: { request?: NoteRequest; onTool?: (tool: Tool) => void }) {
  const [query, setQuery] = createSignal("");
  const [upcoming, setUpcoming] = createSignal(false);
  const now = useNow();
  // The editor shown: `key` changes only when you pick something, so a new
  // note getting its id doesn't redraw the editor under your fingers.
  const [open, setOpen] = createSignal<{ key: number; id: string | null } | null>(null);
  // The note the editor holds (its id once a new one is saved).
  const [current, setCurrent] = createSignal<string | null>(null);
  let seq = 0;
  const show = (id: string | null) => {
    setOpen({ key: ++seq, id });
    setCurrent(id);
  };

  createEffect(
    on(
      () => props.request,
      (r) => {
        if (r) show(r.id);
      },
    ),
  );

  const list = createMemo(() =>
    (upcoming() ? upcomingNotes() : sortedNotes()).filter((n) => noteMatches(n, query())),
  );

  // Deleted on another device while open (and nothing typed here since):
  // close it.
  createEffect(() => {
    const id = current();
    if (id && notes.loaded && !notes.byId[id] && open()) {
      setOpen(null);
      setCurrent(null);
      toast(t("notes.deletedElsewhere"));
    }
  });

  const remove = async (n: Note) => {
    // Closed first, so the delete isn't taken for one from another device.
    const wasOpen = current() === n.id;
    if (wasOpen) {
      setOpen(null);
      setCurrent(null);
    }
    try {
      await deleteNote(n.id);
    } catch (e) {
      toast(friendlyError(e), "error");
      if (wasOpen) show(n.id);
      return;
    }
    toast(t("notes.deleted", { title: n.title || t("notes.untitled") }), "info", {
      label: t("notes.undo"),
      run: () => restoreNote(n).then((back) => show(back.id), (e) => toast(friendlyError(e), "error")),
    });
  };

  return (
    <section class="page page-fit notes-page">
      <header class="page-head">
        <span class="head-tile" aria-hidden="true">
          <Icon name="notes" size={26} tone="amber" />
        </span>
        <div class="grow">
          <h1>
            {t("notes.title")}
          </h1>
          <p class="muted">{t("notes.subtitle")}</p>
        </div>
        <button class="btn btn-primary" onClick={() => show(null)}>
          <Icon name="plus" size={18} />
          {t("notes.new")}
        </button>
      </header>
      <ToolTabs selected="notes" onSelect={props.onTool} />
      <div class="notes-layout">
        <div class="notes-side">
          <input
            type="search"
            class="notes-search"
            placeholder={t("notes.search")}
            aria-label={t("notes.search")}
            value={query()}
            onInput={(e) => setQuery(e.currentTarget.value)}
          />
          <div class="notes-filter" role="group" aria-label={t("notes.filter")}>
            <button
              class="btn btn-sm"
              classList={{ "btn-soft": !upcoming(), "btn-ghost": upcoming() }}
              aria-pressed={!upcoming()}
              onClick={() => setUpcoming(false)}
            >
              {t("notes.filterAll")}
            </button>
            <button
              class="btn btn-sm"
              classList={{ "btn-soft": upcoming(), "btn-ghost": !upcoming() }}
              aria-pressed={upcoming()}
              onClick={() => setUpcoming(true)}
            >
              <Bell /> {t("notes.filterUpcoming")}
            </button>
          </div>
          <Show
            when={list().length > 0}
            fallback={
              <p class="muted small notes-none">
                {upcoming() && !query()
                  ? t("notes.noUpcoming")
                  : Object.keys(notes.byId).length
                    ? t("notes.noMatch", { query: query() })
                    : t("notes.empty")}
              </p>
            }
          >
            <ul class="notes-list" aria-label={t("notes.listLabel")}>
              <For each={list()}>
                {(n) => (
                  <li>
                    <button
                      class="note-item"
                      classList={{ "note-item-on": current() === n.id }}
                      data-color={n.color ?? undefined}
                      aria-current={current() === n.id ? "true" : undefined}
                      onClick={() => show(n.id)}
                    >
                      <span class="note-item-head">
                        <span class="note-item-title">{n.title || t("notes.untitled")}</span>
                        <Show when={pendingReminder(n)}>
                          <span
                            class="note-bell"
                            classList={{ "note-bell-due": reminderDue(n, now()) }}
                            title={t("notes.remind.at", { when: reminderTime(n.remind_at ?? 0) })}
                          >
                            <Bell label={t("notes.remind.at", { when: reminderTime(n.remind_at ?? 0) })} />
                          </span>
                        </Show>
                        <Show when={n.pinned}>
                          <span class="note-pin" title={t("notes.pinned")} aria-label={t("notes.pinned")} role="img">
                            <Icon name="pin" size={14} />
                          </span>
                        </Show>
                      </span>
                      <Show when={n.conflict_of}>
                        <span class="note-conflict-tag small">{t("notes.conflictTag")}</span>
                      </Show>
                      <span class="note-item-snippet muted small">{snippet(n)}</span>
                      <span class="note-item-when muted small">
                        {upcoming() && n.remind_at != null ? reminderTime(n.remind_at) : timeAgo(n.updated_at ?? 0)}
                      </span>
                    </button>
                  </li>
                )}
              </For>
            </ul>
          </Show>
        </div>
        <div class="notes-main">
          <Show
            when={open()}
            keyed
            fallback={
              <EmptyState
                icon="notes"
                title={t("notes.pickTitle")}
                body={t("notes.pickBody")}
                action={{ label: t("notes.new"), icon: "plus", onClick: () => show(null) }}
              />
            }
          >
            {(o) => (
              <Editor
                id={o.id}
                onSaved={setCurrent}
                onDelete={remove}
                onOpen={(id) => show(id)}
              />
            )}
          </Show>
        </div>
      </div>
    </section>
  );
}

/** A line under the title: checklist progress, or the start of the text. */
function snippet(n: Note): string {
  // A checklist (or a note with Markdown tasks in it): its progress, not
  // the raw "- [x]" lines.
  const [done, all] = checklistCount(n.body);
  if (all && (n.checklist || /^\s*[-*+]\s+\[[ xX]\]/m.test(n.body))) return t("notes.progress", { done, all });
  const line = n.body.split("\n").find((l) => l.trim()) ?? "";
  // Markdown marks at the start of a line aren't shown.
  return line.replace(/^\s*(#{1,6}\s+|[-*+]\s+(\[[ xX]\]\s*)?|\d+[.)]\s+|>\s*)/, "").slice(0, 120);
}

function Editor(props: {
  id: string | null;
  onSaved: (id: string) => void;
  onDelete: (n: Note) => void;
  onOpen: (id: string) => void;
}) {
  const start = props.id ? notes.byId[props.id] : undefined;
  const [id, setId] = createSignal<string | null>(props.id);
  const [title, setTitle] = createSignal(start?.title ?? "");
  const [body, setBody] = createSignal(start?.body ?? "");
  const [pinned, setPinned] = createSignal(start?.pinned ?? false);
  const [checklist, setChecklist] = createSignal(start?.checklist ?? false);
  const [color, setColor] = createSignal<string | null>(start?.color ?? null);
  const [asText, setAsText] = createSignal(false);
  const [item, setItem] = createSignal("");
  const [error, setError] = createSignal("");
  const [saving, setSaving] = createSignal(false);
  // A new note's reminder, until the note is saved (then it's the note's).
  const [newRemind, setNewRemind] = createSignal<number | null>(null);
  // Changed here and not saved yet.
  let dirty = false;
  // The version on screen (to spot one changed on another device).
  let shown = start?.updated_at ?? 0;
  let timer: number | undefined;
  let titleInput: HTMLInputElement | undefined;

  const note = () => {
    const i = id();
    return i ? notes.byId[i] : undefined;
  };
  const fields = (): NoteFields => ({
    title: title(),
    body: body(),
    pinned: pinned(),
    checklist: checklist(),
    color: color(),
    remindAt: note() ? (note()?.remind_at ?? null) : newRemind(),
    remindDone: note()?.remind_done ?? false,
  });
  const tooLong = () => bodyBytes(body()) > MAX_BODY;

  // One save at a time, so a new note gets its id once, not twice.
  let queue: Promise<void> = Promise.resolve();
  const save = () => {
    clearTimeout(timer);
    queue = queue.then(saveNow);
    return queue;
  };
  const saveNow = async () => {
    if (!dirty) return;
    const f = fields();
    // A new note with nothing in it isn't kept.
    if (!id() && !f.title.trim() && !f.body.trim()) {
      // Not left "unsaved" for good (that would hide edits from other
      // devices); a reminder on it says what's missing.
      dirty = false;
      if (newRemind() != null) setError(t("notes.remind.needText"));
      return;
    }
    if (bodyBytes(f.body) > MAX_BODY) return;
    dirty = false;
    setSaving(true);
    try {
      const saved = await saveNote(id(), f);
      shown = saved.updated_at ?? 0;
      setError("");
      if (!id()) {
        setId(saved.id);
        props.onSaved(saved.id);
      }
    } catch (e) {
      dirty = true;
      setError(friendlyError(e));
    } finally {
      setSaving(false);
    }
  };
  const changed = () => {
    dirty = true;
    clearTimeout(timer);
    timer = window.setTimeout(save, SAVE_AFTER_MS);
  };
  /** Pin, colour, checklist: saved at once. */
  const now = () => {
    dirty = true;
    void save();
  };
  onCleanup(() => {
    // Leaving with something typed: save it now.
    if (dirty) void save();
  });

  // Changed on another device: show it, unless you're typing here.
  createEffect(
    on(note, (n) => {
      if (!n || dirty || (n.updated_at ?? 0) === shown) return;
      shown = n.updated_at ?? 0;
      setTitle(n.title);
      setBody(n.body);
      setPinned(n.pinned);
      setChecklist(n.checklist);
      setColor(n.color);
    }),
  );

  // A new note starts in the title.
  if (!props.id) queueMicrotask(() => titleInput?.focus());

  const lines = createMemo(() => checklistLines(body()));
  const toggle = (i: number) => {
    setBody(toggleLine(body(), i));
    now();
  };
  const add = (e: Event) => {
    e.preventDefault();
    if (!item().trim()) return;
    setBody(addItem(body(), item()));
    setItem("");
    now();
  };

  /** Set the reminder (null: take it off). A saved note saves it at once
   *  (after what's typed); a new one keeps it until it's saved. */
  const remindAt = async (at: number | null) => {
    const i = id();
    if (!i) {
      setNewRemind(at);
      now();
      return;
    }
    await save();
    try {
      await setReminder(i, at);
      setError("");
    } catch (e) {
      setError(friendlyError(e));
    }
  };

  const original = () => {
    const of = note()?.conflict_of;
    return of ? notes.byId[of] : undefined;
  };

  return (
    <article class="note-editor" data-color={color() ?? undefined}>
      <Show when={note()?.conflict_of}>
        <div class="note-conflict" role="note">
          <strong>{t("notes.conflictTitle")}</strong>
          <p class="small">{t("notes.conflictBody", { name: niceName(note()?.by_name || t("notes.anotherDevice")) })}</p>
          <Show when={original()}>
            {(o) => (
              <button class="btn btn-ghost btn-sm" onClick={() => props.onOpen(o().id)}>
                {t("notes.openOriginal", { title: o().title || t("notes.untitled") })}
              </button>
            )}
          </Show>
        </div>
      </Show>
      <input
        ref={titleInput}
        class="note-title-input"
        type="text"
        maxLength={200}
        placeholder={t("notes.titlePlaceholder")}
        aria-label={t("notes.titleLabel")}
        value={title()}
        onInput={(e) => {
          setTitle(e.currentTarget.value);
          changed();
        }}
        onBlur={() => void save()}
      />
      <div class="note-tools" role="toolbar" aria-label={t("notes.tools")}>
        <div class="note-tool-group" role="group">
        <button
          class="btn btn-ghost btn-sm"
          aria-pressed={pinned()}
          onClick={() => {
            setPinned(!pinned());
            now();
          }}
        >
          <Icon name="pin" size={16} />
          {pinned() ? t("notes.unpin") : t("notes.pin")}
        </button>
        <button
          class="btn btn-ghost btn-sm"
          aria-pressed={checklist()}
          onClick={() => {
            setChecklist(!checklist());
            setAsText(false);
            now();
          }}
        >
          <Icon name="list" size={16} />
          {t("notes.checklist")}
        </button>
        </div>
        <div class="note-colors" role="radiogroup" aria-label={t("notes.color")}>
          <button
            class="label-swatch label-swatch-none note-swatch"
            classList={{ on: !color() }}
            role="radio"
            aria-checked={!color()}
            aria-label={t("notes.noColor")}
            title={t("notes.noColor")}
            onClick={() => {
              setColor(null);
              now();
            }}
          />
          <For each={LABEL_COLORS}>
            {(c) => (
              <button
                class="label-swatch note-swatch"
                classList={{ on: color() === c }}
                data-color={c}
                role="radio"
                aria-checked={color() === c}
                aria-label={t(`label.color.${c}` as Key)}
                title={t(`label.color.${c}` as Key)}
                onClick={() => {
                  setColor(c);
                  now();
                }}
              />
            )}
          </For>
        </div>
        <Show when={note()}>
          {(n) => (
            <button
              class="btn btn-ghost btn-sm btn-danger-ghost note-delete"
              aria-label={t("notes.delete")}
              title={t("notes.delete")}
              onClick={() => {
                // What's on screen is what Undo brings back; nothing is
                // saved on the way out.
                const last = { ...n(), ...fields() };
                dirty = false;
                clearTimeout(timer);
                props.onDelete(last);
              }}
            >
              <Icon name="remove" size={16} />
              {t("notes.delete")}
            </button>
          )}
        </Show>
      </div>
      <RemindControl
        at={fields().remindAt}
        done={fields().remindDone}
        onSet={(at) => void remindAt(at)}
        onDone={() => {
          const n = note();
          if (n) void save().then(() => done(n));
        }}
        onSnooze={(s) => {
          const n = note();
          if (n) void save().then(() => snooze(n, s));
        }}
      />
      <Show when={checklist()}>
        <div class="row note-list-tools">
          <button class="btn btn-ghost btn-sm note-as-text" onClick={() => setAsText(!asText())}>
            <Icon name={asText() ? "list" : "edit"} size={16} />
            {asText() ? t("notes.asList") : t("notes.asText")}
          </button>
          <Show when={!asText() && checklistCount(body())[0] > 0}>
            <button
              class="btn btn-ghost btn-sm"
              onClick={() => {
                setBody(clearTicked(body()));
                now();
              }}
            >
              <Icon name="remove" size={16} />
              {t("notes.clearTicked")}
            </button>
          </Show>
        </div>
      </Show>
      <Show
        when={checklist() && !asText()}
        fallback={
          <textarea
            class="note-body"
            placeholder={t("notes.bodyPlaceholder")}
            aria-label={t("notes.bodyLabel")}
            value={body()}
            onInput={(e) => {
              setBody(e.currentTarget.value);
              changed();
            }}
            onBlur={() => void save()}
          />
        }
      >
        <ul class="note-checklist" aria-label={t("notes.bodyLabel")}>
          <For each={lines()}>
            {(l, i) => (
              <Show when={l.box} fallback={<li class="note-line">{l.text}</li>}>
                <li class="note-check" classList={{ "note-check-done": l.checked }}>
                  <label>
                    <input type="checkbox" checked={l.checked} onChange={() => toggle(i())} />
                    <span>{l.text}</span>
                  </label>
                  <button
                    type="button"
                    class="btn btn-ghost btn-sm btn-icon note-check-remove"
                    aria-label={t("notes.removeItem", { text: l.text })}
                    title={t("notes.removeItem", { text: l.text })}
                    onClick={() => {
                      setBody(removeLine(body(), i()));
                      now();
                    }}
                  >
                    <Icon name="close" size={14} />
                  </button>
                </li>
              </Show>
            )}
          </For>
        </ul>
        <form class="note-add" onSubmit={add}>
          <input
            type="text"
            placeholder={t("notes.addItem")}
            aria-label={t("notes.addItem")}
            value={item()}
            onInput={(e) => setItem(e.currentTarget.value)}
          />
          <button class="btn btn-soft btn-sm" type="submit">
            {t("notes.add")}
          </button>
        </form>
      </Show>
      <Show when={checklist() && asText()}>
        <p class="muted small">{t("notes.checklistHint")}</p>
      </Show>
      <Show when={tooLong()}>
        <p class="note-error small" role="alert">
          {t("notes.tooLong")}
        </p>
      </Show>
      <Show when={error()}>
        <p class="note-error small" role="alert">
          {error()}
        </p>
      </Show>
      <p class="muted small note-foot" aria-live="polite">
        <Show when={note()} fallback={t("notes.notSaved")}>
          {(n) =>
            saving()
              ? t("notes.saving")
              : t("notes.savedBy", { name: niceName(n().by_name || t("notes.anotherDevice")), when: timeAgo(n().updated_at ?? 0) })
          }
        </Show>
      </p>
    </article>
  );
}

/** "Remind me": the note's reminder, with a date and time field and quick
 *  picks (Later today, Tomorrow, Next week); Done and Snooze once it's due. */
function RemindControl(props: {
  at: number | null;
  done: boolean;
  onSet: (at: number | null) => void;
  onDone: () => void;
  onSnooze: (s: Snooze) => void;
}) {
  const now = useNow();
  const [picking, setPicking] = createSignal(false);
  const [value, setValue] = createSignal("");
  const open = () => {
    setValue(toLocalInput(props.at && !props.done ? props.at : tomorrowMorning(new Date()).getTime()));
    setPicking(true);
  };
  const pick = (d: Date | null) => {
    if (!d) return;
    setPicking(false);
    props.onSet(d.getTime());
  };
  const quick = () => {
    const n = new Date(now());
    return [
      { label: t("notes.remind.laterToday"), at: laterToday(n) },
      { label: t("notes.remind.tomorrow"), at: tomorrowMorning(n) },
      { label: t("notes.remind.nextWeek"), at: nextWeek(n) },
    ].filter((q): q is { label: string; at: Date } => q.at !== null);
  };
  const due = () => props.at != null && !props.done && props.at <= now();
  return (
    <div class="note-remind" classList={{ "note-remind-due": due() }}>
      <Show
        when={props.at != null}
        fallback={
          <button class="btn btn-ghost btn-sm" aria-expanded={picking()} onClick={() => (picking() ? setPicking(false) : open())}>
            <Bell /> {t("notes.remind.me")}
          </button>
        }
      >
        <span class="note-remind-when small">
          <Bell />{" "}
          {props.done
            ? t("notes.remind.doneAt", { when: reminderTime(props.at ?? 0) })
            : due()
              ? t("notes.remind.dueAt", { when: reminderTime(props.at ?? 0) })
              : t("notes.remind.at", { when: reminderTime(props.at ?? 0) })}
        </span>
        <Show when={due()}>
          <button class="btn btn-primary btn-sm" onClick={() => props.onDone()}>
            {t("notes.remind.done")}
          </button>
        </Show>
        <button class="btn btn-ghost btn-sm" aria-expanded={picking()} onClick={() => (picking() ? setPicking(false) : open())}>
          {t("notes.remind.change")}
        </button>
        <button class="btn btn-ghost btn-sm" onClick={() => props.onSet(null)}>
          {t("notes.remind.remove")}
        </button>
        <Show when={due()}>
          <SnoozeButtons onSnooze={(s) => props.onSnooze(s)} />
        </Show>
      </Show>
      <Show when={picking()}>
        <div class="note-remind-pick">
          <div class="note-remind-quick">
            <For each={quick()}>
              {(q) => (
                <button class="btn btn-soft btn-sm" title={reminderTime(q.at.getTime())} onClick={() => pick(q.at)}>
                  {q.label}
                </button>
              )}
            </For>
          </div>
          <form
            class="note-remind-custom"
            onSubmit={(e) => {
              e.preventDefault();
              const at = fromLocalInput(value());
              if (at != null) pick(new Date(at));
            }}
          >
            <input
              type="datetime-local"
              aria-label={t("notes.remind.dateTime")}
              value={value()}
              onInput={(e) => setValue(e.currentTarget.value)}
            />
            <button class="btn btn-primary btn-sm" type="submit" disabled={fromLocalInput(value()) == null}>
              {t("notes.remind.set")}
            </button>
            <button class="btn btn-ghost btn-sm" type="button" onClick={() => setPicking(false)}>
              {t("notes.remind.cancel")}
            </button>
          </form>
          <p class="muted small">{t("notes.remind.hint")}</p>
        </div>
      </Show>
    </div>
  );
}
