package com.mydomain.android

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.Person
import com.mydomain.android.core.Core
import com.mydomain.android.core.NotificationIds

/**
 * A chat message from another device, as a notification: one per device,
 * its latest few messages in a conversation layout, on its own "Messages"
 * channel (turned off or made quiet in the system settings).
 *
 * Not while that chat is on screen. Tapping it opens the chat
 * ([EXTRA_OPEN_CHAT], [MainActivity]); opening the chat any other way
 * clears it too ([seen]).
 */
object ChatNotifs {
    const val CHANNEL = "chat"
    const val EXTRA_OPEN_CHAT = "open_chat"

    /** Messages kept per conversation notice. */
    private const val KEEP = 6

    /** The messages shown now, per device (memory only). */
    private val shown = HashMap<String, ArrayDeque<Pair<String, Long>>>()

    fun createChannel(ctx: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val ch = NotificationChannel(CHANNEL, ctx.getString(R.string.channel_chat), NotificationManager.IMPORTANCE_HIGH)
        runCatching { ctx.getSystemService(NotificationManager::class.java)?.createNotificationChannel(ch) }
    }

    private fun idOf(node: String) = NotificationIds.of(NotificationIds.Family.CHAT, node)

    /** A message [text] from [node] arrived (requires POST_NOTIFICATIONS on
     *  API 33+; a no-op without). */
    fun received(ctx: Context, node: String, text: String) {
        if (node.isEmpty() || text.isBlank()) return
        if (Core.visible && Core.chatOnScreen == node) return
        val app = ctx.applicationContext
        val nm = app.getSystemService(NotificationManager::class.java)
        // Swiped away (or tapped): its messages were seen; start again.
        val stillShown = runCatching { nm?.activeNotifications?.any { it.id == idOf(node) } == true }.getOrDefault(true)
        val lines = synchronized(shown) {
            if (!stillShown) shown.remove(node)
            val q = shown.getOrPut(node) { ArrayDeque() }
            // A glance, not the whole text: cut a long message.
            q.addLast((if (text.length > 300) text.take(300) + "…" else text) to System.currentTimeMillis())
            while (q.size > KEEP) q.removeFirst()
            q.toList()
        }
        val name = Core.peerName(node)
        val them = Person.Builder().setName(name).setKey(node).build()
        val me = Person.Builder().setName(app.getString(R.string.chat_you)).build()
        val style = NotificationCompat.MessagingStyle(me)
        lines.forEach { (t, at) -> style.addMessage(t, at, them) }
        val id = idOf(node)
        val open = PendingIntent.getActivity(
            app, id,
            Intent(app, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra(EXTRA_OPEN_CHAT, node),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val n = NotificationCompat.Builder(app, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle(name)
            .setContentText(if (text.length > 300) text.take(300) + "…" else text)
            .setStyle(style)
            // On the lock screen only that a message came, not what it says.
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(
                NotificationCompat.Builder(app, CHANNEL)
                    .setSmallIcon(android.R.drawable.stat_notify_chat)
                    .setContentTitle(name)
                    .setContentText(app.getString(R.string.chat_title))
                    .build(),
            )
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(open)
            .build()
        runCatching { nm?.notify(id, n) }
    }

    /** The chat with [node] is on screen: its notice goes. */
    fun seen(ctx: Context, node: String) {
        synchronized(shown) { shown.remove(node) }
        runCatching { ctx.applicationContext.getSystemService(NotificationManager::class.java)?.cancel(idOf(node)) }
    }
}
