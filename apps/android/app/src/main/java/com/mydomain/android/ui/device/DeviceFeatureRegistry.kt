package com.mydomain.android.ui.device

import android.content.Context
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import com.mydomain.android.R
import com.mydomain.android.core.Core
import com.mydomain.android.core.DeviceFeature
import com.mydomain.android.core.DeviceKinds
import com.mydomain.android.core.DeviceStatus
import com.mydomain.android.ui.pageKind

// The Android twin of the desktop's lib/deviceFeatures.ts: one table that
// drives the device page. A feature is one row of "All features", one
// candidate for the pinned actions, one thing the search finds. What a
// device really offers still comes from its status (the page's tile ids,
// DeviceTiles.kt): an entry here only says how to present it.

/** The six groups of "All features", in order. (Settings is the header
 *  menu's and the Details sheet's, not a group.) */
enum class FeatureGroup(val id: String, @StringRes val label: Int) {
    Screen("screen", R.string.dp_group_screen),
    Files("files", R.string.dp_group_files),
    Talk("talk", R.string.dp_group_talk),
    Media("media", R.string.dp_group_media),
    Find("find", R.string.dp_group_find),
    Automation("automation", R.string.dp_group_automation),
}

/** Why a row can or can't run now. [Unsupported] rows are not listed. */
enum class StateKind { Ok, Offline, Locked, Permission, Disabled, Unsupported }

/** What the fix button of a [FeatureState] does. [Connect] connects the
 *  device; [Open] opens the feature's own screen, where the way to grant or
 *  enable it is (the permission is on the other device, or in a tile). */
enum class Fix(@StringRes val label: Int) {
    Connect(R.string.connect),
    Grant(R.string.dp_fix_grant),
    Enable(R.string.dp_fix_enable),
    Open(R.string.dp_fix_open),
}

data class FeatureState(val kind: StateKind, @StringRes val reason: Int? = null, val fix: Fix? = null) {
    val ok: Boolean get() = kind == StateKind.Ok

    @get:StringRes
    val label: Int?
        get() = when (kind) {
            StateKind.Offline -> R.string.dp_state_offline
            StateKind.Locked -> R.string.dp_state_locked
            StateKind.Permission -> R.string.dp_state_permission
            StateKind.Disabled -> R.string.dp_state_disabled
            else -> null
        }
}

/** How a feature is used: [Instant] runs at once; [Popover] and [Dialog]
 *  open a small bottom sheet; [Drawer] a tall one; [Workspace] its own
 *  screen (DeviceFeatureScreen). On a phone a "panel" is always a sheet. */
enum class Interaction { Instant, Popover, Dialog, Drawer, Workspace }

/** Panels that open as a bottom sheet over the page. (No dial pad: a phone
 *  can't place a call through another device.) */
enum class PanelId { Volume, Media }

enum class DeviceClass { Phone, Computer, Tv, Headless }

/**
 * One feature of the directory. [tiles]: the page tile ids (DeviceTiles.kt)
 * that carry it; it is offered when the device offers one of them (and
 * [extra] holds). [opens]: the [DeviceFeature] screen that holds it.
 * [needsLink]: false for what the core queues until the device is reachable
 * (a message, a clipboard ask, a ring, a file).
 */
class DevFeature(
    val id: String,
    @StringRes val title: Int,
    @DrawableRes val icon: Int,
    val group: FeatureGroup,
    val interaction: Interaction,
    val tiles: List<String>,
    val opens: DeviceFeature,
    val keywords: List<String> = emptyList(),
    val panel: PanelId? = null,
    val needsLink: Boolean = true,
    val extra: (DeviceStatus?) -> Boolean = { true },
    /** Permission / disabled rules, from the device's own report. */
    val derive: (DeviceStatus?) -> FeatureState? = { null },
)

