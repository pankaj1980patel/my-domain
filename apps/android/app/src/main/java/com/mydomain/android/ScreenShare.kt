package com.mydomain.android

import com.mydomain.android.core.NotificationIds
import android.app.Activity
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.util.Log
import android.view.WindowManager
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.app.NotificationCompat
import com.mydomain.android.core.AppScope
import com.mydomain.android.core.Core
import com.mydomain.android.core.ScreenCaps
import com.mydomain.android.ui.tv.FormFactor
import com.mydomain.android.core.ffi
import com.mydomain.android.core.ScreenTouch
import org.json.JSONArray
import java.io.ByteArrayOutputStream
import com.mydomain.android.core.ResourceBook
import com.mydomain.android.core.ResourceLedger

/**
 * Your computers see this phone's screen (mdcore `features::screen`, the
 * other way round from the touchpad's screen view). Two ways in:
 *
 *  - a computer asks to watch: the phone asks you (a prompt on screen, else
 *    a notification), then Android's own "start recording or casting?"
 *    prompt, every time;
 *  - you tap "Share this screen with …" on a computer's page here: Android's
 *    prompt, then the phone offers it to that computer (`screen_offer`),
 *    which starts watching.
 *
 * A computer may watch only if allowed for it (mdcore `features::perms`,
 * "screen"): always (the switch on its page), or once (sharing from its
 * page, or "Allow once" when it asks: [PeerPerms]). Android's prompt comes
 * every time all the same.
 *
 * Nothing is captured without Android's prompt answered yes. While it
 * shares, a notification says with whom, with Stop and "Allow control"
 * (off at each start: view only). It stops on Stop, when the computers stop
 * watching or their link goes (the watch runs out), and when the screen goes
 * off or locks: the lock screen is never sent. Snapshots are small JPEGs
 * about twice a second, sent only to the computers you shared with (never
 * kept on the phone).
 *
 * With "Allow control" on and the Accessibility helper on, taps, swipes and
 * drags on the computer's picture are played here ([onInput],
 * [PhoneHelper.touch], [ScreenDrag]).
 */
object ScreenShare {
    private const val TAG = "mydomain_screen"
    private const val CH = "screen_share"
    const val NOTE_ASK = NotificationIds.SCREEN_SHARE_ASK
    const val NOTE_SHARING = NotificationIds.SCREEN_SHARING

    /** Computers this screen is shared with now (empty: not sharing). For
     *  the device screen; the service keeps the real list. */
    var sharingWith by mutableStateOf<Set<String>>(emptySet())
        private set
    /** They may tap and swipe here (the notification's "Allow control"). */
    var control by mutableStateOf(false)
        private set

    private val main = Handler(Looper.getMainLooper())

    internal fun published(viewers: Set<String>, allowControl: Boolean) {
        main.post {
            sharingWith = viewers
            control = allowControl
        }
        Controls.onChange()
    }

    /** Whose question is up (a notification), if any. */
    @Volatile private var askedBy: String? = null

    /** A computer started ([on]) or stopped watching this screen. */
    fun onWatch(ctx: Context, from: String, on: Boolean) {
        if (!on) {
            // It stopped watching: the question goes too, so a late yes does nothing.
            if (askedBy == from) {
                askedBy = null
                runCatching { ctx.getSystemService(NotificationManager::class.java)?.cancel(NOTE_ASK) }
            }
            ScreenConsentActivity.dismiss(from)
            ScreenShareService.current?.viewerLeft(from)
            return
        }
        val svc = ScreenShareService.current
        if (svc != null && svc.isViewer(from)) return
        Log.i(TAG, "asked to share the screen (app on screen: ${Core.visible}, sharing: ${svc != null})")
        val app = ctx.applicationContext
        channel(app)
        askedBy = from
        // A TV: no "Start now" press needed (the owner already allowed this
        // device to watch). Android skips its prompt for an app allowed
        // PROJECT_MEDIA, which Shizuku can grant.
        val tv = com.mydomain.android.ui.tv.FormFactor.isTv(app)
        if (svc == null && tv) skipPrompt(app)
        val ask = Intent(app, ScreenConsentActivity::class.java)
            // Its own task each time (taskAffinity ""): an old one still open
            // would otherwise come forward instead, with its old request.
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
            .putExtra(ScreenConsentActivity.EXTRA_NODE, from)
        // Already sharing with another computer: ask by notification only
        // (never pop a screen over what you're showing).
        // On screen, or a TV allowed to draw over other apps (skipPrompt):
        // open it now; otherwise a notification asks.
        // The phone helper on (Android lets an Accessibility service's app
        // open screens) and the phone unlocked: open it, and the helper
        // answers it when you allowed that (autoStart).
        val unlocked = app.getSystemService(android.app.KeyguardManager::class.java)?.isKeyguardLocked != true
        // Allowed to capture without Android's prompt (PROJECT_MEDIA, set
        // over adb or Shizuku): no prompt to answer, so also while locked
        // (the phone wakes; you unlock it from the computer yourself).
        val noPrompt = captureAllowed(app) && PhoneHelper.instance != null
        val canOpen = Core.visible || (tv && android.provider.Settings.canDrawOverlays(app)) ||
            (unlocked && autoStart(app)) || noPrompt
        if (svc == null && canOpen && runCatching { app.startActivity(ask) }.onFailure { Log.w(TAG, "can't open the prompt: $it") }.isSuccess) return
        // A TV never shows the notification: say so on screen.
        if (tv) PeerPerms.tvHint(app, from)
        val pi = PendingIntent.getActivity(app, NOTE_ASK, ask, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val title = if (svc == null) R.string.screen_ask_title else R.string.screen_also_ask_title
        val n = NotificationCompat.Builder(app, CH)
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle(app.getString(title, Core.peerName(from)))
            .setContentText(app.getString(if (svc == null) R.string.screen_ask_body else R.string.screen_also_ask_body))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()
        runCatching { app.getSystemService(NotificationManager::class.java)?.notify(NOTE_ASK, n) }
            .onFailure { Log.w(TAG, "can't ask: $it") }
    }

    /** Android lets this app capture the screen without its "share"
     *  prompt (the PROJECT_MEDIA app-op allowed: adb or Shizuku). */
    fun captureAllowed(ctx: Context): Boolean = runCatching {
        val ops = ctx.getSystemService(android.app.AppOpsManager::class.java)
        val uid = android.os.Process.myUid()
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ops.unsafeCheckOpNoThrow("android:project_media", uid, ctx.packageName)
        } else {
            @Suppress("DEPRECATION")
            ops.checkOpNoThrow("android:project_media", uid, ctx.packageName)
        }
        mode == android.app.AppOpsManager.MODE_ALLOWED
    }.getOrDefault(false)

