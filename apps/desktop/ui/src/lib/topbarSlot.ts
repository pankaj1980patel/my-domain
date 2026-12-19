import { createSignal } from "solid-js";

/** The top bar's free space (between Back and its icons): a screen may put
 *  its own header there (a device page's name row) instead of a line below. */
export const [topbarSlot, setTopbarSlot] = createSignal<HTMLElement>();
