package com.mydomain.android

import com.mydomain.android.core.NotificationIds
import android.app.Activity
import android.app.AlertDialog
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import androidx.core.app.NotificationCompat
import com.mydomain.android.core.Core
import com.mydomain.android.core.PermsPlan
import com.mydomain.android.ui.tv.FormFactor

/**
 * Per-device permissions on the phone (mdcore `features::perms`).
 *
 *  - A computer asks to see this screen and isn't allowed: the core
 *    refuses it and asks here (`permission_ask`): "<Mac> wants to see this
 *    screen — Allow once / Always / Don't allow" (a dialog while the app is
 *    on screen, else a notification that opens it). Allowing goes on to
 *    Android's own prompt, as always.
 *  - A computer refused what this phone asked (`permission_refused`): its
 *    touchpad or its screen. Say why and where to allow it.
 */
object PeerPerms {
    private const val TAG = "mydomain_perms"
    const val NOTE_ASK = NotificationIds.PEER_PERMISSION_ASK
    private val said = PermsPlan.Throttle()
    private val main = Handler(Looper.getMainLooper())

    /** Whether computer [node] may see this screen always. */
    fun screenAllowed(node: String): Boolean =
        runCatching { Core.engine()?.peerPermission(node, PermsPlan.SCREEN) == true }.getOrDefault(false)

    /** The switch on the computer's page. */
    fun setScreenAllowed(node: String, on: Boolean): Boolean =
        runCatching { Core.engine()?.setPeerPermission(node, PermsPlan.SCREEN, on) }
            .onFailure { Log.w(TAG, "set: $it") }.isSuccess

    /** Whether device [node] may change files in the folders this phone
     *  shares, always. */
    /** [node] may read texts, calls and contacts here (always or now). */
    fun phoneAllowed(node: String): Boolean =
        runCatching { Core.engine()?.peerPermissionNow(node, PermsPlan.PHONE) == true }.getOrDefault(false)

    fun phoneAllowedAlways(node: String): Boolean =
        runCatching { Core.engine()?.peerPermission(node, PermsPlan.PHONE) == true }.getOrDefault(false)

    fun setPhoneAllowed(node: String, on: Boolean): Boolean =
        runCatching { Core.engine()?.setPeerPermission(node, PermsPlan.PHONE, on) }
            .onFailure { Log.w(TAG, "phone perm: $it") }.isSuccess

    fun filesAllowed(node: String): Boolean =
        runCatching { Core.engine()?.peerPermission(node, PermsPlan.FILES) == true }.getOrDefault(false)

    /** The switch for "change files" on a device's page. */
    fun setFilesAllowed(node: String, on: Boolean): Boolean =
        runCatching { Core.engine()?.setPeerPermission(node, PermsPlan.FILES, on) }
            .onFailure { Log.w(TAG, "set files: $it") }.isSuccess

    /** Whether computer [node] may keep seeing the camera while this
    *  phone is locked, always (the switch on its page). */
    fun cameraLockedAllowed(node: String): Boolean =
        runCatching { Core.engine()?.peerPermission(node, PermsPlan.CAMERA_LOCKED) == true }.getOrDefault(false)

    /** ...now: always, or "once" for this time the camera is on. */
    fun cameraLockedNow(node: String): Boolean =
        runCatching { Core.engine()?.peerPermissionNow(node, PermsPlan.CAMERA_LOCKED) == true }.getOrDefault(false)

    fun setCameraLockedAllowed(node: String, on: Boolean): Boolean =
        runCatching { Core.engine()?.setPeerPermission(node, PermsPlan.CAMERA_LOCKED, on) }
            .onFailure { Log.w(TAG, "set camera locked: $it") }.isSuccess

    /** The camera stopped for [node]: an "allow once" is used up. */
    fun cameraLockedSessionEnded(node: String) {
        runCatching { Core.engine()?.permissionSessionEnded(node, PermsPlan.CAMERA_LOCKED) }
    }

    /** What an ask for [perm] from [name] says. */
    fun askTitle(ctx: Context, perm: String, name: String): String = ctx.getString(
        when (perm) {
            PermsPlan.FILES -> R.string.perm_ask_files
            PermsPlan.CAMERA_LOCKED -> R.string.perm_ask_camera_locked
            PermsPlan.PHONE -> R.string.perm_ask_phone
            else -> R.string.perm_ask_screen
        },
        name,
    )

    fun askBody(ctx: Context, perm: String): String = ctx.getString(
        when (perm) {
            PermsPlan.FILES -> R.string.perm_ask_files_body
            PermsPlan.CAMERA_LOCKED -> R.string.perm_ask_camera_locked_body
            PermsPlan.PHONE -> R.string.perm_ask_phone_body
            else -> R.string.perm_ask_body
        },
    )