    private const val PREF_CONTROL_ALWAYS = "screen_control_always"

    /** Computers you let control this screen: they get control as soon as
     *  they watch, without "Allow control" each time. */
    fun controlAlways(ctx: Context, node: String): Boolean =
        node in ctx.getSharedPreferences("md", Context.MODE_PRIVATE).getStringSet(PREF_CONTROL_ALWAYS, emptySet()).orEmpty()

    fun setControlAlways(ctx: Context, node: String, on: Boolean) {
        val p = ctx.getSharedPreferences("md", Context.MODE_PRIVATE)
        val now = p.getStringSet(PREF_CONTROL_ALWAYS, emptySet()).orEmpty().toMutableSet()
        if (if (on) now.add(node) else now.remove(node)) p.edit().putStringSet(PREF_CONTROL_ALWAYS, now).apply()
    }

    private const val PREF_AUTO_START = "screen_auto_start"

    /** A computer allowed to see this screen asks: the phone helper presses
     *  Android's "share" prompt for you (on by default; Settings → phone
     *  helper). Needs the helper running. */
    fun autoStart(ctx: Context): Boolean =
        PhoneHelper.instance != null && autoStartWanted(ctx)

    fun autoStartWanted(ctx: Context): Boolean =
        ctx.getSharedPreferences("md", Context.MODE_PRIVATE).getBoolean(PREF_AUTO_START, true)

    fun setAutoStart(ctx: Context, on: Boolean) =
        ctx.getSharedPreferences("md", Context.MODE_PRIVATE).edit().putBoolean(PREF_AUTO_START, on).apply()

    /** You chose to share this screen with computer [node] (from its page;
     *  [ctx] is the activity): Android's prompt, then the offer. */
    fun share(ctx: Context, node: String) {
        // Your choice: this computer may see it this time (or always, if
        // its page says so).
        PeerPerms.allowForSharing(node)
        val svc = ScreenShareService.current
        if (svc != null) {
            svc.addViewer(node, offer = true)
            return
        }
        ctx.startActivity(
            Intent(ctx, ScreenConsentActivity::class.java)
                .putExtra(ScreenConsentActivity.EXTRA_NODE, node)
                .putExtra(ScreenConsentActivity.EXTRA_OFFER, true),
        )
    }

    /** Stop sharing with [node] (the last one: stop sharing). */
    fun stopWith(node: String) {
        ScreenShareService.current?.viewerLeft(node, tell = true)
    }

    /** Allow or forbid taps and swipes from the computers it shares with. */
    fun allowControl(on: Boolean) {
        ScreenShareService.current?.setControl(on)
    }

    /** Input events from computer [from] (core `input`): taps and swipes on
     *  its picture of this screen. Played only while this screen is shared
     *  with it, with "Allow control" on and the helper on. */
    fun onInput(ctx: Context, from: String, events: JSONArray?) {
        val svc = ScreenShareService.current ?: return
        if (events == null || !svc.isViewer(from)) return
        // Secure mode: say so here (once a while), with a way to turn it off.
        val helper = PhoneHelper.instance
        if (!canTouch()) {
            SecureMode.blocked(ctx, Core.peerName(from))
            return
        }
        // Allowed for this computer, not just for one watching with it.
        if (!svc.controls(from)) return
        val real = realSize(ctx)
        val (fw, fh) = svc.frameSize
        for (i in 0 until events.length()) {
            val e = events.optJSONObject(i) ?: continue
            val kind = e.optString("kind")
            // The computer's keyboard: typed text and a few keys, into
            // whatever has focus here.
            if (kind == "text" || kind == "key") {
                if (!typeOn(helper, kind, e)) Log.w(TAG, "$kind not played")
                continue
            }
            // A drag: the spot, and the finger going down and up there.
            if (kind == "point") {
                val at = ScreenTouch.toScreen(e.optInt("x"), e.optInt("y"), fw, fh, real.first, real.second) ?: continue
                ScreenDrag.point(from, at.first, at.second)
                continue
            }
            if (kind == "button") {
                if (e.optString("button") == "left") ScreenDrag.button(from, e.optBoolean("down"))
                continue
            }
            if (kind != "tap" && kind != "swipe") continue
            val from0 = ScreenTouch.toScreen(e.optInt("x"), e.optInt("y"), fw, fh, real.first, real.second) ?: continue
            val to = if (kind == "swipe") {
                ScreenTouch.toScreen(e.optInt("x2"), e.optInt("y2"), fw, fh, real.first, real.second) ?: continue
            } else from0
            val ms = if (kind == "swipe") e.optInt("ms", 300).toLong() else TAP_MS
            val played = if (helper != null) {
                // After any letters still being typed (same queue).
                touchShell.execute {
                    if (!helper.touch(from0.first, from0.second, to.first, to.second, ms)) Log.w(TAG, "$kind not played")
                }
                true
            } else {
                // No helper: Shizuku's `input` plays it (a TV, where the helper is often off).
                val (x, y) = from0
                val (x2, y2) = to
                touchShell.execute {
                    if (kind == "tap") Privileged.run("input", "tap", "$x", "$y")
                    else Privileged.run("input", "swipe", "$x", "$y", "$x2", "$y2", "$ms")
                }
                true
            }
            if (!played) Log.w(TAG, "$kind not played")
        }
    }

