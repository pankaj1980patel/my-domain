package com.mydomain.android.core

/**
 * The phone's full keyboard for a computer (the touchpad screen): a
 * tenkeyless layout, the Mac's or the PC's, and a numeric keypad you can
 * add. Every key is its USB HID usage code (keyboard page), which the
 * computer turns into its own key (mdcore `InputEvent::KeyCode`, played
 * like "Share mouse and keyboard" plays keys), so any key works there,
 * shortcuts included. Pure: tested on the JVM.
 *
 * Modifiers ([Mods]) are sticky, as on a phone: tap one and it holds for
 * the next key; tap it again and it stays on until tapped a third time.
 * Each key then goes as one whole press with the modifiers held round it
 * (`Engine::input_combo`), so nothing is left held down on the computer.
 */
object RemoteKeys {
    /** One key: what it shows (and with Shift on), its HID code, how wide
     *  (in key widths), and whether it's a modifier. [code] 0: a gap. */
    data class Key(
        val label: String,
        val code: Int,
        val width: Float = 1f,
        val shifted: String? = null,
        val mod: Boolean = false,
        /** Held down, it presses again and again (letters, arrows, delete). */
        val repeats: Boolean = true,
    ) {
        val gap: Boolean get() = code == 0
        /** What it shows now. */
        fun shown(shift: Boolean): String = if (shift) shifted ?: label else label
    }

    /** The whole keyboard: the main block, the navigation keys and arrows
     *  beside it, and the keypad. Rows line up (six each; [numpad] has
     *  five, under the function row). */
    data class Layout(
        val main: List<List<Key>>,
        val nav: List<List<Key>>,
        val numpad: List<List<Key>>,
    ) {
        /** Just the arrows (the navigation keys' last two rows). */
        val arrows: List<List<Key>> get() = nav.takeLast(2)
    }

    const val LCTRL = 0xE0
    const val LSHIFT = 0xE1
    const val LALT = 0xE2
    const val LGUI = 0xE3
    const val RCTRL = 0xE4
    const val RSHIFT = 0xE5
    const val RALT = 0xE6
    const val RGUI = 0xE7
    val MODIFIERS = LCTRL..RGUI
    /** Both Shift keys. */
    fun isShift(code: Int) = code == LSHIFT || code == RSHIFT

    private fun k(label: String, code: Int, width: Float = 1f, shifted: String? = null) = Key(label, code, width, shifted)
    private fun mod(label: String, code: Int, width: Float) = Key(label, code, width, mod = true, repeats = false)
    private fun once(label: String, code: Int, width: Float = 1f) = Key(label, code, width, repeats = false)
    private fun gap(width: Float = 1f) = Key("", 0, width, repeats = false)

    /** a..z: HID 0x04..0x1D. */
    private fun letter(c: Char) = k(c.toString(), 0x04 + (c - 'a'), shifted = c.uppercase())

    private fun functionRow(): List<Key> =
        listOf(once("Esc", 0x29, 1.5f)) + (1..12).map { once("F$it", 0x3A + it - 1, 1.125f) }

    private fun numberRow(mac: Boolean): List<Key> {
        val shifted = "!@#$%^&*()"
        val digits = (1..9).map { k("$it", 0x1E + it - 1, shifted = shifted[it - 1].toString()) } +
            k("0", 0x27, shifted = ")")
        return listOf(k("`", 0x35, shifted = "~")) + digits + listOf(
            k("-", 0x2D, shifted = "_"), k("=", 0x2E, shifted = "+"),
            k(if (mac) "delete" else "Backspace", 0x2A, 2f),
        )
    }

