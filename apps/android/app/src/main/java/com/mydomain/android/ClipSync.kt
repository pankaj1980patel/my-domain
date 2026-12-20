package com.mydomain.android

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import com.mydomain.android.core.Core
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Clipboard auto-sync for copies made on this phone.
 *
 * Since Android 10 an app in the background isn't told about a copy and
 * can't read the clipboard, so [NetService]'s listener only hears copies
 * made while my-domain is on screen. This fills the gap two ways:
 *  - whenever my-domain gets focus (opened, or [ClipReadActivity]), the
 *    clipboard is read and sent if it's new ([offer]);
 *  - with Shizuku, [ClipLogWatch] notices every copy and opens
 *    [ClipReadActivity] for a moment to read it.
 */
object ClipSync {
    /** Set by [NetService] while it runs: handles a clip read on this phone
     *  ([fromChange] false: read on focus, sent only if it's new). Main thread. */
    @Volatile var onLocal: ((clip: ClipData, fromChange: Boolean) -> Unit)? = null

    /** When this app last put something on the clipboard (from a device):
     *  the copy Android then reports isn't one made here. */
    @Volatile var lastWriteAt = 0L

    /** Read the clipboard and send it if it's new. Only works while one of
     *  this app's windows has focus (Android's rule); main thread. */
    fun offer(ctx: Context) {
        if (!Core.clipSync) return
        val clip = runCatching { ctx.getSystemService(ClipboardManager::class.java)?.primaryClip }.getOrNull() ?: return
        onLocal?.invoke(clip, false)
    }
}

/** Opened for a moment (invisible) to read the clipboard once it has focus,
 *  then closes. Started by [ClipLogWatch] through Shizuku (`am start`, so
 *  Android's limit on background apps opening screens doesn't apply);
 *  exported for that reason. It only ever sends the clipboard to your own
 *  devices, and only when clipboard sync is on. */
class ClipReadActivity : Activity() {
    private var done = false

    companion object {
        const val EXTRA_NONCE = "nonce"
        private const val PREF_NONCE = "clip_read_nonce"
        private const val MIN_GAP_MS = 400L
        @Volatile private var lastAt = 0L

        /** This install's secret: only apps that can read our private prefs
         *  (us, and Shizuku commands we build) know it. Created on first use. */
        @Synchronized
        fun nonce(ctx: Context): String {
            val p = ctx.applicationContext.getSharedPreferences("md", Context.MODE_PRIVATE)
            p.getString(PREF_NONCE, null)?.let { return it }
            val b = ByteArray(16).also { java.security.SecureRandom().nextBytes(it) }
            val n = b.joinToString("") { "%02x".format(it) }
            p.edit().putString(PREF_NONCE, n).apply()
            return n
        }

        /** Right nonce (constant-time) and not faster than [MIN_GAP_MS]. */
        @Synchronized
        fun allowed(ctx: Context, given: String?, now: Long = SystemClock.elapsedRealtime()): Boolean {
            if (given == null || !java.security.MessageDigest.isEqual(given.toByteArray(), nonce(ctx).toByteArray())) return false
            if (now - lastAt < MIN_GAP_MS) return false
            lastAt = now
            return true
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        overridePendingTransition(0, 0)
        if (!Core.clipSync || !allowed(this, intent?.getStringExtra(EXTRA_NONCE))) close()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus || done) return
        ClipSync.offer(this)
        close()
    }

    private fun close() {
        done = true
        finish()
        overridePendingTransition(0, 0)
    }
}

/**
 * Notices copies made in other apps, with Shizuku: Android logs "Denying
 * clipboard access to <this app>" each time the clipboard changes while
 * we're in the background (it won't tell us, and says so). Shizuku can
 * read the log and start [ClipReadActivity], neither of which an app may
 * do on its own. The same approach KDE Connect takes.
 *
 * Runs while clipboard sync is on and Shizuku is ready (Android 10+);
 * [update] is called when either may have changed.
 */
object ClipLogWatch {
    private const val TAG = "mydomain_cliplog"
    /** Copies closer together than this are read once. */
    private const val DEBOUNCE_MS = 600L
    /** A copy reported this soon after we wrote the clipboard is ours. */
    private const val OWN_WRITE_MS = 1_500L

    @Volatile private var process: Process? = null
    @Volatile private var thread: Thread? = null

    /** Running now. */
    val running get() = thread?.isAlive == true

    /** Start or stop to match clipboard sync and Shizuku. Any thread. */
    @Synchronized
    fun update() {
        val want = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && Core.clipSync && Privileged.ready()
        if (want == running) return
        if (!want) {
            process?.destroy()
            process = null
            return
        }
        thread = Thread({ watch() }, "clip-log").apply { isDaemon = true; start() }
    }

    private fun watch() {
        val pkg = Core.app.packageName
        val needle = "Denying clipboard access to $pkg"
        // Only lines from now on (-T takes a "MM-dd HH:mm:ss.SSS" time).
        val since = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
        val p = Privileged.spawn("logcat", "-v", "brief", "-T", since, "-s", "ClipboardService:*") ?: return
        process = p
        Log.i(TAG, "watching")
        var last = 0L
        runCatching {
            p.inputStream.bufferedReader().useLines { lines ->
                for (line in lines) {
                    if (!line.contains(needle)) continue
                    val now = SystemClock.elapsedRealtime()
                    if (now - last < DEBOUNCE_MS || now - ClipSync.lastWriteAt < OWN_WRITE_MS) continue
                    last = now
                    if (!Core.clipSync) break
                    Privileged.run("am", "start", "-n", "$pkg/${ClipReadActivity::class.java.name}",
                        "--es", ClipReadActivity.EXTRA_NONCE, ClipReadActivity.nonce(Core.app))
                }
            }
        }.onFailure { Log.w(TAG, "stopped: $it") }
        p.destroy()
        if (process === p) process = null
        Log.i(TAG, "stopped")
    }
}