    private const val TAP_MS = 50L

    /** Android key codes for the computer's keys (`KeyEvent.KEYCODE_*`). */
    private val KEY_CODES = mapOf(
        "enter" to 66, "backspace" to 67, "esc" to 4,
        "left" to 21, "right" to 22, "up" to 19, "down" to 20,
    )

    /** Play a typed [e] (`text` or `key`): through Shizuku's `input` when it
     *  runs (any app, the real keys), else the Accessibility helper (text
     *  into the focused box; Esc is Back, arrows move about). Everything
     *  goes through [touchShell], one after another, so letters, keys and
     *  the touches between them land in the order they were sent. */
    private fun typeOn(helper: PhoneHelper?, kind: String, e: org.json.JSONObject): Boolean {
        val shizuku = Privileged.ready()
        if (kind == "text") {
            val text = e.optString("text").take(500)
            if (text.isEmpty()) return false
            val ascii = text.all { it.code in 0x20..0x7E }
            when {
                // `input text` takes plain ASCII only (a space as %s).
                shizuku && ascii -> {
                    val arg = text.replace(" ", "%s")
                    touchShell.execute { Privileged.run("input", "text", arg) }
                }
                helper != null -> touchShell.execute { helper.typeText(text) }
                // Shizuku only (a TV with the helper off): the plain letters,
                // the rest can't be typed that way.
                shizuku -> {
                    val arg = text.filter { it.code in 0x20..0x7E }.replace(" ", "%s")
                    if (arg.isEmpty()) return false
                    Log.w(TAG, "text: ${text.length - arg.length} characters left out (no helper)")
                    touchShell.execute { Privileged.run("input", "text", arg) }
                }
                else -> return false
            }
            return true
        }
        val key = e.optString("key")
        val code = KEY_CODES[key] ?: return false
        when {
            shizuku -> touchShell.execute { Privileged.run("input", "keyevent", code.toString()) }
            helper != null -> touchShell.execute { helper.editKey(key) }
            else -> return false
        }
        return true
    }

