// Where the buttons inside a panel go (the health fixes' "open the map",
// "open Help"...). The app sets it once with setPanelNav; until then they
// close nothing and go nowhere.

import { createSignal } from "solid-js";
import type { HealthNav } from "../../screens/Health";

const none: HealthNav = {
  onDevice: () => {},
  onMap: () => {},
  onSettings: () => {},
  onHelp: () => {},
};
const [nav, setNav] = createSignal<HealthNav>(none);
export const panelNav = nav;
export const setPanelNav = setNav;
