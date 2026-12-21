package com.mydomain.android

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log

/**
 * Locked or not follows the phone: a fresh status goes out whenever it is
 * locked or unlocked (the core sends it on to the computers looking at this
 * phone), so a computer always shows the current `locked` without asking.
 *
 * Unlocking is a broadcast (USER_PRESENT). Locking isn't: the screen goes
 * off, and Android locks it then or after its "lock after" delay. So on
 * screen off it's checked then, a second later (the power button locks at
 * once) and just after that delay. (The keyguard listener Android has for
 * this is for system apps only.)
 */
object LockWatch {
    private const val TAG = "mydomain_lock"
    private var receiver: BroadcastReceiver? = null
    @Volatile private var last: Boolean? = null
    private val main = Handler(Looper.getMainLooper())
    private var later: List<Runnable> = emptyList()

    fun start(ctx: Context) {
        val c = ctx.applicationContext
        val r = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                push(context)
                if (intent.action == Intent.ACTION_SCREEN_OFF) checkAfterOff(context.applicationContext) else cancelLater()
            }
        }
        receiver = r
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        // Screen on/off are sent only to receivers registered at run time.
        runCatching { c.registerReceiver(r, filter) }.onFailure { Log.w(TAG, "can't watch the lock", it) }
        last = PhoneUnlock.locked(c)
    }

    /** The lock comes after the screen went off: look again then. */
    private fun checkAfterOff(app: Context) {
        cancelLater()
        val delays = listOfNotNull(1_000L, lockAfterMs(app)?.let { it + 1_000L }).distinct()
        later = delays.map { d -> Runnable { push(app) }.also { main.postDelayed(it, d) } }
    }

    private fun cancelLater() {
        later.forEach { main.removeCallbacks(it) }
        later = emptyList()
    }

    /** Android's "lock after the screen goes off" delay (ms), when readable
     *  and under half an hour. */
    private fun lockAfterMs(ctx: Context): Long? =
        runCatching { Settings.Secure.getLong(ctx.contentResolver, "lock_screen_lock_after_timeout") }
            .getOrNull()
            ?.takeIf { it in 0..30 * 60_000L }

    fun stop(ctx: Context) {
        cancelLater()
        receiver?.let { runCatching { ctx.applicationContext.unregisterReceiver(it) } }
        receiver = null
    }

    /** A status goes out only when locked-or-not changed. */
    fun push(ctx: Context) {
        val now = PhoneUnlock.locked(ctx)
        if (last != now) {
            last = now
            Log.i(TAG, if (now) "locked" else "unlocked")
            Controls.onChange()
        }
    }
}
