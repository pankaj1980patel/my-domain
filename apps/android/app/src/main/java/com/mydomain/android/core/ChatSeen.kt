package com.mydomain.android.core

import android.content.Context
import androidx.compose.runtime.mutableStateMapOf

/**
 * When each chat was last looked at, so the unread counts (device rows, the
 * Messages tile, the top bar's bell) are per device and survive a restart.
 * Incoming messages after a device's mark are unread; a device never opened
 * counts from [base], the first launch with this, so an old history doesn't
 * light up everything at once. In the "md" SharedPreferences, key [PREF]:
 * `base;node=ms;node=ms`.
 */
object ChatSeen {
    private const val PREF = "chat_seen"
    private val seen = mutableStateMapOf<String, Long>()
    private var base = 0L
    private var app: Context? = null

    /** Read the marks, once (from [Core.init]). */
    @Synchronized
    fun load(ctx: Context) {
        if (app != null) return
        val a = ctx.applicationContext
        app = a
        val raw = a.getSharedPreferences("md", Context.MODE_PRIVATE).getString(PREF, null)
        val parts = raw?.split(";").orEmpty()
        base = parts.firstOrNull()?.toLongOrNull() ?: System.currentTimeMillis()
        parts.drop(1).forEach {
            val i = it.lastIndexOf('=')
            val ms = it.substring(i + 1).toLongOrNull()
            if (i > 0 && ms != null) seen[it.substring(0, i)] = ms
        }
        if (raw == null) save()
    }

    /** When [node]'s chat was last looked at. */
    fun at(node: String): Long = seen[node] ?: base

    /** Everything from [node] so far is read (main thread). */
    fun mark(node: String) {
        if (node.isEmpty()) return
        seen[node] = System.currentTimeMillis()
        save()
    }

    private fun save() {
        val a = app ?: return
        val body = (listOf(base.toString()) + seen.map { "${it.key}=${it.value}" }).joinToString(";")
        a.getSharedPreferences("md", Context.MODE_PRIVATE).edit().putString(PREF, body).apply()
    }
}
