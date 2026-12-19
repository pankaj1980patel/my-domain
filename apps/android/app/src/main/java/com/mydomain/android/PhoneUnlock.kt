package com.mydomain.android

import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.util.Log
import com.mydomain.android.core.Core

/**
 * Unlock this phone from a computer: you type its PIN, draw its pattern or
 * type its password on the computer, it comes here once over the encrypted
 * link (as `secret`, which the event logs hide: core/Redact.kt), and the
 * phone helper enters it on the lock screen. Nothing is stored, and it's
 * tried once (a wrong one counts like a wrong one typed here; it never
 * retries, so it can't lock you out).
 *
 * Only for a computer you allowed to see this screen and to control it
 * (its page here: "Let … control this screen"), with the helper on.
 */
object PhoneUnlock {
    /** logcat and the debug lab file (vivo mutes a chatty app's logcat). */
    private fun note(line: String) { Log.i(TAG, line); com.mydomain.android.core.Core.labLog("unlock: $line") }

    private const val TAG = "mydomain_unlock"

    /** Locked behind a PIN, pattern or password. */
    fun locked(ctx: Context): Boolean {
        val km = ctx.getSystemService(KeyguardManager::class.java) ?: return false
        return km.isKeyguardLocked && km.isKeyguardSecure
    }

    /** [kind]: "pin", "pattern" (dots 1-9, row by row, comma-separated) or
     *  "password". False: not allowed, not locked, or nothing to enter. */
    fun run(ctx: Context, from: String, kind: String, secret: String): Boolean {
        val helper = PhoneHelper.instance
        if (helper == null) return false.also { note("no helper") }
        if (from.isEmpty() || !PeerPerms.screenAllowed(from) || !ScreenShare.controlAlways(ctx, from)) {
            note("refused: ${Core.peerName(from)} may not control this screen")
            return false
        }
        if (kind !in setOf("pin", "pattern", "password") || secret.isEmpty() || secret.length > 64) return false
        if (!locked(ctx)) return true.also { note("not locked") }
        val dots = if (kind == "pattern") parsePattern(secret) ?: return false else emptyList()
        note("unlock asked by ${Core.peerName(from)} ($kind)")
        // Wake the screen fully (some phones, vivo for one, stop at the
        // always-on display otherwise) and bring up the unlock screen.
        wake(ctx.applicationContext)
        helper.enterUnlock(kind, secret, dots) { ok ->
            note(if (ok) "unlocked" else "still locked")
            Controls.onChange()
        }
        return true
    }

    /** Debug builds, from adb: wake and open the unlock screen like an
     *  unlock does, and log what the helper sees each step; enters
     *  nothing. `adb shell am broadcast -a com.mydomain.android.UNLOCK_PROBE -p com.mydomain.android` */
    fun probe(ctx: Context) {
        if (!BuildConfig.DEBUG) return
        val helper = PhoneHelper.instance ?: return Unit.also { note("probe: no helper") }
        note("probe: locked=${locked(ctx)}")
        wake(ctx.applicationContext)
        helper.enterUnlock("probe", "", emptyList()) { ok -> note("probe: done unlocked=$ok") }
    }

    private fun wake(app: Context) {
        runCatching {
            val pm = app.getSystemService(android.os.PowerManager::class.java)
            @Suppress("DEPRECATION")
            pm?.newWakeLock(
                android.os.PowerManager.SCREEN_BRIGHT_WAKE_LOCK or android.os.PowerManager.ACQUIRE_CAUSES_WAKEUP or
                    android.os.PowerManager.ON_AFTER_RELEASE,
                "mydomain:unlock",
            )?.acquire(10_000)
        }.onFailure { note("wake: $it") }
        runCatching {
            app.startActivity(Intent(app, UnlockActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }.onFailure { note("can't wake: $it") }
    }

    /** "1,2,5,8" → [1, 2, 5, 8]: 2 to 9 distinct dots, 1-9. */
    internal fun parsePattern(s: String): List<Int>? {
        val dots = s.split(',').map { it.trim().toIntOrNull() ?: return null }
        if (dots.size < 2 || dots.size > 9 || dots.any { it !in 1..9 } || dots.toSet().size != dots.size) return null
        return dots
    }
}

/** Wakes the screen over the lock screen and asks Android for its unlock
 *  screen (the bouncer); finishes as soon as that's up or done. */
class UnlockActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        }
        val km = getSystemService(KeyguardManager::class.java)
        if (km == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return finish()
        km.requestDismissKeyguard(this, object : KeyguardManager.KeyguardDismissCallback() {
            override fun onDismissSucceeded() = finish()
            override fun onDismissCancelled() = finish()
            override fun onDismissError() = finish()
        })
    }
}