    /** [from], watching this screen, pressed "Control it". A TV (no
     *  notification shade to flip "Allow control" in; its owner already let
     *  that device watch) allows it at once; a phone asks its owner. */
    fun controlAsked(ctx: Context, from: String): Boolean {
        val svc = ScreenShareService.current ?: return false
        if (from.isEmpty() || !svc.isViewer(from)) return false
        if (!canTouch()) {
            SecureMode.blocked(ctx, Core.peerName(from))
            return false
        }
        if (svc.controls(from)) return true
        if (com.mydomain.android.ui.tv.FormFactor.isTv(ctx)) {
            svc.setControl(true, only = from)
            return true
        }
        val app = ctx.applicationContext
        val allow = PendingIntent.getService(
            app, 2,
            Intent(app, ScreenShareService::class.java)
                .setAction(ScreenShareService.ACTION_CONTROL)
                .putExtra(ScreenShareService.EXTRA_ON, true)
                // For the computer that asked only.
                .putExtra(ScreenConsentActivity.EXTRA_NODE, from),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val n = NotificationCompat.Builder(app, CH)
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle(app.getString(R.string.screen_control_ask_title, Core.peerName(from)))
            .setContentText(app.getString(R.string.screen_control_ask_body))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .addAction(0, app.getString(R.string.screen_allow_control), allow)
            .build()
        askedBy = from
        runCatching { app.getSystemService(NotificationManager::class.java)?.notify(NOTE_ASK, n) }
        return true
    }

    @Volatile private var promptSkipped = false

    /** Allow this app to capture the screen without Android's "Start now"
     *  (the PROJECT_MEDIA app-op, set through Shizuku; once per run). */
    private fun skipPrompt(app: Context) {
        if (promptSkipped || !Privileged.ready()) return
        promptSkipped = Privileged.run("appops", "set", app.packageName, "PROJECT_MEDIA", "allow")
        // Drawing over other apps lets it open the share's start while
        // another app is on the TV (background starts are blocked otherwise).
        if (!android.provider.Settings.canDrawOverlays(app)) {
            Privileged.run("appops", "set", app.packageName, "SYSTEM_ALERT_WINDOW", "allow")
        }
        Log.i(TAG, "capture prompt ${if (promptSkipped) "skipped from now on" else "still asked (appops failed)"}")
    }

    /** Taps and swipes can be played here: the helper, or Shizuku. */
    fun canTouch(): Boolean = PhoneHelper.instance != null || Privileged.ready()

    /** Shizuku's `input` runs one process per touch: in order, off the caller. */
    internal val touchShell = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "screen-touch").apply { isDaemon = true }
    }

    /** The whole screen in pixels, as it's turned now. */
    @Suppress("DEPRECATION")
    fun realSize(ctx: Context): Pair<Int, Int> {
        val m = DisplayMetrics()
        ctx.getSystemService(WindowManager::class.java)?.defaultDisplay?.getRealMetrics(m)
        if (m.widthPixels <= 0) return ctx.resources.displayMetrics.let { it.widthPixels to it.heightPixels }
        return m.widthPixels to m.heightPixels
    }

    fun channel(ctx: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        ctx.getSystemService(NotificationManager::class.java)?.createNotificationChannel(
            NotificationChannel(CH, ctx.getString(R.string.channel_screen), NotificationManager.IMPORTANCE_HIGH),
        )
    }

    /** "Sharing your screen with …", Stop, and Allow control (with the
     *  helper on) or View only. */
    fun sharingNote(ctx: Context, viewers: Set<String>, allowControl: Boolean): Notification {
        val stop = PendingIntent.getService(
            ctx, 0, Intent(ctx, ScreenShareService::class.java).setAction(ScreenShareService.ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val names = viewers.joinToString(", ") { Core.peerName(it) }
        val b = NotificationCompat.Builder(ctx, CH)
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle(
                if (names.isEmpty()) ctx.getString(R.string.screen_sharing_title)
                else ctx.getString(R.string.screen_sharing_with, names),
            )
            .setContentText(ctx.getString(if (allowControl) R.string.screen_sharing_body_control else R.string.screen_sharing_body))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(0, ctx.getString(R.string.screen_stop), stop)
        if (PhoneHelper.instance != null || allowControl) {
            val toggle = PendingIntent.getService(
                ctx, 1,
                Intent(ctx, ScreenShareService::class.java)
                    .setAction(ScreenShareService.ACTION_CONTROL)
                    .putExtra(ScreenShareService.EXTRA_ON, !allowControl),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            b.addAction(0, ctx.getString(if (allowControl) R.string.screen_view_only else R.string.screen_allow_control), toggle)
        }
        return b.build()
    }
}

/** Shows Android's screen-recording prompt; a yes starts the sharing. */
class ScreenConsentActivity : Activity() {
    private var node = ""
    private var offer = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        open.add(this)
        getSystemService(NotificationManager::class.java)?.cancel(ScreenShare.NOTE_ASK)
        node = intent?.getStringExtra(EXTRA_NODE).orEmpty()
        offer = intent?.getBooleanExtra(EXTRA_OFFER, false) == true
        // Already sharing (Android said yes then): you tapped to let this
        // computer see it too.
        ScreenShareService.current?.let { svc ->
            if (node.isNotEmpty()) svc.addViewer(node, offer)
            return finish()
        }
        // One capture at a time: this phone's audio is playing on a
        // computer (a second MediaProjection would end it).
        if (PhoneAudioService.running) {
            android.widget.Toast.makeText(this, getString(R.string.screen_busy_audio), android.widget.Toast.LENGTH_LONG).show()
            return finish()
        }
        val mpm = getSystemService(MediaProjectionManager::class.java) ?: return finish()
        val noPrompt = ScreenShare.captureAllowed(this)
        // No prompt: a computer may ask while the phone is locked. Wake the
        // screen and run over the lock screen (it stays locked: the
        // computer sees the lock screen until you unlock it).
        if (noPrompt && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        }
        @Suppress("DEPRECATION")
        startActivityForResult(mpm.createScreenCaptureIntent(), ASK)
        // A computer asked (not you, here): the helper answers the prompt.
        if (!noPrompt && !offer && node.isNotEmpty() && ScreenShare.autoStart(this)) PhoneHelper.instance?.acceptCapture()
    }

    override fun onDestroy() {
        open.remove(this)
        super.onDestroy()
    }

    @Deprecated("Activity result API; this activity has no other result")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        Log.i("mydomain_screen", "prompt answered: ${if (resultCode == RESULT_OK) "yes" else "no ($resultCode)"}")
        if (requestCode == ASK && resultCode == RESULT_OK && data != null && node.isNotEmpty()) {
            val start = Intent(this, ScreenShareService::class.java)
                .putExtra(ScreenShareService.EXTRA_CODE, resultCode)
                .putExtra(ScreenShareService.EXTRA_DATA, data)
                .putExtra(EXTRA_NODE, node)
                .putExtra(EXTRA_OFFER, offer)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(start) else startService(start)
        }
        finish()
    }

    companion object {
        /** The computer to share with (its node id). */
        const val EXTRA_NODE = "node"
        /** Offer it to that computer once it runs (you started it here). */
        const val EXTRA_OFFER = "offer"
        private const val ASK = 1
        private val open = java.util.concurrent.CopyOnWriteArrayList<ScreenConsentActivity>()

        /** [node] stopped watching: close the question it brought up (not
         *  one you opened yourself, to offer it your screen). */
        fun dismiss(node: String) {
            open.filter { it.node == node && !it.offer }.forEach { a ->
                a.runOnUiThread {
                    // Android's prompt too.
                    a.finishActivity(ASK)
                    a.finish()
                }
            }
        }
    }
}