    private fun main(mac: Boolean): List<List<Key>> = listOf(
        functionRow(),
        numberRow(mac),
        listOf(once("Tab", 0x2B, 1.5f)) + "qwertyuiop".map(::letter) +
            listOf(k("[", 0x2F, shifted = "{"), k("]", 0x30, shifted = "}"), k("\\", 0x31, 1.5f, shifted = "|")),
        listOf(once(if (mac) "caps" else "Caps", 0x39, 1.75f)) + "asdfghjkl".map(::letter) +
            listOf(k(";", 0x33, shifted = ":"), k("'", 0x34, shifted = "\""), once(if (mac) "return" else "Enter", 0x28, 2.25f)),
        listOf(mod("⇧", LSHIFT, 2.25f)) + "zxcvbnm".map(::letter) +
            listOf(k(",", 0x36, shifted = "<"), k(".", 0x37, shifted = ">"), k("/", 0x38, shifted = "?"), mod("⇧", RSHIFT, 2.75f)),
        if (mac) listOf(
            mod("⌃", LCTRL, 1.25f), mod("⌥", LALT, 1.25f), mod("⌘", LGUI, 1.5f),
            k("", 0x2C, 7f), mod("⌘", RGUI, 1.5f), mod("⌥", RALT, 1.25f), mod("⌃", RCTRL, 1.25f),
        ) else listOf(
            mod("Ctrl", LCTRL, 1.25f), mod("Win", LGUI, 1.25f), mod("Alt", LALT, 1.25f),
            k("", 0x2C, 6.25f), mod("Alt", RALT, 1.25f), mod("Win", RGUI, 1.25f),
            once("Menu", 0x65, 1.25f), mod("Ctrl", RCTRL, 1.25f),
        ),
    )

    private fun nav(mac: Boolean): List<List<Key>> = listOf(
        if (mac) listOf(gap(), gap(), gap()) else listOf(once("PrtSc", 0x46), once("ScrLk", 0x47), once("Pause", 0x48)),
        if (mac) listOf(once("help", 0x49), once("home", 0x4A), once("pg up", 0x4B))
        else listOf(once("Ins", 0x49), once("Home", 0x4A), once("PgUp", 0x4B)),
        if (mac) listOf(k("del ⌦", 0x4C), once("end", 0x4D), once("pg dn", 0x4E))
        else listOf(k("Del", 0x4C), once("End", 0x4D), once("PgDn", 0x4E)),
        listOf(gap(), gap(), gap()),
        listOf(gap(), k("↑", 0x52), gap()),
        listOf(k("←", 0x50), k("↓", 0x51), k("→", 0x4F)),
    )

    /** The keypad's rows: the last column's + and Enter are two rows tall,
     *  so rows 2 and 4 end in a gap the tall key covers (see [tall]). */
    private fun numpad(mac: Boolean): List<List<Key>> = listOf(
        listOf(once(if (mac) "clear" else "Num", 0x53), k("/", 0x54), k("*", 0x55), k("-", 0x56)),
        listOf(k("7", 0x5F), k("8", 0x60), k("9", 0x61), k("+", 0x57)),
        listOf(k("4", 0x5C), k("5", 0x5D), k("6", 0x5E), gap()),
        listOf(k("1", 0x59), k("2", 0x5A), k("3", 0x5B), once("Enter", 0x58)),
        listOf(k("0", 0x62, 2f), k(".", 0x63), gap()),
    )

    /** Keypad keys two rows tall: + and Enter. */
    fun tall(key: Key): Boolean = key.code == 0x57 || key.code == 0x58

    /** The layout for a computer whose OS is [os] ("macos": the Mac's). */
    fun layout(os: String): Layout {
        val mac = os == "macos"
        return Layout(main(mac), nav(mac), numpad(mac))
    }

    /** How many key widths each part is across (the main block's rows all are). */
    fun widthOf(rows: List<List<Key>>): Float = rows.maxOf { r -> r.sumOf { it.width.toDouble() }.toFloat() }

    /**
     * The modifiers on: [once] for the next key only, [locked] until
     * turned off. [tap] a modifier key; [press] a key to get the modifiers
     * to hold round it and what's left on after it.
     */
    data class Mods(val once: Set<Int> = emptySet(), val locked: Set<Int> = emptySet()) {
        fun on(code: Int): Boolean = code in once || code in locked
        fun isLocked(code: Int): Boolean = code in locked
        /** Off → this key once → locked → off. */
        fun tap(code: Int): Mods = when (code) {
            in locked -> copy(locked = locked - code)
            in once -> Mods(once - code, locked + code)
            else -> copy(once = once + code)
        }
        /** Either Shift on. */
        val shift: Boolean get() = on(LSHIFT) || on(RSHIFT)
        /** The modifiers held for the next key, in a steady order. */
        val held: List<Int> get() = (once + locked).sorted()
        /** After a key: the one-shot modifiers are used up. */
        fun afterPress(): Mods = Mods(emptySet(), locked)
    }
}