object DeviceFeatureRegistry {
    val all: List<DevFeature> = listOf(
        // Screen & control
        DevFeature(
            "screen", R.string.home_q_screen, R.drawable.ic_lucide_monitor, FeatureGroup.Screen, Interaction.Workspace,
            listOf("phone-screen", "screen-share"), DeviceFeature.Screen,
            keywords = listOf("view screen", "mirror", "display", "cast", "share screen"),
            derive = { st ->
                if (st != null && st.screenView && st.screenNeeds != null) {
                    FeatureState(StateKind.Permission, R.string.dp_why_screen_perm, Fix.Open)
                } else {
                    null
                }
            },
        ),
        DevFeature(
            "remote", R.string.touchpad_title, R.drawable.ic_lucide_mouse_pointer_2, FeatureGroup.Screen, Interaction.Workspace,
            listOf("touchpad"), DeviceFeature.Touchpad,
            keywords = listOf("remote control", "mouse", "keyboard", "touchpad", "slides", "presentation"),
            derive = { st ->
                if (st?.inputNeeds != null) FeatureState(StateKind.Permission, R.string.dp_why_input_perm, Fix.Open) else null
            },
        ),
        DevFeature(
            "tv-remote", R.string.tvr_title, R.drawable.ic_lucide_tv, FeatureGroup.Screen, Interaction.Workspace,
            listOf("tv-remote"), DeviceFeature.Remote, keywords = listOf("tv remote", "d-pad", "keys", "navigate"),
        ),
        DevFeature(
            "open-link", R.string.ctl_group_open, R.drawable.ic_lucide_external_link, FeatureGroup.Screen, Interaction.Dialog,
            listOf("control-open"), DeviceFeature.OpenLink,
            keywords = listOf("open link", "launch app", "open url", "launch", "browser"),
        ),
        // Files & clipboard
        DevFeature(
            "send-file", R.string.home_q_send, R.drawable.ic_lucide_send, FeatureGroup.Files, Interaction.Instant,
            listOf("files"), DeviceFeature.Files, keywords = listOf("send file", "upload", "transfer", "share file", "folder"),
            needsLink = false,
        ),
        DevFeature(
            "browse", R.string.browse_title, R.drawable.ic_lucide_folder_open, FeatureGroup.Files, Interaction.Workspace,
            listOf("browse"), DeviceFeature.Files, keywords = listOf("browse files", "storage", "folders", "download"),
            derive = { st ->
                if (st?.sharedFolders == 0) FeatureState(StateKind.Disabled, R.string.dp_why_no_folders, Fix.Open) else null
            },
        ),
        DevFeature(
            "clipboard", R.string.clipboard_title, R.drawable.ic_lucide_clipboard, FeatureGroup.Files, Interaction.Instant,
            listOf("clipboard"), DeviceFeature.Clipboard, keywords = listOf("clipboard", "copy", "paste", "get clipboard"),
            needsLink = false,
        ),
        DevFeature(
            "clip-history", R.string.clip_history_title, R.drawable.ic_lucide_clock, FeatureGroup.Files, Interaction.Workspace,
            listOf("clipboard-history"), DeviceFeature.Clipboard, keywords = listOf("clipboard history", "clips", "copied"),
            needsLink = false,
        ),
        // Messages & calls (calls: only texts, calls and contacts of a phone are read here)
        DevFeature(
            "chat", R.string.chat_title, R.drawable.ic_lucide_message_circle, FeatureGroup.Talk, Interaction.Workspace,
            listOf("chat"), DeviceFeature.Messages, keywords = listOf("message", "chat", "text", "talk", "conversation"),
            needsLink = false,
        ),
        DevFeature(
            "notifications", R.string.dev_act_notifications, R.drawable.ic_lucide_bell, FeatureGroup.Talk, Interaction.Dialog,
            listOf("computer-notifs", "notify", "apps"), DeviceFeature.Notifications,
            keywords = listOf("notifications", "alerts", "apps", "mirror notifications"),
            derive = { st ->
                if (st?.notifShare == false) FeatureState(StateKind.Disabled, R.string.dp_why_notif_off, Fix.Enable) else null
            },
        ),
        // Media & audio
        DevFeature(
            "media", R.string.media_title, R.drawable.ic_lucide_music, FeatureGroup.Media, Interaction.Popover,
            listOf("now-playing"), DeviceFeature.Media, panel = PanelId.Media,
            keywords = listOf("media", "playing", "music", "play", "pause", "skip", "player"),
            derive = { st ->
                if (st != null && !st.mediaCtl) FeatureState(StateKind.Disabled, R.string.dp_why_media_view, null) else null
            },
        ),
        DevFeature(
            "volume", R.string.dp_volume, R.drawable.ic_lucide_volume_2, FeatureGroup.Media, Interaction.Popover,
            listOf("control-sound"), DeviceFeature.Media, panel = PanelId.Volume,
            keywords = listOf("volume", "sound", "mute", "ringer", "louder", "quieter"),
            derive = { st ->
                if (st != null && st.volumeFixed && "mute" !in st.actions) FeatureState(StateKind.Disabled, R.string.dp_why_volume_fixed, null) else null
            },
        ),
        DevFeature(
            "audio", R.string.dev_feat_audio, R.drawable.ic_lucide_music, FeatureGroup.Media, Interaction.Dialog,
            listOf("phone-audio", "computer-audio", "phone-send-audio", "phone-hear-audio"), DeviceFeature.Audio,
            keywords = listOf("audio", "play sound", "hear", "speaker", "stream audio"),
        ),
        // Find & power
        DevFeature(
            "ring", R.string.home_q_ring, R.drawable.ic_lucide_bell_ring, FeatureGroup.Find, Interaction.Instant,
            listOf("control"), DeviceFeature.Find, keywords = listOf("ring", "find my phone", "alarm", "beep"),
            needsLink = false,
        ),
        DevFeature(
            "locate", R.string.dev_act_find, R.drawable.ic_lucide_map_pin, FeatureGroup.Find, Interaction.Workspace,
            listOf("control"), DeviceFeature.Find, keywords = listOf("locate", "location", "map", "where", "find"),
            extra = { st -> st != null && "locate" in st.actions },
        ),
        DevFeature(
            "power", R.string.ctl_group_screen, R.drawable.ic_lucide_power, FeatureGroup.Find, Interaction.Dialog,
            listOf("control-screen"), DeviceFeature.Control,
            keywords = listOf("lock", "power", "restart", "slides", "presentation"),
        ),
        DevFeature(
            "connections", R.string.conn_tile_title, R.drawable.ic_lucide_sliders_horizontal, FeatureGroup.Find, Interaction.Dialog,
            listOf("connections"), DeviceFeature.Control,
            keywords = listOf(
                "wifi", "wi-fi", "network", "bluetooth", "headphones", "earbuds", "speaker", "connect", "disconnect", "pair",
                "mobile data", "hotspot", "location", "airplane", "quick settings", "flashlight", "torch",
                "brightness", "rotate", "keep awake", "screen timeout",
            ),
        ),
        // Automation
        DevFeature(
            "commands", R.string.run_title, R.drawable.ic_lucide_terminal, FeatureGroup.Automation, Interaction.Drawer,
            listOf("commands"), DeviceFeature.Control,
            keywords = listOf("run command", "command", "script", "shell", "automation", "run"),
        ),
    )

