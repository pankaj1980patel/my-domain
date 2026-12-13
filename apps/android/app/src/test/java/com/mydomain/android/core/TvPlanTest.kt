package com.mydomain.android.core

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TvPlanTest {

    // --- Is it a TV? ---

    @Test
    fun televisionUiModeIsATv() {
        assertTrue(FormFactorPlan.isTv(uiModeType = 4, leanback = false, touchscreen = true))
        assertTrue(FormFactorPlan.isTv(4, leanback = true, touchscreen = false))
    }

    @Test
    fun aLeanbackDeviceWithoutATouchScreenIsATv() {
        // A box or stick that never reports the television UI mode.
        assertTrue(FormFactorPlan.isTv(uiModeType = 1, leanback = true, touchscreen = false))
    }

    @Test
    fun phonesAndTabletsStayPhones() {
        assertFalse(FormFactorPlan.isTv(1, leanback = false, touchscreen = true))
        // Even one that lists the leanback feature keeps its touch screen.
        assertFalse(FormFactorPlan.isTv(1, leanback = true, touchscreen = true))
        // Car, desk, watch UI modes are not a TV.
        assertFalse(FormFactorPlan.isTv(3, leanback = false, touchscreen = true))
        assertFalse(FormFactorPlan.isTv(6, leanback = false, touchscreen = true))
    }

    @Test
    fun theFormToldToPeersMatchesTheDetection() {
        // DeviceKinds.reportOwn passes the same check to the form: a TV says "tv"...
        assertEquals("tv", DeviceKindPlan.form(smallestWidthDp = 960, hinge = false, leanback = true))
        assertEquals("tv", DeviceKindPlan.form(360, hinge = false, leanback = true))
        // ...which the core draws with the TV icon.
        assertEquals("tv", DeviceKindPlan.androidIcon("tv"))
        assertEquals("android_phone", DeviceKindPlan.androidIcon("phone"))
        assertEquals("phone", DeviceKindPlan.form(360, hinge = false, leanback = false))
    }

    // --- What a TV hides ---

    @Test
    fun saveBatteryIsHiddenOnATv() {
        assertTrue("Battery" in TvPlan.hiddenSettingsGroups)
        assertFalse("Phone" in TvPlan.hiddenSettingsGroups)
        assertFalse("Account" in TvPlan.hiddenSettingsGroups)
    }

    @Test
    fun settingsTilesFollowTheHardware() {
        val none = TvPlan.hiddenSettingsTiles(TvHardware())
        assertTrue(setOf("touchpad", "photos", "wallpaper", "location", "camera").all { it in none })
        val withGps = TvPlan.hiddenSettingsTiles(TvHardware(gps = true, camera = true))
        assertFalse("location" in withGps)
        assertFalse("camera" in withGps)
        // Touch-only and phone-only ones stay hidden whatever it has.
        assertTrue("touchpad" in withGps)
        assertTrue("wallpaper" in withGps)
    }

    @Test
    fun setupLeavesOutWhatATvNeverNeeds() {
        val skip = TvPlan.setupNotNeeded(TvHardware())
        assertTrue(SetupItem.LOCATION_SHARING in skip)
        assertTrue(SetupItem.LOCATION_PERMISSION in skip)
        assertTrue(SetupItem.PHOTOS in skip)
        assertTrue(SetupItem.WIDGET in skip)
        // What the remote and the core need stays: the helper, Shizuku, notifications, battery.
        assertFalse(SetupItem.ACCESSIBILITY_HELPER in skip)
        assertFalse(SetupItem.SHIZUKU in skip)
        assertFalse(SetupItem.NOTIFICATIONS in skip)
        assertFalse(SetupItem.BATTERY in skip)
        // A TV with GPS keeps the location rows.
        assertFalse(SetupItem.LOCATION_PERMISSION in TvPlan.setupNotNeeded(TvHardware(gps = true)))
    }

    @Test
    fun aTvListsNoRingerCallsOrLostMode() {
        val hidden = TvPlan.hiddenActions(TvHardware())
        assertTrue(setOf("ringer", "dial", "lost", "screen_settings", "locate").all { it in hidden })
        assertFalse("key" in hidden)
        assertFalse("volume" in hidden)
        assertFalse("locate" in TvPlan.hiddenActions(TvHardware(gps = true)))
    }

    @Test
    fun onboardingLeavesOutFindWithoutGps() {
        assertEquals(setOf("find"), TvPlan.hiddenOnboardingGroups(TvHardware()))
        assertTrue(TvPlan.hiddenOnboardingGroups(TvHardware(gps = true)).isEmpty())
        assertTrue("find" in HealthPlan.GROUPS)
    }

    // --- The remote's keys ---

    @Test
    fun everyRemoteKeyHasAnAndroidKeyCode() {
        // KeyEvent.KEYCODE_*: DPAD_UP 19, DOWN 20, LEFT 21, RIGHT 22, CENTER 23, BACK 4, HOME 3,
        // VOLUME_UP 24, VOLUME_DOWN 25, VOLUME_MUTE 164, MEDIA_PLAY_PAUSE 85, NEXT 87, PREVIOUS 88.
        val expect = mapOf(
            "dpad_up" to 19, "dpad_down" to 20, "dpad_left" to 21, "dpad_right" to 22, "dpad_center" to 23,
            "back" to 4, "home" to 3, "volume_up" to 24, "volume_down" to 25, "mute" to 164,
            "play_pause" to 85, "next" to 87, "previous" to 88,
            // POWER 26, WAKEUP 224, SLEEP 223, MENU 82, SETTINGS 176, CHANNEL_UP 166, CHANNEL_DOWN 167,
            // MEDIA_REWIND 89, MEDIA_FAST_FORWARD 90, DEL 67, ENTER 66.
            "power" to 26, "wake" to 224, "sleep" to 223, "menu" to 82, "settings" to 176, "channel_up" to 166, "channel_down" to 167,
            "rewind" to 89, "fast_forward" to 90, "del" to 67, "enter" to 66,
        )
        assertEquals(expect.keys, TvRemotePlan.KEYS.toSet())
        expect.forEach { (k, code) -> assertEquals(k, code, TvRemotePlan.keyCode(k)) }
        assertEquals(TvRemotePlan.KEYS.size, TvRemotePlan.KEYS.toSet().size)
    }

    @Test
    fun unknownKeysAreRefused() {
        assertNull(TvRemotePlan.keyCode("recents"))
        assertEquals(TvRemotePlan.Route.NONE, TvRemotePlan.route("recents", shizuku = true, helper = true, sdk = 34))
    }

    @Test
    fun backAndHomeAreNotTvOnly() {
        // Phones already do Back and Home through the helper, unchanged.
        assertFalse(TvRemotePlan.isTvOnly("back"))
        assertFalse(TvRemotePlan.isTvOnly("home"))
        assertTrue(TvRemotePlan.isTvOnly("dpad_up"))
        assertTrue(TvRemotePlan.isTvOnly("volume_up"))
        // The phone-only helper keys are not the remote's.
        assertFalse(TvRemotePlan.isTvOnly("recents"))
        assertFalse(TvRemotePlan.isTvOnly("lock"))
    }

    @Test
    fun shizukuPlaysAnyKeyAsTheRealKey() {
        TvRemotePlan.KEYS.forEach {
            assertEquals(it, TvRemotePlan.Route.SHELL, TvRemotePlan.route(it, shizuku = true, helper = false, sdk = 34))
        }
    }

    @Test
    fun theHelperPlaysBackHomeAndFromAndroid13TheDpad() {
        assertEquals(TvRemotePlan.Route.HELPER, TvRemotePlan.route("back", false, true, 30))
        assertEquals(TvRemotePlan.Route.HELPER, TvRemotePlan.route("home", false, true, 30))
        assertEquals(TvRemotePlan.Route.HELPER, TvRemotePlan.route("dpad_left", false, true, 33))
        assertEquals(TvRemotePlan.Route.NONE, TvRemotePlan.route("dpad_left", false, true, 32))
        assertEquals(TvRemotePlan.Route.NONE, TvRemotePlan.route("dpad_center", false, false, 34))
    }

    @Test
    fun volumeAndMediaAlwaysWork() {
        listOf("volume_up", "volume_down", "mute", "play_pause", "next", "previous").forEach {
            assertEquals(it, TvRemotePlan.Route.AUDIO, TvRemotePlan.route(it, shizuku = false, helper = false, sdk = 28))
        }
    }

    @Test
    fun backAndHomeNeedShizukuOrTheHelper() {
        assertEquals(TvRemotePlan.Route.NONE, TvRemotePlan.route("back", false, false, 34))
        assertFalse(TvRemotePlan.fullyWorks(shizuku = false, helper = false, sdk = 34))
        assertFalse(TvRemotePlan.fullyWorks(shizuku = false, helper = true, sdk = 31))
        assertTrue(TvRemotePlan.fullyWorks(shizuku = false, helper = true, sdk = 33))
        assertTrue(TvRemotePlan.fullyWorks(shizuku = true, helper = false, sdk = 28))
    }

    // --- The TV wording files ---

    private val res = File("src/main/res")
    private val locales = listOf("", "hi", "es", "gu", "mr", "ta")

    private fun names(f: File): Set<String> {
        assertTrue("missing ${f.path}", f.exists())
        return Regex("<string name=\"([a-z0-9_]+)\"").findAll(f.readText()).map { it.groupValues[1] }.toSet()
    }

    private fun dir(l: String, suffix: String = "") = File(res, "values" + (if (l.isEmpty()) "" else "-$l") + suffix)

    @Test
    fun tvWordingOverridesRealStringsInEveryLocale() {
        val base = names(File(res, "values/strings.xml"))
        val english = names(File(dir("", "-television"), "strings.xml"))
        assertTrue(english.isNotEmpty())
        assertTrue("overrides a string that doesn't exist: ${english - base}", base.containsAll(english))
        locales.forEach { l ->
            assertEquals("values${l}-television names", english, names(File(dir(l, "-television"), "strings.xml")))
        }
    }

    @Test
    fun remoteStringsAreInEveryLocaleAndUsed() {
        val english = names(File(dir(""), "strings_tv.xml"))
        assertTrue("tvr_title" in english && "tvr_ok" in english)
        locales.forEach { l -> assertEquals("values$l strings_tv", english, names(File(dir(l), "strings_tv.xml"))) }
        assertNotNull(english)
    }

    @Test
    fun the_receive_screen_lists_what_came_in_not_links_or_what_the_tv_sent() {
        listOf("file_received", "clip_in", "msg_in", "link_downloaded", "notification").forEach {
            assertTrue(it, TvPlan.isReceived(it))
        }
        listOf("link_up", "link_down", "file_sent", "clip_out", "msg_out", "link_downloaded_there", "key_changed").forEach {
            assertFalse(it, TvPlan.isReceived(it))
        }
    }

    @Test
    fun powerAndMenuNeedShizukuButMediaKeysDoNot() {
        assertEquals(TvRemotePlan.Route.NONE, TvRemotePlan.route("power", shizuku = false, helper = true, sdk = 34))
        assertEquals(TvRemotePlan.Route.NONE, TvRemotePlan.route("menu", shizuku = false, helper = true, sdk = 34))
        assertEquals(TvRemotePlan.Route.AUDIO, TvRemotePlan.route("rewind", shizuku = false, helper = false, sdk = 28))
        assertEquals(TvRemotePlan.Route.AUDIO, TvRemotePlan.route("fast_forward", shizuku = false, helper = false, sdk = 28))
    }

    @Test
    fun typedTextBecomesOneInputArgument() {
        assertEquals("hello%sworld", TvRemotePlan.inputText("hello world"))
        assertEquals("caf", TvRemotePlan.inputText("café"))
        assertNull(TvRemotePlan.inputText("  "))
        assertNull(TvRemotePlan.inputText("नमस्ते"))
    }
}