    /** You chose to share this screen with [node]: allowed for this time
     *  (unless it's allowed always). */
    fun allowForSharing(node: String) {
        val answer = PermsPlan.shareAnswer(screenAllowed(node)) ?: return
        runCatching { Core.engine()?.permissionAnswer(node, PermsPlan.SCREEN, answer) }
            .onFailure { Log.w(TAG, "allow once: $it") }
    }

    /** The core refused computer [from] something this phone decides
     *  ([perm]): ask the owner. */
    fun onAsk(ctx: Context, from: String, perm: String) {
        if (!PermsPlan.asksHere(perm) || from.isEmpty()) return
        val app = ctx.applicationContext
        ScreenShare.channel(app)
        val ask = Intent(app, PermissionAskActivity::class.java)
            // Its own task each time (taskAffinity ""): an old one still open
            // would otherwise come forward instead, with its old request.
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
            .putExtra(PermissionAskActivity.EXTRA_NODE, from)
            .putExtra(PermissionAskActivity.EXTRA_PERM, perm)
        if (openAsk(app, ask, from)) return
        val pi = PendingIntent.getActivity(app, NOTE_ASK, ask, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val n = NotificationCompat.Builder(app, "screen_share")
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle(askTitle(app, perm, Core.peerName(from)))
            .setContentText(askBody(app, perm))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()
        runCatching { app.getSystemService(NotificationManager::class.java)?.notify(NOTE_ASK, n) }
            .onFailure { Log.w(TAG, "can't ask: $it") }
    }

    /** Put question [ask] from [from] on screen, if it can be: the app is
     *  showing, or this is a TV allowed to draw over other apps. False: the
     *  caller posts a notification (which a TV never shows, so say so). */
    fun openAsk(app: Context, ask: Intent, from: String): Boolean {
        val tv = FormFactor.isTv(app)
        val canOpen = Core.visible || (tv && Settings.canDrawOverlays(app))
        if (canOpen && runCatching { app.startActivity(ask) }.isSuccess) return true
        if (tv) tvHint(app, from)
        return false
    }

    /** [from] waits for an answer on this TV: say where to give it. */
    fun tvHint(app: Context, from: String) {
        val text = app.getString(R.string.tv_ask_open_app, Core.peerName(from))
        main.post { Toast.makeText(app, text, Toast.LENGTH_LONG).show() }
    }

    /** The owner answered [answer] for [node] and [perm]. */
    fun answer(act: Activity, node: String, perm: String, answer: String) {
        runCatching { Core.engine()?.permissionAnswer(node, perm, answer) }
            .onFailure { Log.w(TAG, "answer: $it") }
        if (PermsPlan.startsCapture(perm, answer)) {
            // Android's own prompt, then the frames go to it.
            act.startActivity(
                Intent(act, ScreenConsentActivity::class.java)
                    .putExtra(ScreenConsentActivity.EXTRA_NODE, node),
            )
        }
    }

    /** Computer [from] refused [perm] to this phone: say why, once in a
     *  while. */
    fun onRefused(ctx: Context, from: String, perm: String) {
        // Only what a computer refuses this phone (never the camera's own).
        if (!PermsPlan.known(perm) || perm == PermsPlan.CAMERA_LOCKED || !said.due(from, perm, System.currentTimeMillis())) return
        val name = Core.peerName(from)
        val res = when (perm) {
            PermsPlan.CONTROL -> R.string.perm_refused_control
            PermsPlan.SCREEN -> R.string.perm_refused_screen
            PermsPlan.FILES -> R.string.perm_refused_files
            else -> R.string.perm_refused_kvm
        }
        val text = ctx.getString(res, name)
        main.post { Toast.makeText(ctx.applicationContext, text, Toast.LENGTH_LONG).show() }
    }
}

/** "<Mac> wants to see this screen": Allow once / Always / Don't allow. */
class PermissionAskActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        getSystemService(NotificationManager::class.java)?.cancel(PeerPerms.NOTE_ASK)
        val node = intent?.getStringExtra(EXTRA_NODE).orEmpty()
        val perm = intent?.getStringExtra(EXTRA_PERM).orEmpty()
        if (node.isEmpty() || !PermsPlan.asksHere(perm)) return finish()
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(PeerPerms.askTitle(this, perm, Core.peerName(node)))
            .setMessage(PeerPerms.askBody(this, perm))
            .setPositiveButton(R.string.perm_always) { _, _ ->
                PeerPerms.answer(this, node, perm, PermsPlan.ALWAYS)
                finish()
            }
            .setNeutralButton(R.string.perm_once) { _, _ ->
                PeerPerms.answer(this, node, perm, PermsPlan.ONCE)
                finish()
            }
            .setNegativeButton(R.string.perm_deny) { _, _ ->
                PeerPerms.answer(this, node, perm, PermsPlan.DENY)
                finish()
            }
            // Dismissed: no answer; it asks again next time.
            .setOnCancelListener { finish() }
            .show()
    }

    companion object {
        const val EXTRA_NODE = "node"
        const val EXTRA_PERM = "perm"
    }
}
