package com.mydomain.android

import android.content.Context
import android.media.AudioManager
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import com.mydomain.android.core.TvRemotePlan
import java.util.concurrent.Executors

/**
 * A phone as this TV's remote: the keys another of your devices sends (the
 * `key` action, [Controls.run]; the same action computers use for Back and
 * Home on a phone) played here. Only known devices of your account can send
 * an action (the core drops the rest), and only a TV plays these keys.
 *
 * How a key is played is [TvRemotePlan.route]: Shizuku's `input keyevent`
 * first (the real key, any key; ADR-0006, [Privileged]), then the
 * Accessibility helper's global actions (Back, Home, and the D-pad from
 * Android 13), then the audio manager for volume and media keys. Shell
 * presses run one at a time on their own thread, in the order they came.
 */
object TvRemote {
    private const val TAG = "mydomain_tvremote"
    private const val MAX_TEXT = 500
    private val shell = Executors.newSingleThreadExecutor { r -> Thread(r, "tv-remote").apply { isDaemon = true } }

    /** Play [key] (a [TvRemotePlan.KEYS] name); false if it can't be played
     *  with what this TV has now. [fromName]: who asked (for Secure mode's
     *  "turn the helper on" notice). */
    fun press(ctx: Context, key: String, fromName: String, long: Boolean = false): Boolean {
        val code = TvRemotePlan.keyCode(key) ?: return false
        val helper = PhoneHelper.instance
        // Delete and Enter work through the helper too.
        if (helper != null && (key == "del" || key == "enter") && !Privileged.ready()) {
            shell.execute { helper.editKey(if (key == "del") "backspace" else "enter") }
            return true
        }
        return when (TvRemotePlan.route(key, Privileged.ready(), helper != null, Build.VERSION.SDK_INT)) {
            TvRemotePlan.Route.SHELL -> {
                // A held key (OK's item menu, Power's menu) is `--longpress`.
                shell.execute {
                    if (long) Privileged.run("input", "keyevent", "--longpress", code.toString())
                    else Privileged.run("input", "keyevent", code.toString())
                }
                true
            }
            TvRemotePlan.Route.HELPER -> helper?.press(key) == true
            TvRemotePlan.Route.AUDIO -> audio(ctx, key, code)
            TvRemotePlan.Route.NONE -> {
                // Secure mode turned the helper off on purpose: say so.
                SecureMode.blocked(ctx, fromName)
                Log.w(TAG, "$key: no Shizuku and no helper")
                false
            }
        }
    }

    /** Type [text] into whatever box has focus on this TV (the remote's
     *  keyboard): `input text` through Shizuku for plain ASCII (all it
     *  takes), else the Accessibility helper, else what ASCII there is. */
    fun type(ctx: Context, text: String, fromName: String): Boolean {
        val words = text.take(MAX_TEXT)
        if (words.isEmpty()) return false
        val shizuku = Privileged.ready()
        val ascii = words.all { it.code in 0x20..0x7E }
        val helper = PhoneHelper.instance
        if (helper != null && !(shizuku && ascii)) {
            shell.execute { helper.typeText(words) }
            return true
        }
        if (!shizuku) {
            SecureMode.blocked(ctx, fromName)
            Log.w(TAG, "text: no Shizuku and no helper")
            return false
        }
        val arg = TvRemotePlan.inputText(words) ?: return false
        shell.execute { Privileged.run("input", "text", arg) }
        return true
    }

    /** Volume, mute and media keys with nothing privileged. */
    private fun audio(ctx: Context, key: String, code: Int): Boolean {
        val am = ctx.getSystemService(AudioManager::class.java) ?: return false
        return when (key) {
            "volume_up" -> { am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI); true }
            "volume_down" -> { am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI); true }
            "mute" -> { am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_TOGGLE_MUTE, AudioManager.FLAG_SHOW_UI); true }
            else -> {
                val t = SystemClock.uptimeMillis()
                am.dispatchMediaKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_DOWN, code, 0))
                am.dispatchMediaKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_UP, code, 0))
                true
            }
        }
    }
}
