package com.mydomain.android.core

import com.mydomain.android.core.Dest.Kind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceFeaturesTest {
    @Test fun everyTileIsInOneFeature() {
        val all = DeviceFeature.entries.flatMap { it.tiles }
        assertEquals(all.size, all.toSet().size)
        // The ids of the old page's tiles (saved layouts), none left out.
        val old = listOf(
            "chat", "files", "browse", "clipboard", "clipboard-history", "tv-remote", "control", "control-sound",
            "control-screen", "control-open", "info", "connection", "commands", "touchpad", "screen-share", "phone-screen",
            "now-playing", "phone-audio", "computer-audio", "phone-send-audio", "phone-hear-audio", "computer-notifs", "notify", "apps", "files-allow",
        )
        old.forEach { assertTrue("$it has no feature", DeviceFeatures.ofTile(it) != null) }
    }

    @Test fun focusMapsToScreens() {
        assertEquals(DeviceLink(DeviceFeature.Messages, "chat", message = 123), DeviceFeatures.resolve("msg:123"))
        assertEquals(DeviceLink(DeviceFeature.Clipboard, "clipboard-history", clip = 9), DeviceFeatures.resolve("clip:9"))
        assertEquals(DeviceLink(DeviceFeature.Files, "browse"), DeviceFeatures.resolve("tile:browse"))
        assertEquals(DeviceLink(DeviceFeature.Messages, "chat"), DeviceFeatures.resolve("tile:chat"))
        assertEquals(DeviceLink(DeviceFeature.Screen, "screen-share"), DeviceFeatures.resolve("tile:screen-share"))
        assertEquals(DeviceLink(DeviceFeature.Touchpad, "touchpad"), DeviceFeatures.resolve("tile:touchpad"))
        assertEquals(DeviceLink(DeviceFeature.Settings, edit = true), DeviceFeatures.resolve("edit"))
        // The old tabs, and the new features by key.
        assertEquals(DeviceFeature.Files, DeviceFeatures.resolve("tab:files").feature)
        assertEquals(DeviceFeature.Messages, DeviceFeatures.resolve("tab:comm").feature)
        assertEquals(DeviceFeature.Control, DeviceFeatures.resolve("tab:remote").feature)
        assertEquals(DeviceFeature.Media, DeviceFeatures.resolve("tab:media").feature)
        assertEquals(DeviceFeature.Audio, DeviceFeatures.resolve("tab:audio").feature)
        // The hub alone: nothing, the old Overview, unknown things.
        listOf(null, "tab:overview", "tab:nope", "tile:nope", "other", "msg:x").forEach {
            val f = DeviceFeatures.resolve(it).feature
            if (it == "msg:x") assertEquals(DeviceFeature.Messages, f) else assertNull(it, f)
        }
    }

    @Test fun encodeRoundTrips() {
        assertEquals(DeviceFeature.Find to null, DeviceFeatures.decode(DeviceFeatures.encode(DeviceFeature.Find)))
        assertEquals(DeviceFeature.Messages to "msg:7", DeviceFeatures.decode(DeviceFeatures.encode(DeviceFeature.Messages, "msg:7")))
        assertEquals(null to null, DeviceFeatures.decode(null))
        assertEquals(null to null, DeviceFeatures.decode("gone"))
        // And through the saved back stack.
        val d = Dest(Kind.DeviceFeature, "n|1", DeviceFeatures.encode(DeviceFeature.Messages, "msg:7"))
        assertEquals(listOf(d), NavStack.decode(NavStack.encode(listOf(d))))
    }

    @Test fun hubListsWhatTheDeviceOffers() {
        // A bare phone: chat, files, clipboard and the notification sender, find, open, settings.
        val basic = setOf("chat", "files", "clipboard", "notify", "apps", "control", "control-open")
        assertEquals(
            listOf(
                DeviceFeature.Messages, DeviceFeature.Files, DeviceFeature.Clipboard, DeviceFeature.Notifications,
                DeviceFeature.Find, DeviceFeature.OpenLink, DeviceFeature.Settings,
            ),
            DeviceFeatures.visible(basic),
        )
        // A TV that takes keys, plays something, and can be browsed.
        val tv = basic + setOf("browse", "tv-remote", "now-playing", "phone-screen", "info")
        val shown = DeviceFeatures.visible(tv)
        assertTrue(DeviceFeature.Remote in shown && DeviceFeature.Media in shown && DeviceFeature.Screen in shown)
        assertFalse(DeviceFeature.Touchpad in shown)
        assertFalse(DeviceFeature.Audio in shown)
        assertEquals(listOf("files", "browse"), DeviceFeatures.tilesOf(DeviceFeature.Files, tv))
        assertEquals(listOf("files"), DeviceFeatures.tilesOf(DeviceFeature.Files, basic))
        // Nothing known yet: only what needs no status, and Settings.
        assertTrue(DeviceFeature.Settings in DeviceFeatures.visible(emptySet()))
        assertEquals(listOf(DeviceFeature.Settings), DeviceFeatures.visible(emptySet()))
    }

    @Test fun opensHubThenFeature() {
        val hub = Dest(Kind.Device, "n")
        val msg = Dest(Kind.DeviceFeature, "n", "messages#msg:5")
        assertEquals(listOf(hub), DeviceFeatures.open(emptyList(), "n", null))
        assertEquals(listOf(hub), DeviceFeatures.open(emptyList(), "n", "tab:overview"))
        assertEquals(listOf(hub, msg), DeviceFeatures.open(emptyList(), "n", "msg:5"))
        val search = Dest(Kind.Search)
        assertEquals(listOf(search, hub, msg), DeviceFeatures.open(listOf(search), "n", "msg:5"))
        // Already on that device's hub: just the feature over it.
        assertEquals(listOf(hub, msg), DeviceFeatures.open(listOf(hub), "n", "msg:5"))
        // Another device's hub underneath doesn't count.
        assertEquals(listOf(Dest(Kind.Device, "m"), hub), DeviceFeatures.open(listOf(Dest(Kind.Device, "m")), "n", null))
        assertEquals(
            listOf(hub, Dest(Kind.DeviceFeature, "n", "files#tile:browse")),
            DeviceFeatures.open(emptyList(), "n", "tile:browse"),
        )
    }

    @Test fun removingADeviceLeavesItsScreens() {
        val s = listOf(
            Dest(Kind.Search), Dest(Kind.Device, "n"), Dest(Kind.DeviceFeature, "n", "settings"),
            Dest(Kind.Device, "m"),
        )
        assertEquals(listOf(Dest(Kind.Search), Dest(Kind.Device, "m")), NavStack.leaveDevice(s, "n"))
    }

    @Test fun featureScreensFadeApartPerFeature() {
        val a = NavStack.key(Dest(Kind.DeviceFeature, "n", "messages#msg:1"))
        val b = NavStack.key(Dest(Kind.DeviceFeature, "n", "messages#msg:2"))
        val c = NavStack.key(Dest(Kind.DeviceFeature, "n", "files"))
        assertEquals(a, b)
        assertTrue(a != c)
        assertTrue(a != NavStack.key(Dest(Kind.Device, "n")))
    }
}
