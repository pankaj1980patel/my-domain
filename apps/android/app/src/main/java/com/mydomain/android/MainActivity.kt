package com.mydomain.android

import com.mydomain.android.core.AppScope
import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.core.app.ActivityCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.content.ContextCompat
import com.mydomain.android.core.Core
import com.mydomain.android.core.DebugScreen
import com.mydomain.android.core.DebugScreens
import com.mydomain.android.core.JoinLinks
import com.mydomain.android.core.KeyVerifyPlan
import com.mydomain.android.core.RemoteDownloads
import com.mydomain.android.core.Verify
import com.mydomain.android.ui.App
import com.mydomain.android.ui.MdTheme
import com.mydomain.android.ui.ThemeId
import com.mydomain.android.ui.ThemeStore

data class DevCredentials(val server: String, val user: String, val pass: String, val key: String)

private const val ASK_WIFI_SCAN = 1002
private const val ASK_PHOTOS = 1003
private const val ASK_PHONE_DATA = 1004

/** Debug builds' sample mode (screenshots): the screens' preferences, apart
 *  from the real ones. */
private const val SAMPLE_PREFS = "md-sample"

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // A share to one device's share-sheet target: sent from there, no UI.
        if (savedInstanceState == null && directShare(intent)) {
            finish()
            overridePendingTransition(0, 0)
            return
        }
        Core.init(this)
        enableEdgeToEdge()
        // Debug builds: sample devices and a screen straight from adb
        // (scripts/screenshots-android.sh). No prompts or service then.
        if (debugLaunch(intent)) {
            // Its own preferences: the sign-in screen mustn't show the real
            // account (removed again when sample mode ends).
            setContent { MdTheme { App(getSharedPreferences(SAMPLE_PREFS, Context.MODE_PRIVATE)) } }
            return
        }

        // Nothing is asked for here: notifications and Bluetooth are asked
        // for in first-run setup's permissions step, which says what each
        // is for (SetupState, OnboardingScreen), after sign-in.

        // The service owns the engine (networking, clipboard, notifications).
        val serviceIntent = Intent(this, NetService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(serviceIntent) else startService(serviceIntent)

        val prefs = getSharedPreferences("md", Context.MODE_PRIVATE)
        // Device lab: sign in with the test account in the background, so it
        // works even when the phone is locked (Compose only runs on screen).
        devCredentials(intent)?.let { dev -> AppScope.bg("dev login") { devLogin(prefs, dev) } }
        if (savedInstanceState == null) takeShare(intent)
        askWifiScan(intent)
        askPhotos(intent)
        askPhoneData(intent)
        openSettings(intent)
        openSync(intent)
        if (savedInstanceState == null) openDevice(intent)
        if (savedInstanceState == null) openChat(intent)
        takeDownloadLink(intent)
        if (savedInstanceState == null) openNote(intent)
        if (savedInstanceState == null) openTimers(intent)
        if (savedInstanceState == null) takeJoinLink(intent)
        if (savedInstanceState == null) takeVerifyLink(intent)
        setContent { MdTheme { App(prefs) } }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == ASK_PHOTOS) {
            val granted = grantResults.any { it == PackageManager.PERMISSION_GRANTED }
            // Denied for good: no prompt any more; this app's settings instead.
            if (!granted && permissions.none { shouldShowRequestPermissionRationale(it) }) {
                com.mydomain.android.ui.openOrSay(
                    this, Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")),
                )
            }
            return
        }
        if (requestCode == ASK_PHONE_DATA) {
            val granted = grantResults.any { it == PackageManager.PERMISSION_GRANTED }
            if (granted) {
                // Read what was just allowed, and tell the computers that show
                // these lists to ask again (they were told "no access").
                PhoneData.watch(this)
                com.mydomain.android.core.AppScope.bg("phone data allowed") { Core.engine()?.phoneDataChanged() }
            } else if (permissions.isNotEmpty() && permissions.none { shouldShowRequestPermissionRationale(it) }) {
                // Denied for good: Android shows no prompt any more; App info instead.
                android.widget.Toast.makeText(this, R.string.phone_allow_in_app_info, android.widget.Toast.LENGTH_LONG).show()
                com.mydomain.android.ui.openOrSay(
                    this, Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")),
                )
            }
            return
        }
        if (requestCode == ASK_WIFI_SCAN) {
            val granted = grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED
            Log.i("MainActivity", "location answer: ${permissions.toList()} ${grantResults.toList()} rationale=${shouldShowRequestPermissionRationale(Manifest.permission.ACCESS_FINE_LOCATION)}")
            // Denied for good ("Don't ask again"): Android shows no prompt
            // any more, so open this app's settings to allow it there.
            if (!granted && !shouldShowRequestPermissionRationale(Manifest.permission.ACCESS_FINE_LOCATION)) {
                // Android has no public page for one permission: App info,
                // with where to tap from there.
                android.widget.Toast.makeText(this, R.string.location_allow_in_app_info, android.widget.Toast.LENGTH_LONG).show()
                com.mydomain.android.ui.openOrSay(
                    this, Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")),
                )
            } else if (granted && !locationOn()) {
                // Allowed, but Location is off: its switch next, not a second tap.
                com.mydomain.android.ui.openOrSay(this, Intent(android.provider.Settings.ACTION_LOCATION_SOURCE_SETTINGS))
            }
            Controls.onChange()
        }
    }

    private fun locationOn(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return true
        return getSystemService(android.location.LocationManager::class.java)?.isLocationEnabled == true
    }

    /** A notification asked for the Settings screen (location sharing). */
    private fun openSettings(intent: Intent?) {
        if (intent?.getBooleanExtra(PhoneLocation.EXTRA_OPEN_SETTINGS, false) != true) return
        intent.removeExtra(PhoneLocation.EXTRA_OPEN_SETTINGS)
        Core.showSettings = true
    }

    /** A synced-folder invitation's notification asked for the Sync tab. */
    private fun openSync(intent: Intent?) {
        if (intent?.getBooleanExtra(SyncFolders.EXTRA_OPEN_SYNC, false) != true) return
        intent.removeExtra(SyncFolders.EXTRA_OPEN_SYNC)
        Core.showSync = true
    }

    /** A timer's notification ([TimerAlarms]) asked for Timers. Not again
     *  when the app is reopened from Recents. */
    private fun openTimers(intent: Intent?) {
        if (intent?.getBooleanExtra(TimerAlarms.EXTRA_OPEN_TIMERS, false) != true) return
        intent.removeExtra(TimerAlarms.EXTRA_OPEN_TIMERS)
        if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        Core.showTimers = true
    }

    /** A note reminder's notification ([NoteReminders]) asked for its note;
     *  or the Notes widget, the New note tile or launcher shortcut
     *  ([NotesWidget]) for a note, a new one or the list. Not again when
     *  the app is reopened from Recents (the task still has this intent). */
    private fun openNote(intent: Intent?) {
        if (intent == null) return
        if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        val id = NotesWidget.noteRequest(intent) ?: intent.getStringExtra(NoteReminders.EXTRA_OPEN_NOTE) ?: return
        intent.removeExtra(NoteReminders.EXTRA_OPEN_NOTE)
        when (intent.action) {
            NotesWidget.ACTION_NEW_NOTE, NotesWidget.ACTION_SHOW_NOTES, NotesWidget.ACTION_OPEN_NOTE -> intent.action = null
        }
        Core.showNote = id
    }

    /** A scanned "Add a device" QR code (`mydomain://join?…`, opened by the
     *  camera app or Lens): the sign-in screen asks before joining with it.
     *  Not again from Recents; not on a phone that's already signed in. */
    private fun takeJoinLink(intent: Intent?) {
        if (intent?.action != Intent.ACTION_VIEW) return
        if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        val link = intent.dataString ?: return
        if (!JoinLinks.isJoinLink(link)) return
        intent.data = null
        if (Core.ready) {
            Toast.makeText(this, R.string.join_already_signed_in, Toast.LENGTH_LONG).show()
            return
        }
        Core.pendingJoin = link
    }

    /** A scanned verify QR code (`mydomain://verify?…`, opened by the camera
     *  app): the core checks it and the app says what came of it. Not again
     *  from Recents. */
    private fun takeVerifyLink(intent: Intent?) {
        if (intent?.action != Intent.ACTION_VIEW) return
        if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        val link = intent.dataString ?: return
        if (!KeyVerifyPlan.isVerifyLink(link)) return
        intent.data = null
        Verify.pendingScan = link
    }

    /** "Download on…" from the share sheet ([DownloadShareActivity]): the
     *  device chooser shows for the link. */
    private fun takeDownloadLink(intent: Intent?) {
        val link = intent?.getStringExtra(DownloadShareActivity.EXTRA_LINK) ?: return
        intent.removeExtra(DownloadShareActivity.EXTRA_LINK)
        RemoteDownloads.pendingLink = link
    }

    /** A chat notification ([ChatNotifs]) asked for that device's chat. */
    private fun openChat(intent: Intent?) {
        val node = intent?.getStringExtra(ChatNotifs.EXTRA_OPEN_CHAT) ?: return
        intent.removeExtra(ChatNotifs.EXTRA_OPEN_CHAT)
        Core.showChat = node
    }

    /** A launcher shortcut ([ShareTargets]) asked for a device's screen. */
    private fun openDevice(intent: Intent?) {
        val node = intent?.getStringExtra(ShareTargets.EXTRA_OPEN_DEVICE) ?: return
        intent.removeExtra(ShareTargets.EXTRA_OPEN_DEVICE)
        Core.showDevice = node
    }

    /**
     * A share through one device's target in the share sheet (Android 10+
     * sharing shortcuts, [ShareTargets]): the sheet starts this activity
     * with the shortcut's id, the device's node id. Handed to
     * [DirectShareActivity] (with read access to the files), which sends it
     * there without the device picker. False: an ordinary share (or none).
     */
    private fun directShare(intent: Intent?): Boolean {
        if (!ShareTargets.supported()) return false
        if (intent == null) return false
        if (intent.action != Intent.ACTION_SEND && intent.action != Intent.ACTION_SEND_MULTIPLE) return false
        val node = intent.getStringExtra(ShortcutManagerCompat.EXTRA_SHORTCUT_ID)
        if (node.isNullOrBlank()) return false
        val forward = Intent(intent).setClass(this, DirectShareActivity::class.java)
        // Only the read grant, none of the share sheet's task flags.
        forward.flags = Intent.FLAG_GRANT_READ_URI_PERMISSION
        return runCatching { startActivity(forward) }
            .onFailure { Log.w("MainActivity", "direct share failed", it) }
            .isSuccess
    }

    /** From the "allow Wi-Fi scanning" notification (WifiNetworks): ask for
     *  the location permission Android wants before it shows scan results. */
    private fun askWifiScan(intent: Intent?) {
        if (intent?.getBooleanExtra(WifiNetworks.EXTRA_ASK, false) != true) return
        intent.removeExtra(WifiNetworks.EXTRA_ASK)
        runCatching { ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.ACCESS_FINE_LOCATION), ASK_WIFI_SCAN) }
            .onFailure { Log.w("MainActivity", "location prompt failed", it) }
    }

    /** From the "wants to see your photos" notification (Gallery): ask
     *  for photo access. */
    /** From the "wants to see your messages" notification (PhoneData):
     *  ask for SMS, call log, contacts and calling. */
    private fun askPhoneData(intent: Intent?) {
        if (intent?.getBooleanExtra(PhoneData.EXTRA_ASK, false) != true) return
        intent.removeExtra(PhoneData.EXTRA_ASK)
        runCatching { ActivityCompat.requestPermissions(this, PhoneData.permissions(), ASK_PHONE_DATA) }
    }

    private fun askPhotos(intent: Intent?) {
        if (intent?.getBooleanExtra(Gallery.EXTRA_ASK, false) != true) return
        intent.removeExtra(Gallery.EXTRA_ASK)
        runCatching { ActivityCompat.requestPermissions(this, Gallery.permissions(), ASK_PHOTOS) }
    }

    /** Files, text or a link shared from another app (share sheet): the UI
     *  asks which device gets them. */
    private fun takeShare(intent: Intent?) {
        val uris: List<Uri> = when (intent?.action) {
            Intent.ACTION_SEND -> listOfNotNull(streamExtra(intent))
            Intent.ACTION_SEND_MULTIPLE -> streamListExtra(intent)
            else -> return
        }
        if (uris.isNotEmpty()) {
            Core.shareFiles(uris)
            return
        }
        val text = intent?.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()
        if (intent?.action == Intent.ACTION_SEND && !text.isNullOrBlank()) Core.shareText(text)
    }

    @Suppress("DEPRECATION")
    private fun streamExtra(intent: Intent): Uri? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        else intent.getParcelableExtra(Intent.EXTRA_STREAM)

    @Suppress("DEPRECATION")
    private fun streamListExtra(intent: Intent): List<Uri> =
        (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
        else intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)).orEmpty()

    override fun onStart() {
        super.onStart()
        Core.setVisible(true)
        // Opening the app (or tapping the ring notification) stops a ring.
        DeviceActions.stopRing()
        // Lost mode on: its screen first (the owner turns it off there).
        if (LostMode.isOn(this)) LostMode.open(this)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.action == DeviceActions.ACTION_STOP_RING) DeviceActions.stopRing()
        if (debugLaunch(intent)) return
        openSettings(intent)
        openSync(intent)
        askWifiScan(intent)
        askPhotos(intent)
        askPhoneData(intent)
        openDevice(intent)
        openChat(intent)
        takeDownloadLink(intent)
        openNote(intent)
        openTimers(intent)
        takeJoinLink(intent)
        takeVerifyLink(intent)
        if (!directShare(intent)) takeShare(intent)
    }

    override fun onResume() {
        super.onResume()
        AppScope.bg("resume refresh") {
            Core.reload()
            // Photo access may have been granted in Settings meanwhile.
            FileActions.shareFolders(applicationContext)
            // Notification access may have been granted meanwhile.
            NowPlaying.start(applicationContext)
            // Links being downloaded either way ("Download on…"), and any
            // question waiting here.
            com.mydomain.android.core.RemoteDownloads.refresh()
        }
    }

    override fun onStop() {
        super.onStop()
        Core.setVisible(false)
        com.mydomain.android.core.ChatHistory.flush()
    }

    // A copy made in another app while my-domain was in the background
    // (Android 10+ didn't tell us): sent now that we may read it (ClipSync).
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) ClipSync.offer(this)
    }

    /**
     * Debug builds only: `--ez md_sample true` shows [SampleData]'s made-up
     * devices (in memory, nothing saved; the real ones come back on a
     * launch without it), `--es md_screen <name>` (with `md_device`,
     * `md_topic`, `md_query`, `md_tab`) opens that screen ([DebugScreens]). True when
     * sample mode is on (no permission prompts or service start then).
     */
    private fun debugLaunch(intent: Intent?): Boolean {
        if (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE == 0 || intent == null) return false
        val screen = DebugScreens.parse(
            intent.getStringExtra("md_screen"),
            device = intent.getStringExtra("md_device"),
            topic = intent.getStringExtra("md_topic"),
            query = intent.getStringExtra("md_query"),
            tab = intent.getStringExtra("md_tab") ?: intent.getStringExtra("md_group"),
        )?.copy(id = System.nanoTime())
        val sample = intent.getBooleanExtra("md_sample", false)
        if (sample) {
            Core.startSample(signedIn = screen?.screen != DebugScreen.SIGN_IN)
        } else if (Core.sample) {
            Core.endSample()
            deleteSharedPreferences(SAMPLE_PREFS)
        }
        // Kept (not consumed) until the next launch: a shell made after this
        // one (a new activity, a recreated composition) still opens it once.
        Core.showScreen = screen
        when (intent.getStringExtra("md_theme")) {
            "light" -> ThemeStore.preview(ThemeId.Light)
            "dark" -> ThemeStore.preview(ThemeId.CosmicBlue)
        }
        return sample
    }

    /** Device-lab test account from launch extras (scripts/lab/android.sh
     *  passes md_server/md_user/md_pass/md_key). Debuggable builds only. */
    private fun devCredentials(intent: Intent?): DevCredentials? {
        if (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE == 0) return null
        val get = { k: String -> intent?.getStringExtra(k)?.takeIf { it.isNotBlank() } }
        return DevCredentials(
            get("md_server") ?: return null, get("md_user") ?: return null,
            get("md_pass") ?: return null, get("md_key") ?: return null,
        )
    }

    private fun devLogin(prefs: SharedPreferences, dev: DevCredentials) {
        val result = runCatching {
            kotlinx.coroutines.runBlocking { Core.signIn(dev.server, dev.user, dev.pass, dev.key, create = false) }
        }
        result.onSuccess { prefs.edit().putString("server", dev.server).putString("user", dev.user).apply() }
        Log.i("mydomain_net", "lab auto-login: ${result.exceptionOrNull()?.message ?: "ok"}")
    }
}
