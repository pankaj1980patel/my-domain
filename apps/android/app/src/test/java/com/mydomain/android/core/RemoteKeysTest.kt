package com.mydomain.android.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteKeysTest {
    @Test fun everyMainRowIsFifteenKeysWide() {
        for (os in listOf("macos", "windows")) {
            RemoteKeys.layout(os).main.forEach { row ->
                assertEquals("$os: ${row.map { it.label }}", 15f, row.sumOf { it.width.toDouble() }.toFloat(), 0.001f)
            }
        }
    }

    @Test fun theBlocksLineUpRowForRow() {
        val l = RemoteKeys.layout("windows")
        assertEquals(6, l.main.size)
        assertEquals(6, l.nav.size)
        // The keypad sits under the function row.
        assertEquals(5, l.numpad.size)
        l.nav.forEach { assertEquals(3f, it.sumOf { k -> k.width.toDouble() }.toFloat(), 0.001f) }
        // Arrows only: the inverted T, at the bottom.
        assertEquals(listOf(listOf("", "↑", ""), listOf("←", "↓", "→")), l.arrows.map { r -> r.map { it.label } })
        l.numpad.forEach { assertEquals(4f, it.sumOf { k -> k.width.toDouble() }.toFloat(), 0.001f) }
    }

    @Test fun keysAreHidCodes() {
        val all = RemoteKeys.layout("macos").let { it.main + it.nav + it.numpad }.flatten().filterNot { it.gap }
        // The main block's (the keypad has its own 1, ., ...).
        val byLabel = RemoteKeys.layout("macos").main.flatten().reversed().associateBy { it.label }
        assertEquals(0x04, byLabel["a"]!!.code)
        assertEquals(0x1D, byLabel["z"]!!.code)
        assertEquals(0x1E, byLabel["1"]!!.code)
        assertEquals(0x45, byLabel["F12"]!!.code)
        assertEquals(RemoteKeys.LGUI, byLabel["⌘"]!!.code)
        assertTrue(all.all { it.code in 1..0xE7 })
        // The Mac's bottom row has Command next to the space bar; a PC's Alt.
        val pc = RemoteKeys.layout("windows").main.last().map { it.label }
        assertEquals(listOf("Ctrl", "Win", "Alt", "", "Alt", "Win", "Menu", "Ctrl"), pc)
    }

    @Test fun shiftShowsTheOtherSymbols() {
        val row = RemoteKeys.layout("windows").main[1]
        assertEquals("!", row[1].shown(shift = true))
        assertEquals("1", row[1].shown(shift = false))
        assertEquals("A", RemoteKeys.layout("windows").main[3][1].shown(true))
    }

    @Test fun modifiersAreStickyThenLockedThenOff() {
        var m = RemoteKeys.Mods().tap(RemoteKeys.LCTRL)
        assertTrue(m.on(RemoteKeys.LCTRL))
        assertFalse(m.isLocked(RemoteKeys.LCTRL))
        // A key uses a one-shot modifier up.
        assertEquals(listOf(RemoteKeys.LCTRL), m.held)
        assertFalse(m.afterPress().on(RemoteKeys.LCTRL))
        // Tapped twice: locked, kept after keys; a third tap: off.
        m = m.tap(RemoteKeys.LCTRL)
        assertTrue(m.isLocked(RemoteKeys.LCTRL))
        assertTrue(m.afterPress().on(RemoteKeys.LCTRL))
        m = m.tap(RemoteKeys.LCTRL)
        assertFalse(m.on(RemoteKeys.LCTRL))
    }

    @Test fun severalModifiersHeldTogether() {
        val m = RemoteKeys.Mods().tap(RemoteKeys.LSHIFT).tap(RemoteKeys.LGUI)
        assertEquals(listOf(RemoteKeys.LSHIFT, RemoteKeys.LGUI), m.held)
        assertTrue(m.shift)
    }
}
