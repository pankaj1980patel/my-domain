package com.mydomain.android

import com.mydomain.android.core.ClipboardSync
import com.mydomain.android.core.NotificationIds
import android.app.*
import android.content.*
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.*
import android.provider.Settings
import android.telephony.TelephonyManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.mydomain.android.core.NetworkingUtils.wifiIpv4
import com.mydomain.android.core.ClipPrivacy
import com.mydomain.android.core.Core
import com.mydomain.android.core.EngineBackoff
import com.mydomain.android.core.EngineState
import com.mydomain.android.core.ffi
import com.mydomain.android.core.RemovedDevices
import com.mydomain.android.core.KeyRotation
import com.mydomain.android.core.KeyChanges
import com.mydomain.android.core.KeystoreSecrets
import com.mydomain.android.core.NetWatch
import com.mydomain.android.core.PowerPolicy
import com.mydomain.android.core.ResourceBook
import com.mydomain.android.core.ResourceLedger
import com.mydomain.android.core.Tone
import com.mydomain.android.ffi.EventListener
import com.mydomain.android.ffi.MdEngine
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import com.sun.jna.Native

class NetService : Service() {
    private val serviceJob = SupervisorJob()
    private val serviceScope = CoroutineScope(Dispatchers.IO + serviceJob)
    
    private lateinit var clipboard: ClipboardManager
    private var multicastLock: WifiManager.MulticastLock? = null
    private var connectivityManager: ConnectivityManager? = null
    private var netCallback: ConnectivityManager.NetworkCallback? = null
    private var batteryReceiver: BroadcastReceiver? = null
    private var lockChange: BroadcastReceiver? = null
    /** Last status pushed to the core, so only real changes are pushed. */
    private var lastStatus: String? = null
    /** When the phone started, unix seconds (for the status). */
    private val bootAt = (System.currentTimeMillis() - SystemClock.elapsedRealtime()) / 1000
    
    private val binder = LocalBinder()
    
    inner class LocalBinder : Binder() {
        fun getService(): NetService = this@NetService
    }

    override fun onBind(intent: Intent): IBinder = binder

