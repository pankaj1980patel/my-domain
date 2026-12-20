// The command palette's device actions, from the device page's feature
// registry (deviceFeatures.ts): the same features, words and states the
// page shows, so "mirror" finds View screen here as it does in the
// directory, and a feature that is off says why instead of failing.
//
// Pure helpers (words, scope, scoring) live here; the palette builds its
// rows from them.

import { toast } from "../components/ui";
import { openPanel } from "../components/panels";
import { featureState, FEATURES, GROUPS, type Feature, type FeatureState } from "./deviceFeatures";
import { canUnlock, openUnlock } from "./unlockGate";
import { t } from "../i18n";

export type PaletteAction = {
  feature: Feature;
  node: string;
  state: FeatureState;
  label: string;
  /** Group label ("Screen & control"). */
  group: string;
  /** Everything it is found by (label, group, registry keywords). */
  haystack: string;
};

/** The actions one device offers now (unsupported ones left out). */
export function actionsFor(node: string): PaletteAction[] {
  const out: PaletteAction[] = [];
  for (const feature of FEATURES) {
    if (!feature.offered(node)) continue;
    const state = featureState(feature, node);
    if (state.kind === "unsupported") continue;
    const label = feature.label(node);
    const group = t(GROUPS.find((g) => g.id === feature.group)?.label ?? "feat.group.screen");
    out.push({ feature, node, state, label, group, haystack: `${label} ${group} ${t(feature.keywords)}`.toLowerCase() });
  }
  return out;
}

export const wordsOf = (q: string) => q.toLowerCase().split(/\s+/).filter(Boolean);

/** How well words fit a label: a word that starts the label or one of its
 *  words beats one inside a word, which beats a keyword/group-only match.
 *  0: no match. Higher is better. */
export function score(label: string, hay: string, words: string[]): number {
  // Each word starts a word somewhere (so "ring" isn't found in "mirroring").
  const hw = hay.split(/[^\p{L}\p{N}]+/u);
  if (!words.every((w) => hw.some((x) => x.startsWith(w)))) return 0;
  const l = label.toLowerCase();
  const lw = l.split(/[\s/&,.-]+/).filter(Boolean);
  let s = 1;
  for (const w of words) {
    if (l.startsWith(w)) s += 6;
    else if (lw.some((x) => x.startsWith(w))) s += 4;
    else if (l.includes(w)) s += 2;
    else s += 1; // matched through its keywords or group
  }
  return s;
}

/** The one device a query names ("pixel screen"): its words are taken off
 *  the query and what is left is what to do. None (or several devices
 *  tie): null. */
export function namedDevice(
  peers: { node: string; name: string }[],
  words: string[],
): { node: string; rest: string[] } | null {
  if (!words.length) return null;
  let best: { node: string; rest: string[]; used: number } | null = null;
  let tie = false;
  for (const p of peers) {
    const nw = wordsOf(p.name);
    const used = words.filter((w) => w.length >= 2 && nw.some((x) => x.startsWith(w)));
    if (!used.length) continue;
    const rest = words.filter((w) => !used.includes(w));
    if (!best || used.length > best.used) {
      best = { node: p.node, rest, used: used.length };
      tie = false;
    } else if (used.length === best.used) tie = true;
  }
  return best && !tie ? { node: best.node, rest: best.rest } : null;
}

/** Do it, the way the device page does: a panel opens its panel, a
 *  workspace feature opens its tab and tile, an instant one runs. A feature
 *  that needs something first (permission, enabling, unlocking) runs that
 *  fix; an offline device's feature stays put and says why. */
export function activate(a: PaletteAction, goTo: (node: string, tab: string, tile?: string) => void) {
  const { feature: f, node, state: s } = a;
  if (s.kind === "offline") return void toast(s.reason ?? "");
  if (s.kind === "locked" && !s.fix) {
    if (canUnlock(node)) openUnlock(node);
    else toast(s.reason ?? "");
    return;
  }
  if (s.kind !== "ok") {
    if (s.fix) return s.fix.run();
    return void toast(s.reason ?? "");
  }
  if ((f.interaction === "popover" || f.interaction === "drawer" || f.interaction === "dialog") && f.panel) {
    return openPanel(f.panel, node);
  }
  if (f.interaction === "workspace" || !f.run) {
    const to = f.go?.(node);
    if (to) goTo(node, to.tab, to.tile);
    return;
  }
  return f.run(node);
}
