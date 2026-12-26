package com.mydomain.android

import android.content.Context
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import com.mydomain.android.core.Core
import com.mydomain.android.core.PermsPlan
import com.mydomain.android.core.TvPlan
import com.mydomain.android.core.TvRemotePlan
import com.mydomain.android.ui.tv.FormFactor
import org.json.JSONArray
import org.json.JSONObject

/**
 * Actions your other devices can run on this phone (core `action` events):
 *
 *   flashlight {on: bool}
 *   volume     {step: 1 | -1}            media volume one notch
 *   media      {key: "play_pause" | "next" | "previous"}
 *   ringer     {mode: "normal" | "vibrate" | "silent"}
 *   launch     {pkg}                     open an app (from the apps list)
 *   dial       {number}                  open the dialer with it (no call)
 *   search     {app, query}              search YouTube / Spotify / the web
 *   keep_awake {minutes}                 keep the screen on (0 = stop)
 *   radio      {what, on}                Wi-Fi, Bluetooth, airplane, data,
 *                                        hotspot (see Radios)
 *   locate     {}                        where the phone is (see PhoneLocation)
 *   wifi       {op, ssid?, password?}    scan, connect, disconnect, reconnect
 *                                        (see WifiNetworks)
 *   key        {key}                     back, home, recents, notifications,
 *                                        quick_settings, lock (needs PhoneHelper)
 *   screen_settings {brightness?, auto_brightness?, timeout_s?, rotate?}
 *                                        brightness 0-100, screen timeout in
 *                                        seconds, auto-rotate (see ScreenSettings)
 *   lost       {on, message?, contact?}  your message over the lock screen, one
 *                                        ring, a "Call owner" button (see LostMode)
 *
 * [actions] lists the ones this phone supports and [state] what they're set
 * to now; both go into the status other devices ask for, so they only show
 * buttons that work. [onChange] is called when the state may have changed.
 */
object Controls {
    private const val TAG = "Controls"
    private var torchOn = false
    private var torchId: String? = null
    var onChange: () -> Unit = {}

    private var hasPhone = false

    /** What a TV never lists ([TvPlan.hiddenActions]); empty on a phone. */
    private var hidden: Set<String> = emptySet()