/** Takes the snapshots and sends them to the computers you shared with. */
class ScreenShareService : Service() {
    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var reader: ImageReader? = null
    /** The picture's pixels, reused (the share's thread only). */
    private var frameBitmap: Bitmap? = null
    /** The last picture sent, and when: a still screen makes no new ones,
     *  and a viewer that hears nothing for a while takes it as stopped. */
    private var lastJpeg: ByteArray? = null
    @Volatile private var lastSentAt = 0L
    /** What the computers watching asked for (`Engine.screenWants`): how
     *  often a picture goes, and its JPEG quality. */
    private var everyMs = EVERY_MS
    private var jpegQuality = QUALITY
    /** The screen as video, while everyone watching plays it (the share's
     *  thread; its frames come on the encoder's own). */
    @Volatile private var video: ScreenVideo? = null
    private var videoBps = 0
    /** This phone's encoder wouldn't start: snapshots only, this share. */
    private var videoFailed = false
    private var wantQuality: String? = null
    private var wantSpeed: String? = null
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var screenOff: BroadcastReceiver? = null
    /** Follows the screen turning (the share's thread). */
    private var turned: DisplayManager.DisplayListener? = null
    /** The computers it's shared with (node ids). */
    private val viewers = java.util.concurrent.CopyOnWriteArraySet<String>()
    /** Until then, nobody watching yet is fine (the computer is starting). */
    private var graceUntil = 0L
    /** When one of [viewers] last watched. */
    private var lastWatched = 0L

