package com.mydomain.android.core

/**
 * What a device's page offers, as separate screens. The page itself
 * ([Dest.Kind.Device]) is a short hub: who the device is and one row per
 * feature; each feature opens on its own screen ([Dest.Kind.DeviceFeature]).
 * Pure (no Android), so the mapping is unit-tested.
 *
 * Each feature hosts some of the device tiles (ids as in the UI's
 * `deviceTiles`; a tile appears only when the device offers it now), in
 * that list's order. Tile ids are the old saved page layouts' ids too:
 * those layouts (order, hidden) are no longer used.
 */
enum class DeviceFeature(val key: String, val section: Section, val tiles: List<String>, val own: Boolean = false) {
    Messages("messages", Section.TALK, listOf("chat")),
    Files("files", Section.TALK, listOf("files", "browse", "files-allow")),
    Clipboard("clipboard", Section.TALK, listOf("clipboard", "clipboard-history")),
    Notifications("notifications", Section.TALK, listOf("computer-notifs", "notify", "apps")),
    Screen("screen", Section.SEE, listOf("phone-screen", "screen-share")),
    Remote("remote", Section.SEE, listOf("tv-remote")),
    Touchpad("touchpad", Section.SEE, listOf("touchpad")),
    Audio("audio", Section.SOUND, listOf("phone-audio", "computer-audio", "phone-send-audio", "phone-hear-audio")),
    Media("media", Section.SOUND, listOf("now-playing", "control-sound")),
    Find("find", Section.TOOLS, listOf("control")),
    OpenLink("open", Section.TOOLS, listOf("control-open")),
    Control("control", Section.TOOLS, listOf("control-screen", "connections", "commands")),
    Details("details", Section.DEVICE, listOf("info", "connection")),

    /** Rename, security check, remove: always there, not made of tiles. */
    Settings("settings", Section.DEVICE, emptyList(), own = true),
    ;

    /** The hub's groups, in order. */
    enum class Section { TALK, SEE, SOUND, TOOLS, DEVICE }

    /** Draws its own scrolling and keeps a field at the bottom (the chat). */
    val fillsScreen: Boolean get() = this == Messages

    companion object {
        fun of(key: String?): DeviceFeature? = entries.firstOrNull { it.key == key }
    }
}

/** Where a "focus" string from a notification, search, activity row or
 *  shortcut lands. */
data class DeviceLink(
    val feature: DeviceFeature?,
    /** A tile of the feature to bring into view. */
    val tile: String? = null,
    val message: Long? = null,
    val clip: Long? = null,
    /** The name editor (Settings) opens. */
    val edit: Boolean = false,
)

object DeviceFeatures {
    private val byTile: Map<String, DeviceFeature> =
        DeviceFeature.entries.flatMap { f -> f.tiles.map { it to f } }.toMap()

    /** The feature that hosts tile [id] (null: an id this version doesn't have). */
    fun ofTile(id: String): DeviceFeature? = byTile[id]

    /** The old page's tab keys, mapped to what replaced them. "overview"
     *  is the hub (null). */
    private val legacyTab = mapOf(
        "comm" to DeviceFeature.Messages,
        "files" to DeviceFeature.Files,
        "remote" to DeviceFeature.Control,
        "media" to DeviceFeature.Media,
        "settings" to DeviceFeature.Settings,
    )

    /** What [focus] means: "msg:<id>" Messages at that message,
     *  "clip:<id>" Clipboard at that clip, "tile:<id>" the feature with
     *  that tile, "tab:<key>" a feature (or an old tab), "edit" Settings'
     *  name editor. Anything else (or unknown): the hub alone. */
    fun resolve(focus: String?): DeviceLink {
        if (focus == null) return DeviceLink(null)
        return when {
            focus == "edit" -> DeviceLink(DeviceFeature.Settings, edit = true)
            focus.startsWith("msg:") -> focus.removePrefix("msg:").toLongOrNull()
                ?.let { DeviceLink(DeviceFeature.Messages, "chat", message = it) } ?: DeviceLink(DeviceFeature.Messages)
            focus.startsWith("clip:") -> focus.removePrefix("clip:").toLongOrNull()
                ?.let { DeviceLink(DeviceFeature.Clipboard, "clipboard-history", clip = it) } ?: DeviceLink(DeviceFeature.Clipboard)
            focus.startsWith("tile:") -> focus.removePrefix("tile:").let { id ->
                ofTile(id)?.let { DeviceLink(it, id) } ?: DeviceLink(null)
            }
            focus.startsWith("tab:") -> focus.removePrefix("tab:").let { k ->
                DeviceLink(legacyTab[k] ?: DeviceFeature.of(k))
            }
            else -> DeviceLink(null)
        }
    }

    /** A feature screen's [Dest.b]: the feature, then what to bring up. */
    fun encode(feature: DeviceFeature, focus: String? = null): String =
        if (focus == null) feature.key else feature.key + SEP + focus

    /** [encode]'s two parts. */
    fun decode(b: String?): Pair<DeviceFeature?, String?> {
        if (b == null) return null to null
        val i = b.indexOf(SEP)
        return if (i < 0) DeviceFeature.of(b) to null else DeviceFeature.of(b.substring(0, i)) to b.substring(i + 1)
    }

    private const val SEP = "#"

    /** The screens to push for [node] and [focus]: the hub, then (when
     *  [focus] names a feature) that feature over it, so Back goes to the
     *  hub. A hub already on top of [stack] isn't pushed again. */
    fun open(stack: List<Dest>, node: String, focus: String?): List<Dest> {
        val link = resolve(focus)
        val hub = Dest(Dest.Kind.Device, node)
        var out = stack
        val top = out.lastOrNull()
        val onThisDevice = top != null && (top.kind == Dest.Kind.Device || top.kind == Dest.Kind.DeviceFeature) && top.a == node
        if (!onThisDevice) out = NavStack.push(out, hub)
        link.feature?.let { out = NavStack.push(out, Dest(Dest.Kind.DeviceFeature, node, encode(it, focus))) }
        return out
    }

    /** The features the hub lists for a device whose available tiles are
     *  [tiles], in hub order. Settings is always there; the others only
     *  when one of their tiles is. */
    fun visible(tiles: Set<String>): List<DeviceFeature> =
        DeviceFeature.entries.filter { it.own || it.tiles.any { t -> t in tiles } }

    /** The tile ids of [feature] present in [tiles], in the feature's order. */
    fun tilesOf(feature: DeviceFeature, tiles: Set<String>): List<String> = feature.tiles.filter { it in tiles }
}