    fun byId(id: String): DevFeature? = all.firstOrNull { it.id == id }

    /** The page tile that carries [f] for a device offering [available]. */
    fun tileOf(f: DevFeature, available: Set<String>): String? = f.tiles.firstOrNull { it in available }

    /** Features the device offers (unsupported ones are dropped), in table order. */
    fun offered(available: Set<String>, st: DeviceStatus?): List<DevFeature> =
        all.filter { f -> f.tiles.any { it in available } && f.extra(st) }

    /**
     * Why [f] can or can't run now. Field → state:
     * - not linked and the feature needs a live link → Offline ("Reconnect…", Connect)
     * - the device reported lost mode (`DeviceStatus.lost`) → Locked
     * - a computer's `screenNeeds` / `inputNeeds` → Permission (grant on that computer: Open)
     * - `sharedFolders == 0`, `notifShare == false`, no `mediaCtl`, `volumeFixed` → Disabled
     * - else Ok. Unsupported never reaches here (see [offered]).
     */
    fun state(f: DevFeature, st: DeviceStatus?, linked: Boolean): FeatureState {
        if (f.needsLink && !linked) return FeatureState(StateKind.Offline, R.string.dp_why_offline, Fix.Connect)
        if (st?.lost == true && f.needsLink) return FeatureState(StateKind.Locked, R.string.dp_why_lost, null)
        return f.derive(st) ?: FeatureState(StateKind.Ok)
    }