    fun init(ctx: Context) {
        hidden = if (FormFactor.isTv(ctx)) TvPlan.hiddenActions(FormFactor.hardware(ctx)) else emptySet()
        hasPhone = ctx.packageManager.hasSystemFeature(PackageManager.FEATURE_TELEPHONY)
        loadVolumeFixed(ctx)
        if (!ctx.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_FLASH)) return
        val cm = ctx.getSystemService(CameraManager::class.java) ?: return
        torchId = runCatching {
            cm.cameraIdList.firstOrNull { cm.getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true }
        }.getOrNull()
        if (torchId == null) return
        cm.registerTorchCallback(object : CameraManager.TorchCallback() {
            override fun onTorchModeChanged(cameraId: String, enabled: Boolean) {
                if (cameraId == torchId && enabled != torchOn) {
                    torchOn = enabled
                    onChange()
                }
            }
        }, Handler(Looper.getMainLooper()))
    }

    /** What this device lists as its actions: [allActions] less what a TV
     *  has no use for. */
    fun actions(): JSONArray {
        val all = allActions()
        if (hidden.isEmpty()) return all
        return JSONArray().also { out ->
            for (i in 0 until all.length()) all.getString(i).takeIf { it !in hidden }?.let { out.put(it) }
        }
    }

    private fun allActions(): JSONArray = JSONArray().apply {
        if (torchId != null) put("flashlight")
        if (!volumeFixed) put("volume")
        put("media"); put("ringer"); put("launch"); put("search"); put("screen_control"); put("storage_access")
        // Its paired Bluetooth devices, (dis)connected from a computer.
        put("bt_connect"); put("bt_disconnect")
        if (hasPhone) put("dial")
        put("keep_awake")
        put("radio")
        put("wifi")
        put("locate")
        // Phone keys (they work with the Accessibility helper on; the
        // status says whether it is, so computers can grey them out).
        put("key")
        // A computer may drag on its picture of this screen (ScreenDrag).
        put("pointer")
        // Computers can see this screen (Android asks each time).
        put("screen")
        // Computers can browse its photos and videos (Gallery; the phone
        // answers "allow photo access" until it's allowed).
        put("gallery")
        put("screen_settings")
        put("lost")
        // Unlock it from a computer: you type the PIN, pattern or password
        // there; the helper enters it (PhoneUnlock.kt). Nothing is kept.
        put("unlock")
        // Call a number from here (a computer's Calls tab, when it has no
        // Bluetooth link to this phone).
        if (hasPhone) put("call")
    }

    fun state(ctx: Context): JSONObject {
        val am = ctx.getSystemService(AudioManager::class.java)
        val o = JSONObject()
        Radios.state(ctx, o)
        BtDevices.state(ctx, o)
        WifiNetworks.state(o)
        PhoneLocation.state(ctx, o)
        ScreenSettings.state(ctx, o)
        LostMode.state(ctx, o)
        DndWatch.state(ctx, o)
        // A TV with Shizuku plays keys, taps and swipes without the helper
        // (TvRemote, ScreenShare.canTouch): viewers may offer control.
        // Texts, calls and contacts for computers allowed "phone" (PhoneData).
        o.put("phone_data", hasPhone)
        o.put("helper", PhoneHelper.instance != null || (com.mydomain.android.ui.tv.FormFactor.isTv(ctx) && Privileged.ready()))
        // The helper is off on purpose (Secure mode, so banking apps work):
        // computers say so instead of "turn it on in Accessibility".
        if (SecureMode.isOn(ctx)) o.put("secure_mode", true)
        // It can share its screen from here (screen_offer) and take taps
        // and swipes on it; control is allowed now (the share's own switch).
        o.put("screen_send", true)
        // All of its storage can be browsed (or "storage_access" asks).
        o.put("storage_full", FileActions.fullAccess(ctx))
        o.put("screen_control", ScreenShareService.current?.controlAllowed == true)
        // Locked with a PIN, pattern or password: computers offer Unlock.
        o.put("locked", PhoneUnlock.locked(ctx))
        // Android 17 drops volume changes from an app that isn't on screen
        // unless CONTROL_AUDIO is allowed (adb): computers say so.
        if (audioBlocked(ctx)) o.put("audio_blocked", true)
        // Apps can't change this phone's volume at all: computers hide their
        // volume buttons and say so.
        if (volumeFixed) o.put("volume_fixed", true)
        if (torchId != null) o.put("torch", torchOn)
        DeviceActions.awakeUntil.takeIf { it > System.currentTimeMillis() }?.let { o.put("awake_until", it / 1000) }
        if (am != null) {
            val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
            o.put("volume", am.getStreamVolume(AudioManager.STREAM_MUSIC) * 100 / max)
            o.put("ringer", when (am.ringerMode) {
                AudioManager.RINGER_MODE_SILENT -> "silent"
                AudioManager.RINGER_MODE_VIBRATE -> "vibrate"
                else -> "normal"
            })
        }
        return o
    }

    /** Run action [name]; returns false if it's unknown or couldn't be done. */
    /** This phone silently ignores every app's volume change (seen on vivo
     *  OriginOS 7, where only System UI and the volume keys move it; even
     *  adb's `cmd media_session volume` is ignored). Found out the first
     *  time a change from a computer doesn't take, and kept for this
     *  system build: an update may fix it, so a new build tries again. */
    @Volatile private var volumeFixed = false

    /** Volume steps in a row that changed nothing (not counting ones that
     *  can't show a change, see [run]). */
    private var volumeMisses = 0
    private const val VOLUME_MISSES = 3

    private const val PREFS = "controls"
    private const val PREF_VOLUME_FIXED = "volume_fixed_build"
    private const val PREF_VOLUME_FIXED_AT = "volume_fixed_at"
    /** A mark is tried again after this long (a wrong one doesn't last). */
    private const val VOLUME_FIXED_FOR_MS = 24L * 60 * 60 * 1000

    fun loadVolumeFixed(ctx: Context) {
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val at = prefs.getLong(PREF_VOLUME_FIXED_AT, 0)
        volumeFixed = prefs.getString(PREF_VOLUME_FIXED, null) == Build.FINGERPRINT &&
            System.currentTimeMillis() - at < VOLUME_FIXED_FOR_MS
        volumeMisses = 0
    }

    private fun noteVolumeFixed(ctx: Context) {
        if (volumeFixed) return
        volumeFixed = true
        Log.w(TAG, "volume: this phone ignores apps' volume changes; no longer offered")
        Core.labLog("volume: this phone ignores apps' volume changes; no longer offered")
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(PREF_VOLUME_FIXED, Build.FINGERPRINT).putLong(PREF_VOLUME_FIXED_AT, System.currentTimeMillis()).apply()
        onChange()
    }

    /** Android 17+: volume changes from this app are silently ignored
     *  while it isn't on screen, unless the CONTROL_AUDIO app ops are
     *  allowed (`appops set com.mydomain.android CONTROL_AUDIO allow`). */
    fun audioBlocked(ctx: Context): Boolean {
        if (Core.visible) return false
        val ops = ctx.getSystemService(android.app.AppOpsManager::class.java) ?: return false
        return listOf("android:control_audio", "android:control_audio_partial").any { op ->
            runCatching {
                @Suppress("DEPRECATION")
                val mode = if (Build.VERSION.SDK_INT >= 29) ops.unsafeCheckOpNoThrow(op, ctx.applicationInfo.uid, ctx.packageName)
                    else ops.checkOpNoThrow(op, ctx.applicationInfo.uid, ctx.packageName)
                mode != android.app.AppOpsManager.MODE_ALLOWED && mode != android.app.AppOpsManager.MODE_DEFAULT
            }.getOrDefault(false) // an op this Android doesn't have: not blocked
        }
    }

    /** Actions from another device that act like its hands on this phone
     *  (Back, Home, lock, media and volume keys): only from one allowed to
     *  control this screen. A TV keeps taking them from its remotes. */
    private val GUARDED = setOf("key", "media", "volume")

    /** [from] may control this phone: allowed now while it watches, or
     *  "Let … control this screen" on its page here. */
    private fun mayControl(ctx: Context, from: String): Boolean =
        ScreenShareService.current?.controls(from) == true ||
            (PeerPerms.screenAllowed(from) && ScreenShare.controlAlways(ctx, from))

    /** [from] may work what plays and the volume here: the rule of the
     *  guarded actions, for `media_command` too. Told when it may not. */
    fun mayMedia(ctx: Context, from: String): Boolean {
        if (from.isEmpty() || FormFactor.isTv(ctx) || mayControl(ctx, from)) return true
        sayRefused(from)
        return false
    }

    /** When each device was last told it isn't allowed to control this phone. */
    private val refusedSaid = PermsPlan.Throttle()

    /** Tell [from] why nothing happened (`perm_refused`, as the core does for
     *  what it refuses itself), not too often. */
    private fun sayRefused(from: String) {
        if (!refusedSaid.due(from, PermsPlan.CONTROL, System.currentTimeMillis())) return
        val msg = JSONObject().put("type", "perm_refused").put("from", Core.me?.nodeId ?: "")
            .put("perm", PermsPlan.CONTROL).put("why", "not_allowed")
        runCatching { Core.engine()?.sendLive(from, msg.toString()) }
            .onFailure { Log.w(TAG, "can't say it's refused: $it") }
    }

    /** Actions that change nothing in the status, and come many a second
     *  from a remote. */
    private val MOMENTARY = setOf("key", "text")

    fun run(ctx: Context, name: String, args: JSONObject, fromName: String = "", from: String = ""): Boolean {
        if (name in GUARDED && !mayMedia(ctx, from)) {
            Log.w(TAG, "$name from $fromName refused: not allowed to control this phone")
            return false
        }
        val am = ctx.getSystemService(AudioManager::class.java)
        val ok = runCatching {
            when (name) {
                "flashlight" -> {
                    val id = torchId ?: return false
                    ctx.getSystemService(CameraManager::class.java)?.setTorchMode(id, args.optBoolean("on", !torchOn))
                    true
                }
                "volume" -> {
                    if (audioBlocked(ctx)) return false.also { Log.w(TAG, "volume: blocked (CONTROL_AUDIO)") }
                    val up = args.optInt("step", 1) >= 0
                    if (am == null) return false
                    val before = am.getStreamVolume(AudioManager.STREAM_MUSIC)
                    am.adjustStreamVolume(AudioManager.STREAM_MUSIC, if (up) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER, 0)
                    val atEnd = if (up) before >= am.getStreamMaxVolume(AudioManager.STREAM_MUSIC) else before <= 0
                    val after = am.getStreamVolume(AudioManager.STREAM_MUSIC)
                    // A step that can't show a change: at an end, with the
                    // sound muted (a raise only unmutes), or in a call.
                    val unclear = atEnd || MuteHere.active || am.isStreamMute(AudioManager.STREAM_MUSIC) ||
                        am.mode != AudioManager.MODE_NORMAL
                    if (after != before) {
                        volumeMisses = 0
                    } else if (!unclear) {
                        // Ignored without a word: maybe this phone doesn't let
                        // apps change its volume (vivo OriginOS 7). Only after
                        // several misses in a row is it stopped being offered.
                        if (++volumeMisses >= VOLUME_MISSES) noteVolumeFixed(ctx)
                        return false
                    }
                    true
                }
                "media" -> {
                    val code = when (args.optString("key")) {
                        "play_pause" -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
                        "next" -> KeyEvent.KEYCODE_MEDIA_NEXT
                        "previous" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
                        else -> return false
                    }
                    val t = SystemClock.uptimeMillis()
                    am?.dispatchMediaKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_DOWN, code, 0))
                    am?.dispatchMediaKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_UP, code, 0))
                    am != null
                }
                "ringer" -> {
                    val mode = when (args.optString("mode")) {
                        "silent" -> AudioManager.RINGER_MODE_SILENT
                        "vibrate" -> AudioManager.RINGER_MODE_VIBRATE
                        "normal" -> AudioManager.RINGER_MODE_NORMAL
                        else -> return false
                    }
                    // Silent needs Do Not Disturb access on Android 7+.
                    try {
                        am?.ringerMode = mode
                        am != null
                    } catch (e: SecurityException) {
                        // The closest we may set; but it isn't what was asked,
                        // so the computer is told it didn't work.
                        am?.ringerMode = AudioManager.RINGER_MODE_VIBRATE
                        Log.w(TAG, "ringer: silent needs Do Not Disturb access; set vibrate")
                        false
                    }
                }
                "launch" -> DeviceActions.launchApp(ctx, fromName, args.optString("pkg"))
                "dial" -> DeviceActions.dial(ctx, fromName, args.optString("number"))
                "search" -> DeviceActions.search(ctx, fromName, args.optString("app"), args.optString("query"))
                "keep_awake" -> DeviceActions.keepAwake(ctx, args.optInt("minutes", 0))
                "radio" -> args.has("on") && Radios.set(ctx, fromName, args.optString("what"), args.optBoolean("on"))
                "bt_connect" -> BtDevices.setConnected(ctx, fromName, args.optString("id"), true)
                "bt_disconnect" -> BtDevices.setConnected(ctx, fromName, args.optString("id"), false)
                // A viewer of this screen asks to control it (its "Control it").
                "screen_control" -> ScreenShare.controlAsked(ctx, from)
                // Another device's Files tab asks to browse all of this storage.
                "storage_access" -> FileActions.askFullAccess(ctx, fromName)
                "key" -> {
                    val k = args.optString("key")
                    // A TV plays its remote's keys (D-pad, volume, media, Back,
                    // Home) through Shizuku, the helper or the audio manager.
                    if (FormFactor.isTv(ctx) && TvRemotePlan.keyCode(k) != null) {
                        TvRemote.press(ctx, k, fromName, long = args.optBoolean("long"))
                    } else {
                        PhoneHelper.instance?.press(k) ?: false.also { SecureMode.blocked(ctx, fromName) }
                    }
                }
                // The TV remote's keyboard: words typed into the focused box.
                "text" -> FormFactor.isTv(ctx) && TvRemote.type(ctx, args.optString("text"), fromName)
                "wifi" -> WifiNetworks.run(ctx, args)
                "locate" -> PhoneLocation.locate(ctx, fromName)
                "screen_settings" -> ScreenSettings.run(ctx, args)
                "unlock" -> PhoneUnlock.run(ctx, from, args.optString("kind"), args.optString("secret"))
                // Only a device allowed "phone" (or to control this phone).
                "call" -> (from.isNotEmpty() && (PeerPerms.phoneAllowed(from) || mayControl(ctx, from))) &&
                    PhoneData.call(ctx, args.optString("number"))
                "lost" -> LostMode.run(ctx, args, fromName)
                else -> false
            }
        }.onFailure { Log.w(TAG, "action $name failed", it) }.getOrDefault(false)
        // Not worth rebuilding the status for each.
        if (name !in MOMENTARY) onChange()
        return ok
    }
}
