package com.mydomain.android.core

import androidx.compose.runtime.mutableStateMapOf
import com.mydomain.android.ffi.MdEngine
import org.json.JSONObject

/** A device at a glance, from the core (`features::presence`): the same
 *  state, route and icon the desktop shows. [state]: online, connecting,
 *  waking, asleep or offline; [route] while online: lan, direct, relay or
 *  bluetooth. */
data class Presence(val state: String, val route: String?, val lastSeenAgoS: Long?, val icon: String)

object Presences {
    /** node id -> its presence (changed on the main thread). */
    val map = mutableStateMapOf<String, Presence>()

    fun parse(o: JSONObject?): Presence? = o?.let {
        Presence(
            state = it.optString("state").ifEmpty { "offline" },
            route = it.optString("route").takeIf { r -> r.isNotEmpty() && r != "null" },
            lastSeenAgoS = if (it.isNull("last_seen_ago_s")) null else it.optLong("last_seen_ago_s"),
            icon = it.optString("icon").ifEmpty { "unknown" },
        )
    }

    /** Every device's presence (after start, and when the list changes). Any thread. */
    fun load(engine: MdEngine) {
        val json = runCatching { JSONObject(engine.presencesJson()) }.getOrNull() ?: return
        val all = HashMap<String, Presence>()
        for (node in json.keys()) parse(json.optJSONObject(node))?.let { all[node] = it }
        Core.onMain {
            map.clear()
            map.putAll(all)
        }
    }

    /** A `presence` event: `{node, presence}`. Main thread. */
    fun apply(o: JSONObject) {
        val node = o.optString("node").ifEmpty { return }
        parse(o.optJSONObject("presence"))?.let { map[node] = it }
    }
}