    override fun onCreate() {
        super.onCreate()
        Core.init(this)
        // Also here: the update broadcast can come late, or not at all.
        SecureMode.restoreAfterUpdate(this)
        // Locked or unlocked: computers' Unlock button follows (status).
        runCatching {
            val receiver = object : android.content.BroadcastReceiver() {
                override fun onReceive(c: Context?, i: Intent?) {
                    Controls.onChange()
                    // The lock can come a moment after the screen goes off.
                    android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({ Controls.onChange() }, 6_000)
                }
            }
            registerReceiver(receiver, android.content.IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_USER_PRESENT)
            })
            lockChange = receiver
        }
        // A mute left by a crash while this phone's audio played on a
        // computer (MuteHere.kt); nothing plays in a fresh process.
        if (!PhoneAudioService.running) MuteHere.restore(this)
        clipboard = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        
        val wifi = applicationContext.getSystemService(WIFI_SERVICE) as WifiManager
        // Held only while the app is on screen, or briefly after a network
        // change (PowerPolicy.multicastWanted): it wakes the phone for every
        // multicast packet on the network.
        multicastLock = wifi.createMulticastLock("mydomain").apply { setReferenceCounted(false) }
        Core.onVisibility = { netHandler.post { updateMulticast() } }
        updateMulticast()

        connectivityManager = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
        // Every change of the default network (a new Wi-Fi network, Wi-Fi
        // to mobile data and back, internet validated, a new address): one
        // look per burst of callbacks, and the core hears only real changes
        // (NetWatch). It redials at once, then backs off.
        netCallback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = networkSoon()
            override fun onLost(network: Network) = networkSoon()
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = networkSoon()
            override fun onLinkPropertiesChanged(network: Network, props: LinkProperties) = networkSoon()
        }
        runCatching { connectivityManager?.registerDefaultNetworkCallback(netCallback!!) }
            .onSuccess { ResourceLedger.hold(ResourceBook.Kind.LISTENER, "NetService: default network") }

        createNotificationChannel()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NotificationIds.SERVICE, createNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NotificationIds.SERVICE, createNotification())
        }
        ResourceLedger.hold(ResourceBook.Kind.SERVICE, "NetService")

        // Restore the clipboard auto-sync ("active" mode) toggle.
        Core.enableClipSync(getSharedPreferences("md", MODE_PRIVATE).getBoolean("clip_sync", false))

        Core.labLogFile = java.io.File(filesDir, "events.log")
        Core.labLog("service start")
        // A fresh engine (new process): copies of files being sent by an
        // earlier process are orphans (their transfers died with it).
        if (Core.engine() == null) com.mydomain.android.core.OutgoingFiles.clearAll(this)
        // Off the main thread (it opens sockets and may reach the server),
        // again with a growing wait if it fails; [onEngineReady] then runs
        // what needs the engine.
        startEngine()

        Fcm.init(this)
        Controls.onChange = { serviceScope.launch { pushStatus() } }
        Controls.init(this)
        Radios.init(this)
        BtDevices.init(this)
        ScreenSettings.init(this)
        WifiNetworks.init(this)
        // Lost mode survives a restart of the app: its screen comes back now
        // and each time the screen turns on, until it's turned off.
        LostMode.watchScreen(this)
        LostMode.show(this, Core.visible || PhoneHelper.instance != null)
        // Automations watch the links, the battery and Wi-Fi from here on
        // (before the battery watch, whose first value only sets where things stand).
        PhoneAutomations.start(this)
        watchBattery()
        // Your computers hear when this phone goes into Do Not Disturb.
        DndWatch.start(this)
        LockWatch.start(this)
        startNetworking()
        BleLink.start(this)
        serviceUp = true
        // Brought back if the phone kills it (ServiceKeeper.kt).
        ServiceKeeper.serviceUp(this)
    }

    /** The engine starting (and starting again after a failure). */
    private var engineJob: Job? = null
    /** [onEngineReady] ran for this service (main thread). */
    private var engineReadyHere = false

    /**
     * Start the engine off the main thread. Prefer the IMEI as a stable
     * device id; on Android 10+ that's unreadable for normal apps, so fall
     * back to ANDROID_ID (also stable across restarts/reinstalls).
     *
     * A failed start is tried again after [EngineBackoff]'s wait (2 s,
     * doubling, at most 5 minutes); [Core.engineState] says where it stands
     * meanwhile, and [running] is false, so the keeper and a push both know
     * there is no engine yet. [now]: a start waiting to try again tries at
     * once. Main thread.
     */
    private fun startEngine(now: Boolean = false) {
        if (engineReadyHere) return
        if (engineJob?.isActive == true) {
            if (!now || Core.engineState.value !is EngineState.Failed) return
            engineJob?.cancel()
        }
        val deviceId = resolveDeviceId()
        val name = Build.MODEL ?: "android"
        val dir = filesDir.absolutePath
        engineJob = serviceScope.launch {
            var failures = 0
            while (isActive) {
                Core.setEngineState(EngineState.Starting)
                val started = runCatching {
                    MdEngine.start(deviceId, name, wifiIpv4(), dir, coreEvents, KeystoreSecrets(this@NetService))
                }
                if (started.isSuccess) {
                    Core.setEngineState(EngineState.Ready)
                    withContext(Dispatchers.Main) {
                        if (!destroyed && !engineReadyHere) {
                            engineReadyHere = true
                            onEngineReady()
                        }
                    }
                    return@launch
                }
                failures++
                val wait = EngineBackoff.delayMs(failures)
                val error = started.exceptionOrNull()
                val why = error?.message ?: error?.javaClass?.simpleName ?: "?"
                Log.e("NetService", "engine failed to start (try $failures, again in ${wait / 1000} s)", error)
                Core.setEngineState(EngineState.Failed(why, failures, wait))
                delay(wait)
            }
        }
    }

    /** The engine is up (main thread): what needs it, in the order it ran
     *  in before the engine started off the main thread. */
    private fun onEngineReady() {
        // Received files land in an app-private folder, then move to Downloads.
        ffi("setDownloadDir") { Core.engine()?.setDownloadDir(FileActions.downloadDir(this).absolutePath) }
        // Folders your other devices may browse and download from.
        FileActions.shareFolders(this)
        // What's playing here, for your other devices (needs notification access).
        NowPlaying.start(this)
        // Your computers may look at the photos (we answer "no access" until
        // it's allowed), and the photo backup watches for new ones.
        ffi("setGalleryEnabled") { Core.engine()?.setGalleryEnabled(true) }
        ffi("setPhoneDataEnabled") { Core.engine()?.setPhoneDataEnabled(true) }
        ffi("watchPhoneData") { PhoneData.watch(this) }
        // A computer's sound plays here (any Android: ComputerAudio.kt);
        // this phone's audio on a computer: Android 10 or later.
        ffi("setAudioRoles") { Core.engine()?.setAudioRoles(true, PhoneAudio.supported) }
        // "Use nearby mode for media" (Settings).
        NearbyMode.apply(this)
        // Big files over Wi-Fi Direct or this phone's hotspot (WifiDirect.kt).
        WifiDirect.init(this)
        // Labels given on this phone before they were shared.
        Core.engine()?.let { com.mydomain.android.core.DeviceLabels.seed(it) }
        // What kind of device this is (phone, tablet, foldable, TV; its
        // model): your other devices draw its icon from it.
        Core.engine()?.let { com.mydomain.android.core.DeviceKinds.reportOwn(this, it) }
        // What your other devices shared as their wallpaper (DeviceArt).
        Core.engine()?.let { e -> serviceScope.launch { ffi("wallpapers") { com.mydomain.android.core.Wallpapers.load(e) } } }
        // Its wallpaper look, for its tile on your computers (Settings:
        // "Share my wallpaper with my devices").
        PhoneWallpaper.start(this)
        // This app's version, for your other devices' health check.
        Core.engine()?.let { e -> ffi("setAppVersion") { e.setAppVersion(BuildConfig.VERSION_NAME) } }
        PhotoBackup.start(this)
        // Save battery: heavy background work waits while the battery is low,
        // Battery Saver is on or the phone dozes (and big transfers on mobile data).
        PowerSaver.start(this) { serviceScope.launch { pushStatus() } }
        // Started by a push with no UI showing: background until it appears.
        ffi("setBackground") { Core.engine()?.setBackground(!Core.visible) }
        // Re-read everything the screens show (calls into the core: off
        // the main thread).
        serviceScope.launch { ffi("reload") { Core.reload() } }
        publishInstalledApps()
        // What was read before the engine was up: battery and the
        // controls (the status), Do Not Disturb, and the network.
        serviceScope.launch { pushStatus() }
        DndWatch.push(this)
        networkSoon()
    }

    /**
     * Keep the core's device status (asked for by `request_status`) current:
     * battery percent and charging. ACTION_BATTERY_CHANGED is sticky (the
     * current value arrives at once) and fires often (voltage, temperature),
     * so only a changed percent or charging state is pushed.
     */
    private fun watchBattery() {
        val r = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) = pushBattery(intent)
        }
        batteryReceiver = r
        runCatching { registerReceiver(r, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) }
            .onSuccess { sticky ->
                ResourceLedger.hold(ResourceBook.Kind.LISTENER, "NetService: battery")
                sticky?.let(::pushBattery)
            }
            .onFailure { Log.w("NetService", "battery watch failed", it) }
    }

    private fun pushBattery(intent: Intent) {
        // No battery (a TV, a box on mains): say nothing, not "0%".
        if (!intent.getBooleanExtra(BatteryManager.EXTRA_PRESENT, true)) {
            battery = null
            batteryTemp = null
            batteryHealth = null
            return
        }
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        if (level < 0 || scale <= 0) return
        val pct = (level * 100 / scale).coerceIn(0, 100)
        val st = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        val charging = st == BatteryManager.BATTERY_STATUS_CHARGING || st == BatteryManager.BATTERY_STATUS_FULL
        battery = pct to charging
        PhoneAutomations.onBattery(pct, charging)
        // Tenths of a degree; whole degrees are plenty (and change less).
        val temp = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
        batteryTemp = if (temp == Int.MIN_VALUE) null else Math.round(temp / 10f)
        batteryHealth = when (intent.getIntExtra(BatteryManager.EXTRA_HEALTH, -1)) {
            BatteryManager.BATTERY_HEALTH_GOOD -> "good"
            BatteryManager.BATTERY_HEALTH_OVERHEAT -> "overheat"
            BatteryManager.BATTERY_HEALTH_DEAD -> "dead"
            BatteryManager.BATTERY_HEALTH_OVER_VOLTAGE -> "over_voltage"
            BatteryManager.BATTERY_HEALTH_COLD -> "cold"
            BatteryManager.BATTERY_HEALTH_UNSPECIFIED_FAILURE -> "failure"
            else -> null
        }
        PhotoBackup.setCharging(charging)
        PowerSaver.onBattery(pct, charging)
        // Building the status reads the controls, storage and memory, and
        // calls into the core: not on the main thread, where this runs.
        serviceScope.launch { pushStatus() }
    }

    private var battery: Pair<Int, Boolean>? = null
    private var batteryTemp: Int? = null
    private var batteryHealth: String? = null

    /** Wi-Fi on, connected, its name if Android tells it (it needs the
     *  location permission, which this app doesn't ask for, so usually not)
     *  and signal 0-4. */
    @Suppress("DEPRECATION")
    private fun wifiStatus(): JSONObject? = runCatching {
        val wm = applicationContext.getSystemService(WifiManager::class.java) ?: return@runCatching null
        val cm = getSystemService(ConnectivityManager::class.java)
        val caps = cm?.activeNetwork?.let { cm.getNetworkCapabilities(it) }
        val connected = caps?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) == true
        val o = JSONObject().put("on", wm.isWifiEnabled).put("connected", connected)
        if (connected) {
            val info = wm.connectionInfo
            val ssid = info?.ssid?.removeSurrounding("\"")
            if (!ssid.isNullOrBlank() && ssid != "<unknown ssid>") o.put("ssid", ssid)
            info?.rssi?.let { rssi ->
                val level = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) wm.calculateSignalLevel(rssi) * 4 / (wm.maxSignalLevel.coerceAtLeast(1))
                else WifiManager.calculateSignalLevel(rssi, 5)
                o.put("signal", level.coerceIn(0, 4))
            }
        }
        o
    }.getOrNull()

    /** Bluetooth adapter on or off (no permission needed to ask). */
    private fun bluetoothOn(): Boolean? = runCatching {
        getSystemService(android.bluetooth.BluetoothManager::class.java)?.adapter?.isEnabled
    }.getOrNull()

    /** Free and total memory, rounded to 100 MB (it moves all the time). */
    private fun ram(): JSONObject? = runCatching {
        val am = getSystemService(ActivityManager::class.java) ?: return@runCatching null
        val mi = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        val step = 100L * 1024L * 1024L
        JSONObject().put("free", mi.availMem / step * step).put("total", mi.totalMem)
    }.getOrNull()

    /** Free and total bytes of the phone's storage (whole MB, so it doesn't
     *  change on every write), for the status. */
    private fun storage(): JSONObject? = runCatching {
        val fs = StatFs(Environment.getDataDirectory().path)
        val mb = 1024L * 1024L
        JSONObject().put("free", fs.availableBytes / mb * mb).put("total", fs.totalBytes / mb * mb)
    }.getOrNull()

    /** Battery, the controls' state and the actions we take, for devices
     *  that ask (`request_status`). Pushed only when it changed. Off the
     *  main thread; one at a time. */
    @Synchronized
    private fun pushStatus() {
        val o = Controls.state(this).put("actions", Controls.actions())
            .put("search_apps", DeviceActions.searchApps(this))
        battery?.let { (pct, charging) -> o.put("battery", pct).put("charging", charging) }
        storage()?.let { o.put("storage", it) }
        batteryTemp?.let { o.put("battery_temp", it) }
        batteryHealth?.let { o.put("battery_health", it) }
        wifiStatus()?.let { o.put("wifi", it) }
        bluetoothOn()?.let { o.put("bluetooth", it) }
        // Heavy background work waits to save battery (the computer shows it).
        if (PowerSaver.current.saving) o.put("saving", true)
        ram()?.let { o.put("ram", it) }
        // When it started (fixed, so it doesn't make every push different);
        // the core turns it into `uptime_s` when it answers. No `cpu`: apps
        // can't read /proc/stat since Android 8.
        o.put("boot_at", bootAt)
        val json = o.toString()
        if (json == lastStatus) return
        val engine = Core.engine() ?: return
        ffi("setDeviceStatus") { engine.setDeviceStatus(json) } ?: return
        lastStatus = json
    }

    /** This phone's id for your other devices: kept from the first launch
     *  that chose it, so it never changes under an install (DeviceId). */
    private fun resolveDeviceId(): String = DeviceId.resolve(this)

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                "net_service", getString(R.string.channel_service),
                NotificationManager.IMPORTANCE_LOW
            )
            val shared = NotificationChannel(
                "shared_notif", getString(R.string.channel_shared),
                NotificationManager.IMPORTANCE_DEFAULT
            )
            val manager = getSystemService(NotificationManager::class.java)
            manager?.createNotificationChannel(channel)
            manager?.createNotificationChannel(shared)
        }
        DeviceActions.createChannels(this)
        FileActions.createChannels(this)
        ComputerNotifs.createChannel(this)
        ChatNotifs.createChannel(this)
        NoteReminders.createChannel(this)
        TimerAlarms.createChannels(this)
    }

    private fun createNotification(): Notification {
        val intent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE)
        
        return NotificationCompat.Builder(this, "net_service")
            .setContentTitle(getString(R.string.service_running))
            .setContentText(getString(R.string.service_running_body))
            .setSmallIcon(android.R.drawable.ic_menu_share)
            .setOngoing(true)
            .setContentIntent(pendingIntent)
            .build()
    }

    /** Publish launchable apps (pkg + label) so peers can pick which to subscribe to. */
    private fun publishInstalledApps() {
        serviceScope.launch {
            val json = runCatching {
                val pm = packageManager
                val launchable = pm.getInstalledApplications(0)
                    .filter { pm.getLaunchIntentForPackage(it.packageName) != null }
                    .map { it.packageName to pm.getApplicationLabel(it).toString() }
                    .sortedBy { it.second.lowercase() }
                val arr = JSONArray()
                for ((pkg, label) in launchable) {
                    arr.put(JSONObject().put("pkg", pkg).put("label", label))
                }
                arr.toString()
            }.getOrDefault("[]")
            Core.engine()?.setInstalledApps(json)
        }
    }

    /** Post a peer-shared notification/call as a local OS notification. Requires
     *  POST_NOTIFICATIONS on API 33+; silently no-ops if not granted. */
    private fun postSharedNotification(title: String, text: String, id: Int? = null, silent: Boolean = false) {
        if (title.isBlank() && text.isBlank()) return
        val n = NotificationCompat.Builder(this, "shared_notif")
            .setContentTitle(title.ifBlank { getString(R.string.notification_default_title) })
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setAutoCancel(true)
            // An update of one already shown: no sound again.
            .setSilent(silent)
            .build()
        val nid = id ?: NotificationIds.next(NotificationIds.Family.SHARED)
        runCatching { getSystemService(NotificationManager::class.java)?.notify(nid, n) }
    }

    /** The same notification on another phone keeps one notice here: updates
     *  replace it and its removal takes it away. Null without a key. */
    private fun sharedNotificationId(from: String, key: String): Int? =
        if (from.isEmpty() || key.isEmpty()) null else NotificationIds.of(NotificationIds.Family.SHARED, "$from|$key")

    private fun removeSharedNotification(from: String, key: String) {
        val id = sharedNotificationId(from, key) ?: return
        runCatching { getSystemService(NotificationManager::class.java)?.cancel(id) }
    }

    /**
     * Core events, pushed by the Rust core as they happen (UniFFI callback,
     * on core threads). The UI state lives in [Core]; the service adds what
     * needs Android: OS notifications and the clipboard.
     */
    private val coreEvents = object : EventListener {
        // The core's threads call in here. Unless told otherwise JNA attaches
        // one to the VM and detaches it around every call, making a new
        // java.lang.Thread each time: with audio's 50 frames a second that
        // cost more CPU than playing it. Attached once, a thread stays until
        // it ends, when JNA detaches it.
        private fun keepAttached() = Native.detach(false)

        // A computer's sound, many frames a second, as bytes (no JSON or
        // base64 on this path): straight to the player's buffer, never
        // logged or kept.
        // Neither may throw back into Rust: a failure there is caught and
        // logged here, and the next event still comes (lib.rs `emit`).
        override fun onAudioFrame(from: String, seq: ULong, rate: UInt, channels: UByte, pcm: ByteArray) {
            keepAttached()
            try {
                ComputerAudio.onFrame(from, seq.toLong(), rate.toInt(), channels.toInt(), pcm)
            } catch (e: Throwable) {
                Log.e("NetService", "audio frame from $from failed", e)
            }
        }

        // A snapshot of a watched computer's screen, as bytes (no JSON or
        // base64): decoded off the main thread by [Core].
        override fun onScreenFrame(from: String, seq: ULong, jpeg: ByteArray) {
            keepAttached()
            try {
                Core.onScreenFrame(from, jpeg)
            } catch (e: Throwable) {
                Log.e("NetService", "screen frame from $from failed", e)
            }
        }

        // A frame of a watched screen's video, as bytes: played by
        // [com.mydomain.android.core.ScreenPlayer].
        override fun onScreenVideo(from: String, seq: ULong, tsMs: ULong, key: Boolean, width: UShort, height: UShort, data: ByteArray) {
            keepAttached()
            try {
                com.mydomain.android.core.ScreenPlayer.onFrame(from, seq.toLong(), key, width.toInt(), height.toInt(), data)
            } catch (e: Throwable) {
                Log.e("NetService", "screen video from $from failed", e)
            }
        }

        // The viewers' links take less (or more again): the encoder follows.
        // Its frame rate is read where it's started (ScreenShare.videoOn).
        override fun onVideoRate(to: String, kbps: UInt, fps: UInt) {
            keepAttached()
            try {
                ScreenShareService.current?.videoRate(kbps.toInt())
            } catch (e: Throwable) {
                Log.e("NetService", "video rate for $to failed", e)
            }
        }

        override fun onEvent(name: String, payloadJson: String) {
            keepAttached()
            try {
                handleEvent(name, payloadJson)
            } catch (e: Throwable) {
                Log.e("NetService", "core event $name failed", e)
            }
        }

        private fun handleEvent(name: String, payloadJson: String) {
            Core.onEvent(name, payloadJson)
            // The player follows a move to (or off) a local link.
            if (name == "nearby-media") {
                runCatching { JSONObject(payloadJson) }.getOrNull()?.let {
                    ComputerAudio.onNearby(it.optString("node_id"), it.optBoolean("low_latency"))
                }
                return
            }
            serviceScope.launch {
                try {
                    val o = JSONObject(payloadJson)
                    // Print jobs sent from the print dialog: their printers,
                    // transfers and states (only its own kinds).
                    PrintToComputer.onEvent(o)
                    when (o.optString("kind")) {
                        "message_received" -> handleIncomingMessage(o)
                        // A computer's own notification (it was asked for them), or
                        // one a device shared by hand / from a phone app.
                        "notification" ->
                            if (ComputerNotifs.handles(this@NetService, o)) ComputerNotifs.post(this@NetService, o)
                            else postSharedNotification(
                                o.optString("title"), o.optString("body"),
                                sharedNotificationId(o.optString("from"), o.optString("key")), o.optBoolean("silent"),
                            )
                        "notification_removed" -> {
                            ComputerNotifs.remove(this@NetService, o.optString("from"), o.optString("key"))
                            removeSharedNotification(o.optString("from"), o.optString("key"))
                        }
                        // A computer that can share its notifications says so here.
                        "device_status" -> ComputerNotifs.onStatus(this@NetService, o.optString("from"), o.optJSONObject("status") ?: JSONObject())
                        "notification_action" -> NotifListener.onAction(o)
                        "call_notification" -> postSharedNotification(getString(R.string.notification_call, o.optString("caller")), o.optString("state"))
                        "ring" -> DeviceActions.ring(this@NetService, Core.peerName(o.optString("from")))
                        "open_url" -> DeviceActions.openUrl(this@NetService, Core.peerName(o.optString("from")), o.optString("url"), o.optString("app").ifEmpty { null })
                        "action" -> Controls.run(this@NetService, o.optString("name"), o.optJSONObject("args") ?: JSONObject(), Core.peerName(o.optString("from")), o.optString("from"))
                        "file_progress" -> FileActions.onProgress(this@NetService, o)
                        // A device that may change files here asks to open one
                        // (checked by the core).
                        "browse_denied" -> FileActions.browseDenied(this@NetService, o.optString("from"))
                        "open_file" -> FileActions.openHere(this@NetService, o.optString("from"), o.optString("name"), o.optString("path"))
                        // A computer plays, pauses, skips, seeks or sets the
                        // volume of what plays here (checked by the core).
                        "media_command" ->
                            if (Controls.mayMedia(this@NetService, o.optString("from"))) NowPlaying.onCommand(this@NetService, o)
                        // Another device asks this phone to download a link.
                        "remote_download" -> DownloadAsk.onEvent(this@NetService, o)
                        "file_received" -> FileActions.onReceived(this@NetService, o)
                        // A computer asks to sync a folder: say so.
                        "sync_pairs" -> SyncFolders.onPairs(this@NetService, Core.engine()?.syncPairs().orEmpty())
                        "file_failed" -> FileActions.onFailed(this@NetService, o)
                        "text_shared" -> onTextShared(o)
                        "gallery_request" -> Gallery.onRequest(this@NetService, o)
                        // A computer allowed "phone" asks for texts, calls or contacts.
                        "phone_data_request" -> PhoneData.onRequest(this@NetService, o)
                        "screen_watch" -> ScreenShare.onWatch(this@NetService, o.optString("from"), o.optBoolean("on"))
                        // A computer not allowed to see this screen asked: ask
                        // the owner (Allow once / Always / Don't allow).
                        "permission_ask" -> PeerPerms.onAsk(this@NetService, o.optString("from"), o.optString("perm"))
                        // A computer refused this phone's touchpad or watch: say why.
                        "permission_refused" -> PeerPerms.onRefused(this@NetService, o.optString("from"), o.optString("perm"))
                        // A computer asks to see this phone's camera (the phone
                        // asks first), or stopped; and turns it about.
                        "camera_watch" -> CameraShare.onWatch(this@NetService, o.optString("from"), o.optBoolean("on"))
                        "camera_control" -> CameraShare.onControl(o.optString("from"), o.optString("op"), o.optBoolean("on"))
                        // A computer asks for a photo or a document scan (the
                        // phone asks first, never opening the camera itself),
                        // or the request ended (cancelled there, timed out).
                        "insert_request" -> InsertCapture.onRequest(this@NetService, o.optString("from"), o.optString("id"), o.optString("mode"))
                        "insert_ended" -> InsertCapture.onEnded(this@NetService, o.optString("node_id"), o.optString("id"), o.optString("reason"))
                        // Taps and swipes on a computer's picture of this screen.
                        "input" -> ScreenShare.onInput(this@NetService, o.optString("from"), o.optJSONArray("events"))
                        // A computer asks to play this phone's audio, or stopped listening.
                        "audio_listen" -> PhoneAudio.onListen(this@NetService, o.optString("from"), o.optBoolean("on"))
                        // A computer offers its sound here (the phone asks
                        // first), or stopped / said no.
                        "audio_offer" -> ComputerAudio.onOffer(this@NetService, o.optString("from"), o.optBoolean("on"))
                        "peer_disconnected" -> {
                            PhoneAudio.linkLost(o.optString("node_id"))
                            ComputerAudio.linkLost(o.optString("node_id"))
                            PhoneAutomations.linksChanged()
                        }
                        "peer_connected" -> {
                            PhoneAutomations.linksChanged()
                            // A computer may have restarted: ask for its notifications again.
                            ComputerNotifs.onConnected(this@NetService, o.optString("node_id"))
                        }
                        "peers_updated" -> PhoneAutomations.linksChanged()
                        // A device came back with another security key: say so once.
                        "key_changed" -> KeyChanges.onChanged(this@NetService, o.optString("node_id"), o.optString("name"))
                        // A device was removed (here or on another of yours), or allowed again.
                        "revocations_changed" -> runCatching { RemovedDevices.load() }
                        // The passphrase change moved on (or this phone missed one).
                        "key_rotation_changed" -> runCatching { KeyRotation.load() }
                        // The server no longer takes this phone's session (the
                        // password was changed, or all devices signed out,
                        // elsewhere): ask for the password again.
                        "signed_out" -> com.mydomain.android.core.Account.onSignedOut()
                        "battery_alert" -> DeviceActions.batteryAlert(this@NetService, Core.peerName(o.optString("from")), o.optString("alert"), o.optInt("level"))
                    }
                } catch (e: Exception) {
                    Log.e("NetService", "Error handling core event $name", e)
                }
            }
        }
    }

    private val netHandler = Handler(Looper.getMainLooper())
    private val netCheck = Runnable { checkNetwork() }
    /** The multicast lock stays this long after a network change (mDNS
     *  finds the devices on the new network), then only while on screen. */
    private var multicastUntil = 0L
    private val multicastCheck = Runnable { updateMulticast() }

    /** Take or let go of the multicast lock (main thread). */
    private fun updateMulticast() {
        val lock = multicastLock ?: return
        val now = SystemClock.elapsedRealtime()
        val want = !destroyed && PowerPolicy.multicastWanted(Core.visible, now, multicastUntil)
        runCatching {
            if (want && !lock.isHeld) lock.acquire()
            if (!want && lock.isHeld) lock.release()
        }.onFailure { Log.w("NetService", "multicast lock: $it") }
        if (lock.isHeld) ResourceLedger.hold(ResourceBook.Kind.MULTICAST_LOCK, "mydomain")
        else ResourceLedger.release(ResourceBook.Kind.MULTICAST_LOCK, "mydomain")
        netHandler.removeCallbacks(multicastCheck)
        if (want && !Core.visible) netHandler.postDelayed(multicastCheck, (multicastUntil - now).coerceAtLeast(1_000))
    }

    @Volatile private var destroyed = false
    /** The default network the core last heard about. */
    private var lastNet: NetWatch.Snapshot? = null
    private var netTold = false

    /** A network callback: look once the burst is over. */
    private fun networkSoon() {
        netHandler.removeCallbacks(netCheck)
        netHandler.postDelayed(netCheck, NetWatch.DEBOUNCE_MS)
    }

    private fun snapshot(): NetWatch.Snapshot? = runCatching {
        val cm = connectivityManager ?: return@runCatching null
        val net = cm.activeNetwork ?: return@runCatching NetWatch.Snapshot(network = null)
        val caps = cm.getNetworkCapabilities(net)
        val has = { t: Int -> caps?.hasTransport(t) == true }
        NetWatch.Snapshot(
            network = net.networkHandle,
            wifi = has(NetworkCapabilities.TRANSPORT_WIFI),
            cellular = has(NetworkCapabilities.TRANSPORT_CELLULAR),
            ethernet = has(NetworkCapabilities.TRANSPORT_ETHERNET),
            validated = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true,
            wifiIp = wifiIpv4(),
        )
    }.getOrNull()

    private fun checkNetwork() {
        val now = snapshot()
        // Before the engine is up there's no one to tell: it looks once it
        // is ([onEngineReady]), not every second meanwhile.
        val engine = Core.engine() ?: return
        if (netTold && !NetWatch.significant(lastNet, now)) return
        lastNet = now
        netTold = true
        multicastUntil = SystemClock.elapsedRealtime() + PowerPolicy.MULTICAST_AFTER_CHANGE_MS
        updateMulticast()
        val kind = NetWatch.kind(now)
        Core.labLog("network: $kind ${now?.wifiIp.orEmpty()}")
        serviceScope.launch {
            runCatching { engine.networkChangedOn(now?.wifiIp.orEmpty(), kind) }
            // Wi-Fi joined or left: the status shows it.
            pushStatus()
        }
    }

    private fun startNetworking() {
        // No background reconnect loop: links open on demand (a send opens a
        // QUIC link), and peers reach us through a push when we have none.

        // Track the local clipboard. We always remember the latest value (so we
        // can answer passive "get clipboard" pulls), but only broadcast changes
        // to peers while ACTIVE auto-sync is enabled.
        Handler(Looper.getMainLooper()).post {
            if (destroyed) return@post
            // Heard only while my-domain is on screen (Android 10+); copies
            // made elsewhere come through ClipSync (on focus, or Shizuku).
            val listener = ClipboardManager.OnPrimaryClipChangedListener {
                clipboard.primaryClip?.let { localClip(it, fromChange = true) }
            }
            ClipSync.onLocal = { clip, fromChange -> localClip(clip, fromChange) }
            ClipLogWatch.update()
            seedClip()
            clipListener = listener
            clipboard.addPrimaryClipChangedListener(listener)
            ResourceLedger.hold(ResourceBook.Kind.LISTENER, "NetService: clipboard")
        }
    }

    /** What's on the clipboard as the service starts is remembered, not
     *  sent: an old copy must not overwrite what your computers have. Android
     *  10+ only tells an app on screen; [localClip] then goes by the mark
     *  saved last time. */
    private fun seedClip() {
        val clip = runCatching { clipboard.primaryClip }.getOrNull() ?: return
        if (clip.itemCount == 0 || ClipPrivacy.isSensitive(clip.description)) return
        val text = clip.getItemAt(0).text?.toString() ?: return
        currentLocalClip = text
        saveClipMark(text)
    }

    private fun clipPrefs() = getSharedPreferences("md", MODE_PRIVATE)

    /** Enough to know the same clip again after a restart, without keeping it. */
    private fun clipMark(text: String) = "${text.length}:${text.hashCode()}"

    private fun saveClipMark(text: String) = clipPrefs().edit().putString(PREF_CLIP_MARK, clipMark(text)).apply()

    /** A clip read on this phone: remembered, and sent to your devices
     *  while auto-sync is on. [fromChange] false (read when the app got
     *  focus): only if it differs from the last one seen. Main thread. */
    private fun localClip(clip: ClipData, fromChange: Boolean) {
        if (clip.itemCount == 0) return
        val text = clip.getItemAt(0).text?.toString() ?: return
        if (!fromChange && text == currentLocalClip) return
        // A copy marked sensitive (a password manager's, or the
        // automation-apps key from Settings) stays on this phone,
        // unless "Never sync passwords…" is off (ClipPrivacy).
        val stayHere = ClipPrivacy.keepHere(ClipPrivacy.isSensitive(clip.description), ClipPrivacy.hideConcealed(this))
        if (stayHere || text.startsWith("SYNC_IGNORE:")) return
        // The one already there before this service started.
        val old = !fromChange && currentLocalClip.isEmpty() && clipPrefs().getString(PREF_CLIP_MARK, null) == clipMark(text)
        currentLocalClip = text
        if (old) return
        if (!ClipPrivacy.isSensitive(clip.description)) saveClipMark(text)
        // A different copy than the one a device sent: that one may be
        // copied and sent again later (the guard is only for the echo).
        if (text != lastReceivedClipboard) lastReceivedClipboard = null
        // A copy made on this phone (not one we applied from a device,
        // nor a recent value copied again).
        val recopy = Core.consumeRecopy(text)
        if (Core.clipSync && !recopy && text != lastReceivedClipboard) {
            Core.recordClip(text, null)
        }
        if (Core.clipSync) syncClipboard(text)
    }

    /** Removed in onDestroy: a new service adds its own. */
    private var clipListener: ClipboardManager.OnPrimaryClipChangedListener? = null

    /** Text another device sent (`send_text`): onto the clipboard for
     *  "clipboard" (the core leaves that to us here), and a notice. */
    private fun onTextShared(o: JSONObject) {
        val text = o.optString("text")
        val from = o.optString("from")
        if (text.isBlank()) return
        val toClipboard = o.optString("mode") == "clipboard"
        // A password sent anyway: on the clipboard marked sensitive (the
        // keyboard and Android's preview hide it), not kept, not shown.
        val sensitive = o.optBoolean("sensitive")
        if (toClipboard) {
            // Not sent back out by the sync: it came from that device.
            lastReceivedClipboard = text
            updateLocalClipboard(text, sensitive)
            if (!sensitive) Core.recordClip(text, from.ifEmpty { null })
        }
        val shown = if (sensitive) getString(R.string.text_password_hidden) else text
        DeviceActions.sharedText(this, Core.peerName(from), shown, toClipboard)
    }

    private var lastReceivedClipboard: String? = null
    /** Latest known local clipboard text, used to answer passive pull requests. */
    private var currentLocalClip: String = ""
    /** A password a device sent: on the clipboard here, passed on to none. */
    private var privateClip: String? = null

    private fun handleIncomingMessage(msg: JSONObject) {
        val text = msg.optString("text", "")
        val json = try { JSONObject(text) } catch (e: Exception) { return } // regular chat
        when (json.optString("type")) {
            // Unsolicited push from a peer in active mode: only apply if we also
            // have auto-sync enabled.
            "clipboard" -> {
                if (!Core.clipSync) return
                val content = json.optString("content")
                if (content != lastReceivedClipboard) {
                    lastReceivedClipboard = content
                    updateLocalClipboard(content)
                    Core.recordClip(content, msg.optString("node_id").ifEmpty { null })
                }
            }
            // A peer is pulling our clipboard: reply with the latest known value.
            "clipboard_request" -> {
                val requester = json.optString("from")
                if (requester.isNotEmpty()) {
                    val resp = JSONObject().apply {
                        put("type", "clipboard_response")
                        put("content", if (currentLocalClip == privateClip) "" else currentLocalClip)
                        put("from", Core.me?.nodeId ?: "")
                    }.toString()
                    sendClip(requester, resp)
                }
            }
            // Reply to a pull we initiated: always apply (it was solicited).
            "clipboard_response" -> {
                val content = json.optString("content")
                val from = msg.optString("node_id").ifEmpty { json.optString("from") }
                // Only an answer to a request of ours, soon after it: not an
                // unasked one (that would overwrite this clipboard).
                if (!ClipboardSync.takeAsked(from)) return
                // Nothing there (empty, a picture, or a password it keeps):
                // this clipboard stays as it is.
                if (content.isBlank()) {
                    Core.addActivity(getString(R.string.act_clipboard_empty, Core.peerName(from)), Tone.Warn)
                    return
                }
                lastReceivedClipboard = content
                updateLocalClipboard(content)
                Core.recordClip(content, msg.optString("node_id").ifEmpty { json.optString("from") }.ifEmpty { null })
                Core.addActivity(getString(R.string.act_clipboard_copied, Core.peerName(msg.optString("node_id"))), Tone.Ok)
            }
        }
    }

    /** Send a clipboard control message to one peer over the active connection
     *  (over the live link; the engine opens a QUIC link if there is none). */
    private fun sendClip(nodeId: String, json: String) {
        serviceScope.launch {
            // Live link only: a clip held and replayed hours later would
            // overwrite what was copied since.
            runCatching { Core.engine()?.sendLive(nodeId, json) }
        }
    }

    private fun updateLocalClipboard(content: String, sensitive: Boolean = false) {
        Handler(Looper.getMainLooper()).post {
            try {
                // To avoid triggering our own listener and causing a loop, 
                // we could use a flag or check the content.
                val clip = ClipPrivacy.clipOf("Synced Clipboard", content, sensitive)
                // Not a copy made here (ClipLogWatch would read it back).
                ClipSync.lastWriteAt = android.os.SystemClock.elapsedRealtime()
                // Seen, so a read on focus doesn't send it straight back.
                currentLocalClip = content
                // A password is never handed out again (clipboard_request).
                if (sensitive) privateClip = content else saveClipMark(content)
                clipboard.setPrimaryClip(clip)
                Log.i("NetService", "Clipboard updated from remote")
            } catch (_: Exception) {
                Log.e("NetService", "Failed to update clipboard")
            }
        }
    }

    private fun syncClipboard(content: String) {
        if (content == lastReceivedClipboard) return
        
        serviceScope.launch {
            val json = JSONObject().apply {
                put("type", "clipboard")
                put("content", content)
                put("from", Core.me?.nodeId ?: "")
            }.toString()
            
            val engine = Core.engine() ?: return@launch
            for (p in engine.peers()) runCatching { engine.sendLive(p.nodeId, json) }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        serviceUp = false
        destroyed = true
        Core.onVisibility = null
        netHandler.removeCallbacks(netCheck)
        netHandler.removeCallbacks(multicastCheck)
        serviceJob.cancel()
        multicastLock?.let { if (it.isHeld) runCatching { it.release() } }
        ResourceLedger.release(ResourceBook.Kind.MULTICAST_LOCK, "mydomain")
        ResourceLedger.release(ResourceBook.Kind.SERVICE, "NetService")
        clipListener?.let { runCatching { clipboard.removePrimaryClipChangedListener(it) } }
        clipListener = null
        ClipSync.onLocal = null
        for (l in listOf("default network", "battery", "clipboard")) ResourceLedger.release(ResourceBook.Kind.LISTENER, "NetService: $l")
        Radios.stop(this)
        BtDevices.stop(this)
        WifiNetworks.stop(this)
        ScreenSettings.stop(this)
        netCallback?.let { runCatching { connectivityManager?.unregisterNetworkCallback(it) } }
        batteryReceiver?.let { runCatching { unregisterReceiver(it) } }
        lockChange?.let { runCatching { unregisterReceiver(it) } }
        lockChange = null
        BleLink.stop()
        PhotoBackup.stop()
        PowerSaver.stop()
        DndWatch.stop(this)
        LockWatch.stop(this)
        PhoneAutomations.stop(this)
        LostMode.unwatchScreen(this)
    }

    /** Android brings a sticky service back after killing it (with a null
     *  intent); the health check (ServiceKeeper) covers phones that don't. */
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Every startForegroundService wants startForeground again, also
        // for a service already running (a push or the keeper starting it
        // again while its engine isn't up).
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NotificationIds.SERVICE, createNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            } else {
                startForeground(NotificationIds.SERVICE, createNotification())
            }
        }
        // Asked for again while the engine failed to start: try now rather
        // than at the end of the wait.
        startEngine(now = true)
        return START_STICKY
    }

    /** Swiped away from Recents: some phones stop the service with the
     *  task. Ask for a check soon, which starts it again if it's gone. */
    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        ServiceKeeper.checkSoon(this)
    }

    companion object {
        private const val PREF_CLIP_MARK = "clip_seen"

        /** onCreate ran and onDestroy didn't yet. */
        @Volatile
        private var serviceUp = false

        /** The service is running in this process with its engine. While
         *  the engine is starting, or failed to start, it isn't: the
         *  keeper starts it again (which retries the engine at once). */
        val running: Boolean
            get() = serviceUp && Core.engineState.value == EngineState.Ready
    }
}
