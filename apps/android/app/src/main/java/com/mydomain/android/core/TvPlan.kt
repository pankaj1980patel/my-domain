package com.mydomain.android.core

/**
 * The pure rules for running on a TV (tested on the JVM): is this device a
 * TV, what a TV doesn't offer, and the keys a phone's remote sends it.
 * No Android types, so it runs in plain unit tests; the Android side is
 * `ui/tv/FormFactor.kt` (detection, once) and `TvRemote.kt` (playing keys).
 */
object FormFactorPlan {
    /** `Configuration.UI_MODE_TYPE_TELEVISION`. */
    const val UI_MODE_TELEVISION = 4

    /**
     * A TV when Android says so (the UI mode type), or when it has the
     * leanback feature and no touch screen (a box or stick that never
     * reports the UI mode). A phone or tablet, even one with the leanback
     * feature listed, keeps its touch screen and stays a phone.
     */
    fun isTv(uiModeType: Int, leanback: Boolean, touchscreen: Boolean): Boolean =
        uiModeType == UI_MODE_TELEVISION || (leanback && !touchscreen)
}

/** What a TV has and a phone has. */
data class TvHardware(
    val gps: Boolean = false,
    val camera: Boolean = false,
)

/** What a TV hides or says differently. */
object TvPlan {
    /** What the receive-only TV screen lists under Recent activity: what
     *  came in from your other devices, not links going up or down or what
     *  the TV sent. */
    private val RECEIVED = setOf(
        "file_received", "file_receiving", "file_receive_failed", "link_downloaded",
        "clip_in", "msg_in", "notification", "call", "read_later", "note", "timer",
    )

    fun isReceived(action: String): Boolean = action in RECEIVED

    /** Settings groups (by name) with nothing for a TV: "Save battery". */
    val hiddenSettingsGroups: Set<String> = setOf("Battery")

    /** Tiles (the ids Search uses) hidden on a TV whatever it has: they need
     *  a touch screen (the touchpad), photos, or a phone's wallpaper. */
    private val alwaysHiddenTiles = setOf("touchpad", "photos", "wallpaper", "battery")

    /** Settings tiles hidden on a TV with [hw]: the always-hidden ones, and
     *  location sharing and the camera when it has no GPS or camera. */
    fun hiddenSettingsTiles(hw: TvHardware): Set<String> = buildSet {
        addAll(alwaysHiddenTiles)
        if (!hw.gps) add("location")
        if (!hw.camera) add("camera")
    }

    /** Set-up checklist items a TV never needs (shown as "not needed"):
     *  location, photos, microphone capture of calls, brightness, lost
     *  mode's full-screen alert, widgets and quick tiles, the phone
     *  maker's autostart page. */
    fun setupNotNeeded(hw: TvHardware): Set<SetupItem> = buildSet {
        add(SetupItem.PHOTOS)
        add(SetupItem.WRITE_SETTINGS)
        add(SetupItem.FULL_SCREEN)
        add(SetupItem.WIDGET)
        add(SetupItem.QUICK_TILES)
        add(SetupItem.AUTOSTART)
        add(SetupItem.MICROPHONE)
        if (!hw.gps) {
            add(SetupItem.LOCATION_SHARING)
            add(SetupItem.LOCATION_PERMISSION)
        }
    }

    /** Actions a TV never lists in its status (so other devices don't show
     *  buttons that can't work): a ringer mode, calls, where it is, lost
     *  mode, brightness and screen timeout. */
    fun hiddenActions(hw: TvHardware): Set<String> = buildSet {
        add("ringer")
        add("lost")
        add("screen_settings")
        add("dial")
        if (!hw.gps) add("locate")
    }

    /** "Home screen" onboarding groups a TV leaves out (no location to find). */
    fun hiddenOnboardingGroups(hw: TvHardware): Set<String> = if (hw.gps) emptySet() else setOf("find")
}

/**
 * The keys a phone's remote page sends a TV, as the `key` action's `key`
 * argument (`Controls.run`, the action computers already use for Back and
 * Home on a phone), and what each is on the TV.
 */
object TvRemotePlan {
    /** Every key the remote offers, in the order it shows them. */
    val KEYS: List<String> = listOf(
        "dpad_up", "dpad_down", "dpad_left", "dpad_right", "dpad_center",
        "back", "home",
        "volume_up", "volume_down", "mute",
        "play_pause", "next", "previous",
        "power", "wake", "sleep", "menu", "settings", "channel_up", "channel_down",
        "rewind", "fast_forward", "del", "enter",
    )

    /** Android key codes (`KeyEvent.KEYCODE_*`, written out so this stays pure). */
    private val CODES = mapOf(
        "dpad_up" to 19, "dpad_down" to 20, "dpad_left" to 21, "dpad_right" to 22, "dpad_center" to 23,
        "back" to 4, "home" to 3,
        "volume_up" to 24, "volume_down" to 25, "mute" to 164,
        "play_pause" to 85, "next" to 87, "previous" to 88,
        "power" to 26, "wake" to 224, "sleep" to 223, "menu" to 82, "settings" to 176, "channel_up" to 166, "channel_down" to 167,
        "rewind" to 89, "fast_forward" to 90, "del" to 67, "enter" to 66,
    )

    /** Media keys the audio manager can play without Shizuku. */
    private val MEDIA = setOf("play_pause", "next", "previous", "rewind", "fast_forward")

    /** The key code for [key], or null if the remote doesn't have it. */
    fun keyCode(key: String): Int? = CODES[key]

    /** Keys only a TV's remote sends (back and home already work on phones
     *  through the Accessibility helper, unchanged). */
    fun isTvOnly(key: String): Boolean = key in CODES && key != "back" && key != "home"

    /** How the TV plays a key. */
    enum class Route {
        /** `input keyevent <code>` through Shizuku: any key. */
        SHELL,

        /** An Accessibility global action (Back, Home, and the D-pad from Android 13). */
        HELPER,

        /** The audio manager: volume, mute and media keys. */
        AUDIO,

        /** Nothing available: Shizuku not ready and no helper to use. */
        NONE,
    }

    /** `AccessibilityService.GLOBAL_ACTION_DPAD_*` appeared in Android 13. */
    const val DPAD_GLOBAL_SDK = 33

    /** The way to play [key] with what the TV has: Shizuku first (it presses
     *  the real key), then the Accessibility helper for the keys it can
     *  press, then the audio manager for volume and media. */
    fun route(key: String, shizuku: Boolean, helper: Boolean, sdk: Int): Route {
        if (key !in CODES) return Route.NONE
        if (shizuku) return Route.SHELL
        val dpad = key.startsWith("dpad_")
        if (helper && (key == "back" || key == "home" || (dpad && sdk >= DPAD_GLOBAL_SDK))) return Route.HELPER
        if (key.startsWith("volume_") || key == "mute" || key in MEDIA) return Route.AUDIO
        return Route.NONE
    }

    /** Typed words as one `input text` argument: `input` reads "%s" as a
     *  space, and it can only type plain ASCII, so anything else is
     *  dropped. Null when nothing typeable is left. */
    fun inputText(text: String): String? {
        val kept = text.filter { it.code in 0x20..0x7E }
        if (kept.isBlank()) return null
        return kept.replace(" ", "%s")
    }

    /** The remote can't do much: no Shizuku and no helper means only
     *  volume and media work. */
    fun fullyWorks(shizuku: Boolean, helper: Boolean, sdk: Int): Boolean =
        shizuku || (helper && sdk >= DPAD_GLOBAL_SDK)
}
