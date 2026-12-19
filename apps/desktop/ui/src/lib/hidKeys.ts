// This computer's keyboard on another computer's screen tile: each key goes
// as its USB HID usage code (keyboard page 0x07), the same code the phone's
// full keyboard and "Share mouse and keyboard" send; the other computer
// turns it into its own key (`kvm_keys.rs` there). Keys are by place on the
// keyboard (`KeyboardEvent.code`), not by the letter they make.

const letters = "abcdefghijklmnopqrstuvwxyz";

const CODES: Record<string, number> = {
  Enter: 0x28, Escape: 0x29, Backspace: 0x2a, Tab: 0x2b, Space: 0x2c,
  Minus: 0x2d, Equal: 0x2e, BracketLeft: 0x2f, BracketRight: 0x30, Backslash: 0x31,
  Semicolon: 0x33, Quote: 0x34, Backquote: 0x35, Comma: 0x36, Period: 0x37, Slash: 0x38,
  CapsLock: 0x39,
  PrintScreen: 0x46, ScrollLock: 0x47, Pause: 0x48,
  Insert: 0x49, Home: 0x4a, PageUp: 0x4b, Delete: 0x4c, End: 0x4d, PageDown: 0x4e,
  ArrowRight: 0x4f, ArrowLeft: 0x50, ArrowDown: 0x51, ArrowUp: 0x52,
  NumLock: 0x53, NumpadDivide: 0x54, NumpadMultiply: 0x55, NumpadSubtract: 0x56, NumpadAdd: 0x57,
  NumpadEnter: 0x58, NumpadDecimal: 0x63, IntlBackslash: 0x64, ContextMenu: 0x65, NumpadEqual: 0x67,
  AudioVolumeMute: 0x7f, AudioVolumeUp: 0x80, AudioVolumeDown: 0x81,
  ControlLeft: 0xe0, ShiftLeft: 0xe1, AltLeft: 0xe2, MetaLeft: 0xe3,
  ControlRight: 0xe4, ShiftRight: 0xe5, AltRight: 0xe6, MetaRight: 0xe7,
};
[...letters].forEach((c, i) => (CODES[`Key${c.toUpperCase()}`] = 0x04 + i));
// Digit1..Digit9 then Digit0.
for (let i = 1; i <= 9; i++) CODES[`Digit${i}`] = 0x1e + i - 1;
CODES.Digit0 = 0x27;
for (let i = 1; i <= 9; i++) CODES[`Numpad${i}`] = 0x59 + i - 1;
CODES.Numpad0 = 0x62;
for (let i = 1; i <= 12; i++) CODES[`F${i}`] = 0x3a + i - 1;
// F13..F20: the other computer has no codes past F20 (`kvm_keys.rs`), so
// F21..F24 and the Japanese and Korean keys stay here, not swallowed.
for (let i = 13; i <= 20; i++) CODES[`F${i}`] = 0x68 + i - 13;

/** The HID code for a key on this keyboard (`KeyboardEvent.code`). */
export const hidOf = (code: string): number | undefined => CODES[code];

/** A modifier key (Control, Shift, Alt/Option, Command/Windows). */
export const isModifier = (hid: number) => hid >= 0xe0 && hid <= 0xe7;

const CTRL = [0xe0, 0xe4];
const GUI = [0xe3, 0xe7];

/** The key to send: Command and Control swap between a Mac and another
 *  system when `swap` is on (as "Share mouse and keyboard" does, so Cmd+C
 *  here is Ctrl+C there). */
export function mapped(hid: number, fromMac: boolean, toMac: boolean, swap: boolean): number {
  if (!swap || fromMac === toMac) return hid;
  const c = CTRL.indexOf(hid);
  if (c >= 0) return GUI[c];
  const g = GUI.indexOf(hid);
  if (g >= 0) return CTRL[g];
  return hid;
}

/** Media keys the other computer plays as its "media" action (they have no
 *  code on the keyboard page). */
export const MEDIA: Record<string, string> = {
  MediaPlayPause: "play_pause",
  MediaTrackNext: "next",
  MediaTrackPrevious: "previous",
};
