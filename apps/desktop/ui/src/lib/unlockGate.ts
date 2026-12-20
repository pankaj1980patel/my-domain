// A locked phone: the Unlock window, asked for by the header's lock and by
// the features that need the phone unlocked (texts, contacts, calls,
// photos, files, its screen and camera, its keys and settings).

import { createSignal } from "solid-js";
import { state } from "./core";

const [asking, setAsking] = createSignal<string | null>(null);
/** The phone whose Unlock window is open. */
export const unlockAsking = asking;
export const closeUnlock = () => setAsking(null);

/** Locked behind a PIN, pattern or password (its status says so). */
export const phoneLocked = (node: string) => !!state.status[node]?.locked;

/** It can be unlocked from here: it offers `unlock` and its Accessibility
 *  helper is on (the helper enters the PIN on its lock screen). */
export const canUnlock = (node: string) => {
  const st = state.status[node];
  return !!st && st.actions.includes("unlock") && st.helper === true;
};

/** Open the Unlock window for this phone. */
export function openUnlock(node: string) {
  if (canUnlock(node)) setAsking(node);
}

/** Before a feature that needs the phone unlocked: when it's locked (and
 *  can be unlocked from here), the Unlock window opens and this says
 *  true, so the feature waits; otherwise false and it goes on. */
export function needUnlocked(node: string): boolean {
  if (!phoneLocked(node) || !canUnlock(node)) return false;
  setAsking(node);
  return true;
}

/** This computer's fingerprint check, by name. */
export const bioName = () => (/Win/i.test(navigator.userAgent) ? "Windows Hello" : "Touch ID");