    /** Search: [query]'s words each match the title, group, id or a keyword. */
    fun matches(f: DevFeature, title: String, group: String, query: String): Boolean {
        val words = query.trim().lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (words.isEmpty()) return true
        val hay = (listOf(title, group, f.id) + f.keywords).joinToString(" ").lowercase()
        return words.all { it in hay }
    }

    // --- device class and default pins (design guide §5) ---

    fun deviceClass(node: String): DeviceClass {
        val form = DeviceKinds.kinds[node]?.form
        return when {
            form == "tv" -> DeviceClass.Tv
            pageKind(node) == "phone" -> DeviceClass.Phone
            form == "server" || form == "headless" -> DeviceClass.Headless
            else -> DeviceClass.Computer
        }
    }

    /** What is pinned when nothing is saved: the guide's table (a phone has
     *  no "Call", so Messages stands in). */
    fun defaultPins(node: String): List<String> = when (deviceClass(node)) {
        DeviceClass.Phone -> listOf("screen", "send-file", "chat", "ring")
        DeviceClass.Computer -> listOf("remote", "send-file", "clipboard", "commands")
        DeviceClass.Tv -> listOf("tv-remote", "volume", "open-link", "media")
        DeviceClass.Headless -> listOf("commands", "browse", "locate", "power")
    }

    const val MAX_PINS = 8
}

/** Each device's own pins, kept on this phone ("dev_pins:<node>" in the
 *  app's "md" preferences, feature ids joined by commas). [version] changes
 *  when one changes, so the page re-reads. */
object DevicePins {
    var version by mutableIntStateOf(0)
        private set

    private fun prefs(ctx: Context) = ctx.applicationContext.getSharedPreferences("md", Context.MODE_PRIVATE)
    private fun key(node: String) = "dev_pins:$node"

    /** The saved ids, or null when the user never changed them. */
    fun saved(ctx: Context, node: String): List<String>? =
        prefs(ctx).getString(key(node), null)?.split(',')?.filter { it.isNotEmpty() }

    fun save(ctx: Context, node: String, ids: List<String>) {
        prefs(ctx).edit().putString(key(node), ids.take(DeviceFeatureRegistry.MAX_PINS).joinToString(",")).apply()
        version++
    }

    fun reset(ctx: Context, node: String) {
        prefs(ctx).edit().remove(key(node)).apply()
        version++
    }

    /** Pinned ids to show: the saved ones (else the class defaults) that the device offers. */
    fun effective(ctx: Context, node: String, offered: List<DevFeature>): List<DevFeature> {
        val ids = saved(ctx, node) ?: DeviceFeatureRegistry.defaultPins(node)
        return ids.mapNotNull { id -> offered.firstOrNull { it.id == id } }
    }

    /** Forget a removed device's pins. */
    fun forget(ctx: Context, node: String) {
        prefs(ctx).edit().remove(key(node)).apply()
        version++
    }
}

/** Is [node] reachable now (a live link)? */
internal fun linkedNow(node: String): Boolean = Core.links.containsKey(node)