    @Volatile
    var controlAllowed = false
        private set
    /** The computers allowed control now (each by its own grant: one
     *  allowed doesn't let the others watching with it in). */
    private val controlFor = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** [node] may tap and swipe now. */
    fun controls(node: String) = controlAllowed && node in controlFor
    /** The picture's size in pixels (taps map from it). */
    @Volatile
    var frameSize = 0 to 0
        private set

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stop()
                return START_NOT_STICKY
            }
            ACTION_CONTROL -> {
                val only = intent.getStringExtra(ScreenConsentActivity.EXTRA_NODE)?.takeIf { it.isNotEmpty() }
                // Allowing from the notification is for this share only (the
                // switch on the phone's screen keeps it); turning it off
                // also forgets an earlier "always".
                val on = intent.getBooleanExtra(EXTRA_ON, false)
                setControl(on, remember = !on, only = only)
                return START_NOT_STICKY
            }
        }
        if (projection != null) {
            // Started again while sharing (Android wants startForeground
            // for every start): keep the one running.
            startForeground(ScreenShare.NOTE_SHARING, ScreenShare.sharingNote(this, viewers.toSet(), controlAllowed))
            return START_NOT_STICKY
        }
        ScreenShare.channel(this)
        val node = intent?.getStringExtra(ScreenConsentActivity.EXTRA_NODE).orEmpty()
        val note = ScreenShare.sharingNote(this, setOfNotNull(node.ifEmpty { null }), false)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(ScreenShare.NOTE_SHARING, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(ScreenShare.NOTE_SHARING, note)
        }
        val code = intent?.getIntExtra(EXTRA_CODE, 0) ?: 0
        @Suppress("DEPRECATION")
        val data = intent?.getParcelableExtra<Intent>(EXTRA_DATA)
        val mpm = getSystemService(MediaProjectionManager::class.java)
        val mp = if (data != null && node.isNotEmpty()) runCatching { mpm?.getMediaProjection(code, data) }.getOrNull() else null
        if (mp == null) {
            stop()
            return START_NOT_STICKY
        }
        start(mp)
        addViewer(node, intent?.getBooleanExtra(ScreenConsentActivity.EXTRA_OFFER, false) == true)
        return START_NOT_STICKY
    }

    private fun start(mp: MediaProjection) {
        projection = mp
        current = this
        ResourceLedger.hold(ResourceBook.Kind.SERVICE, "ScreenShareService")
        controlAllowed = false
        controlFor.clear()
        Log.i(TAG, "sharing: control ${if (controlAllowed) "allowed" else "off"} (tv ${com.mydomain.android.ui.tv.FormFactor.isTv(this)}, shizuku ${Privileged.ready()}, helper ${PhoneHelper.instance != null})")
        graceUntil = System.currentTimeMillis() + START_GRACE_MS
        lastWatched = 0L
        val t = HandlerThread("screen-share").also { it.start() }
        thread = t
        val h = Handler(t.looper)
        handler = h
        mp.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() = stop()
        }, h)
        // Never the lock screen: stop as the screen goes off.
        screenOff = object : BroadcastReceiver() {
            override fun onReceive(c: Context?, i: Intent?) {
                Log.i(TAG, "screen off: stop sharing")
                stop()
            }
        }.also { r -> runCatching { registerReceiver(r, IntentFilter(Intent.ACTION_SCREEN_OFF)) } }
        // The whole screen (status and navigation bars too), its short side
        // scaled to WIDTH: turned sideways, the picture turns too.
        val (w, ht, dpi) = fit()
        frameSize = w to ht
        val r = ImageReader.newInstance(w, ht, PixelFormat.RGBA_8888, 2)
        reader = r
        display = mp.createVirtualDisplay(
            "my-domain screen", w, ht, dpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, r.surface, null, h,
        )
        val dm = getSystemService(DisplayManager::class.java)
        turned = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(id: Int) {}
            override fun onDisplayRemoved(id: Int) {}
            override fun onDisplayChanged(id: Int) {
                if (id == android.view.Display.DEFAULT_DISPLAY) refit()
            }
        }.also { l -> runCatching { dm?.registerDisplayListener(l, h) } }
        h.post(object : Runnable {
            override fun run() {
                if (current !== this@ScreenShareService) return
                // A failure on this thread would take the app down: a
                // picture that can't be made is skipped, the next one tried.
                val began = android.os.SystemClock.uptimeMillis()
                try {
                    reader?.let { tick(it) }
                } catch (e: Throwable) {
                    Log.w(TAG, "screen frame failed: $e")
                }
                // The next picture `everyMs` after this one began, not after it was sent.
                val took = android.os.SystemClock.uptimeMillis() - began
                // Video: the encoder sends the frames itself, so this only
                // looks who watches, and a second apart is enough (a TV has little CPU).
                val every = if (video != null) VIDEO_TICK_MS else everyMs
                if (current === this@ScreenShareService) h.postDelayed(this, (every - took).coerceAtLeast(MIN_GAP_MS))
            }
        })
        // Viewers added before the prompt was answered hear the control state now.
        changed()
    }

    /** The picture's size and density for the screen as it's turned now. */
    private fun fit(): Triple<Int, Int, Int> {
        val (rw, rh) = ScreenShare.realSize(this)
        val short = minOf(rw, rh).coerceAtLeast(1)
        val side = ScreenCaps.shortSide(FormFactor.isTv(this), wantQuality)
        val w = (rw.toLong() * side / short).toInt().coerceAtLeast(1)
        val ht = (rh.toLong() * side / short).toInt().coerceAtLeast(1)
        return Triple(w, ht, resources.displayMetrics.densityDpi * side / short)
    }

    /** The screen turned (or changed size): a picture of the new shape, on
     *  the share's thread (where the pictures are read). */
    private fun refit() {
        if (current !== this) return
        val d = display ?: return
        val (w, ht, dpi) = fit()
        if (frameSize == w to ht) return
        Log.i(TAG, "screen turned: ${w}x$ht")
        val old = reader
        val r = ImageReader.newInstance(w, ht, PixelFormat.RGBA_8888, 2)
        runCatching {
            d.resize(w, ht, dpi)
            d.surface = r.surface
        }.onFailure {
            Log.w(TAG, "can't follow the turn: $it")
            r.close()
            return
        }
        reader = r
        frameSize = w to ht
        lastJpeg = null
        runCatching { old?.close() }
        // Video goes on at the new shape: a new encoder for it.
        video?.let { v ->
            video = null
            videoOn()
            if (video == null) runCatching { d.surface = r.surface }
            v.release()
        }
    }

    fun isViewer(node: String) = node in viewers

    /** Share with [node] too; tell it to watch ([offer]: you chose it here). */
    fun addViewer(node: String, offer: Boolean) {
        if (node.isEmpty()) return
        viewers.add(node)
        graceUntil = maxOf(graceUntil, System.currentTimeMillis() + START_GRACE_MS)
        // You allowed this computer control before: allowed again.
        if (!controls(node) && ScreenShare.controlAlways(this, node)) setControl(true, remember = false, only = node)
        changed()
        if (offer) AppScope.bg("screen offer") { offerTo(node) }
    }

    /** Tell [node] to watch; with no link yet, connect and try again for a
     *  while (the share stops by itself if it never watches). */
    private fun offerTo(node: String) {
        val e = Core.engine() ?: return
        repeat(OFFER_TRIES) { i ->
            if (current !== this || node !in viewers) return
            val sent = runCatching { e.screenOffer(node, true) }.onFailure { Log.w(TAG, "offer: $it") }.isSuccess
            if (sent) return
            if (i == 0) runCatching { e.connect(node) }
            Thread.sleep(OFFER_RETRY_MS)
        }
    }

    /** [node] stopped watching, or you stopped sharing with it ([tell]
     *  it); with nobody left, stop. */
    fun viewerLeft(node: String, tell: Boolean = false) {
        if (!viewers.remove(node)) return
        ScreenDrag.cancel(node)
        if (controlFor.remove(node)) controlAllowed = controlAllowed && controlFor.isNotEmpty()
        if (tell) offerOff(listOf(node))
        if (viewers.isEmpty()) stop() else changed()
    }

    /** [remember]: your choice (the notification), kept for the
     *  computers watching now: next time they get control at once. */
    fun setControl(on: Boolean, remember: Boolean = true, only: String? = null) {
        // [only]: the computer that asked; else all watching now (the
        // switch you see, which names them).
        val nodes = only?.let { listOf(it) } ?: viewers.toList()
        if (remember) nodes.forEach { ScreenShare.setControlAlways(this, it, on) }
        val was = controlAllowed
        if (on) controlFor.addAll(nodes.filter { it in viewers })
        else if (only != null) controlFor.remove(only)
        else controlFor.clear()
        // Taps need the helper; without it there's nothing to allow.
        controlAllowed = controlFor.isNotEmpty() && ScreenShare.canTouch()
        if (!controlAllowed) ScreenDrag.cancel() else only?.takeIf { !on }?.let { ScreenDrag.cancel(it) }
        changed()
        if (was && !controlAllowed) SecureMode.controlEnded(this, wasAllowed = true)
    }

    /** The notification, the device screen and the status follow. */
    private fun changed() {
        if (current !== this) return
        runCatching {
            getSystemService(NotificationManager::class.java)
                ?.notify(ScreenShare.NOTE_SHARING, ScreenShare.sharingNote(this, viewers.toSet(), controlAllowed))
        }
        ScreenShare.published(viewers.toSet(), controlAllowed)
    }

    /** Send the latest picture to the computers shared with, if they
     *  watch; stop when none has for a while, or the phone locked. */
    private fun tick(r: ImageReader) {
        val engine = Core.engine() ?: return stop()
        // Locked: stop, unless sharing without Android's prompt is on (you
        // unlock it from the computer: it sees the lock screen meanwhile).
        // The screen going off (power button) still stops it.
        if (!ScreenShare.captureAllowed(this) && getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true) {
            Log.i(TAG, "locked: stop sharing")
            return stop()
        }
        val now = System.currentTimeMillis()
        val to = viewers.toList()
        // Asked once a tick (each is a call into the core).
        val watchingNow = runCatching { engine.screenWatchers() }.getOrDefault(emptyList()).filter { it in viewers }
        val watching = watchingNow.isNotEmpty()
        if (!watching) {
            r.acquireLatestImage()?.close()
            if (now > graceUntil && now - lastWatched > IDLE_MS) stop()
            return
        }
        lastWatched = now
        runCatching { engine.screenWants() }.getOrNull()?.let { w ->
            wantQuality = w.getOrNull(0)
            wantSpeed = w.getOrNull(1)
            jpegQuality = when (wantQuality) { "low" -> 35; "high" -> 70; else -> QUALITY }
            everyMs = when (wantSpeed) { "slow" -> 500L; "fast" -> 100L; else -> EVERY_MS }
        }
        // Video while every computer watching plays it; snapshots otherwise
        // (an older app, or this phone's encoder won't start).
        val plays = runCatching { engine.screenVideoWatchers() }.getOrDefault(emptyList())
        if (!videoFailed && watchingNow.isNotEmpty() && plays.containsAll(watchingNow)) {
            videoOn()
            if (video != null) {
                r.acquireLatestImage()?.close()
                redrawIfQuiet(RESEND_MS)
                return
            }
        } else if (video != null) {
            videoOff()
        }
        val image = r.acquireLatestImage()
        if (image == null) {
            val again = lastJpeg
            if (again != null && now - lastSentAt >= RESEND_MS) {
                lastSentAt = now
                ffi("screenFrameTo") { engine.screenFrameTo(again, to) }
            }
            return
        }
        val jpeg = try { runCatching {
            val plane = image.planes[0]
            val padded = plane.rowStride / plane.pixelStride
            // One bitmap for every picture (up to ten a second, ~4 MB each), not a new one each time.
            val bmp = frameBitmap?.takeIf { !it.isRecycled && it.width == padded && it.height == image.height }
                ?: Bitmap.createBitmap(padded, image.height, Bitmap.Config.ARGB_8888).also {
                    frameBitmap?.recycle()
                    frameBitmap = it
                }
            bmp.copyPixelsFromBuffer(plane.buffer)
            val cropped = if (padded != image.width) Bitmap.createBitmap(bmp, 0, 0, image.width, image.height) else bmp
            try {
                ByteArrayOutputStream().also { cropped.compress(Bitmap.CompressFormat.JPEG, jpegQuality, it) }.toByteArray()
            } finally {
                if (cropped !== bmp) cropped.recycle()
            }
        }.getOrNull() } finally {
            runCatching { image.close() }
        }
        if (jpeg != null) {
            lastJpeg = jpeg
            lastSentAt = now
            ffi("screenFrameTo") { engine.screenFrameTo(jpeg, to) }
        }
    }

    /** Send the screen as video at the quality and speed asked for:
     *  started (or started again for another frame rate) here. */
    private fun videoOn() {
        val d = display ?: return
        val tierFps = ScreenCaps.fps(FormFactor.isTv(this), ScreenVideo.fpsFor(wantSpeed))
        // A TV's picture size follows the quality asked for.
        val (fw, fh, dpi) = fit()
        val resized = FormFactor.isTv(this) && frameSize != fw to fh
        val bps = ScreenVideo.bitrateFor(wantQuality)
        // What the viewers' links take of that (the core's estimate).
        val rate = Core.engine()?.let { e ->
            runCatching { e.videoRateMax((bps / 1000).toUInt(), tierFps.toUInt()) }.getOrNull()
        }
        val fps = rate?.let { minOf(tierFps, it.fps.toInt()) } ?: tierFps
        video?.let { v ->
            if (v.fps == fps && !resized) {
                if (bps != videoBps) {
                    v.bitrate(bps)
                    videoBps = bps
                }
                rate?.let { v.cap(it.kbps.toInt() * 1000) }
                return
            }
        }
        val (w, ht) = if (resized) fw to fh else frameSize
        val n = ScreenVideo.start(w, ht, bps, fps) { bytes, key -> sendVideo(bytes, key) }
        if (n == null) {
            Log.w(TAG, "no video encoder: snapshots")
            videoFailed = true
            return
        }
        val ok = runCatching {
            // The encoder may want a slightly different size (16s).
            if (resized || n.width != w || n.height != ht) {
                d.resize(n.width, n.height, dpi)
                frameSize = n.width to n.height
            }
            d.surface = n.surface
        }.onFailure { Log.w(TAG, "can't send video: $it") }.isSuccess
        if (!ok) {
            n.release()
            videoFailed = true
            return
        }
        rate?.let { n.cap(it.kbps.toInt() * 1000) }
        video?.release()
        video = n
        videoBps = bps
    }

    /** The viewers' links take [kbps] now (the core's estimate). */
    fun videoRate(kbps: Int) {
        video?.cap(kbps * 1000)
    }

    /** Back to snapshots (someone watching doesn't play video). */
    private fun videoOff() {
        val v = video ?: return
        video = null
        val d = display
        val r = reader
        runCatching {
            if (d != null && r != null) {
                val (w, ht, dpi) = fit()
                if (frameSize != w to ht) {
                    d.resize(w, ht, dpi)
                    frameSize = w to ht
                }
                d.surface = r.surface
            }
        }
        v.release()
        lastJpeg = null
    }

    /** A frame from the encoder (its thread): to those shared with. */
    private fun sendVideo(bytes: ByteArray, key: Boolean) {
        if (current !== this) return
        val engine = Core.engine() ?: return
        val v = video ?: return
        lastSentAt = System.currentTimeMillis()
        ffi("screenVideoTo") {
            engine.screenVideoTo(bytes, viewers.toList(), v.width.toUShort(), v.height.toUShort(), key)
        }
        // The link fell behind and dropped what was queued: only a key frame
        // can start the picture again, so make one now (not at the next ask).
        if (runCatching { engine.screenVideoKeyWanted() }.getOrDefault(false)) v.keyFrame()
    }

    /** A computer watching missed a frame, or is starting: a key frame now. */
    fun keyFrame() {
        video?.keyFrame()
        handler?.post { redrawIfQuiet(KEY_QUIET_MS) }
    }

    /**
     * A still screen: the encoder repeats its last picture only a few times,
     * then makes nothing, not even a key frame asked for, so a viewer takes
     * the share as stopped and one joining sees nothing. Attaching its
     * surface again has the screen drawn anew. The share's thread.
     */
    private fun redrawIfQuiet(quietMs: Long) {
        if (current !== this || System.currentTimeMillis() - lastSentAt < quietMs) return
        val d = display ?: return
        val v = video ?: return
        runCatching {
            d.surface = null
            d.surface = v.surface
        }.onFailure { Log.w(TAG, "can't redraw: $it") }
    }

    /** Tell computers that understand it that the sharing stopped. */
    private fun offerOff(nodes: List<String>) {
        val tell = nodes.filter { Core.deviceStatus[it]?.screenView == true }
        if (tell.isEmpty()) return
        AppScope.bg("screen offer off") {
            val e = Core.engine() ?: return@bg
            tell.forEach { ffi("screenOffer") { e.screenOffer(it, false) } }
        }
    }

    private fun stop() {
        val wasCurrent = current === this
        if (wasCurrent) current = null
        offerOff(viewers.toList())
        viewers.clear()
        if (controlAllowed) SecureMode.controlEnded(this, wasAllowed = true)
        controlAllowed = false
        controlFor.clear()
        ScreenDrag.cancel()
        screenOff?.let { runCatching { unregisterReceiver(it) } }
        screenOff = null
        turned?.let { l -> runCatching { getSystemService(DisplayManager::class.java)?.unregisterDisplayListener(l) } }
        turned = null
        val d = display
        val r = reader
        val p = projection
        val h = handler
        val t = thread
        val v = video
        video = null
        display = null
        reader = null
        projection = null
        handler = null
        thread = null
        // The pictures are read on the share's thread, so the reader is
        // closed there too, after any picture being made: closed from
        // another thread mid-read, it threw on the share's thread and the
        // app crashed. stop() runs on the main thread (Stop, screen off)
        // as well as on the share's thread (locked, nobody watching).
        val release = Runnable {
            runCatching { d?.release() }
            runCatching { v?.release() }
            runCatching { r?.close() }
            runCatching { p?.stop() }
            frameBitmap?.recycle()
            frameBitmap = null
        }
        when {
            h == null -> release.run()
            h.looper.thread === Thread.currentThread() -> release.run()
            !h.post(release) -> release.run() // its thread has already quit
        }
        t?.quitSafely()
        ResourceLedger.release(ResourceBook.Kind.SERVICE, "ScreenShareService")
        if (wasCurrent) ScreenShare.published(emptySet(), false)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        if (projection != null || current === this) stop()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "mydomain_screen"
        const val EXTRA_CODE = "code"
        const val EXTRA_DATA = "data"
        const val EXTRA_ON = "on"
        const val ACTION_STOP = "stop"
        const val ACTION_CONTROL = "control"
        /** JPEG quality at "medium" (35 low, 70 high). */
        private const val QUALITY = 50
        /** A picture this often at "normal" speed (500 ms slow, 100 ms fast). */
        private const val EVERY_MS = 200L
        private const val VIDEO_TICK_MS = 1_000L
        /** At least this long between pictures, however long one took. */
        private const val MIN_GAP_MS = 20L
        /** A still screen's picture again this often (the viewer calls a
         *  share stopped after 6 s without one: PhoneScreenPlan.STALE_MS). */
        private const val RESEND_MS = 2_000L
        /** No video frame for this long: a key frame needs a redraw to go. */
        private const val KEY_QUIET_MS = 500L
        /** Time for a computer to start watching after the share starts
         *  (it hears the offer, or Android's prompt was answered). */
        private const val START_GRACE_MS = 20_000L
        /** Stop this long after the computers stopped watching (a watch
         *  that isn't renewed runs out after 25 s: a lost link ends here). */
        private const val IDLE_MS = 5_000L
        private const val OFFER_TRIES = 8
        private const val OFFER_RETRY_MS = 1_500L

        /** The sharing running now, if any. */
        @Volatile
        var current: ScreenShareService? = null
            private set

        val running: Boolean get() = current != null
    }
}
