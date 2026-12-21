package com.mydomain.android

import com.mydomain.android.core.TransferLog
import com.mydomain.android.core.AppScope
import com.mydomain.android.core.ffi
import com.mydomain.android.core.NotificationIds
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import android.webkit.MimeTypeMap
import androidx.core.app.NotificationCompat
import androidx.core.content.FileProvider
import android.Manifest
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import com.mydomain.android.core.Core
import com.mydomain.android.ffi.SharedDir
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * The phone side of file transfers: where received files go, and the OS
 * notifications for them. NetService calls these from the core's `file_*`
 * events, so receiving works with the app in the background.
 *
 * The core saves into an app-private folder ([downloadDir]); each received
 * file is then moved into the public Downloads/my-domain through MediaStore
 * (Android 10+). Older Android keeps it in the app folder and shares it
 * through a FileProvider (writing to the public folder there would need the
 * storage permission). A file of a folder sent from another device comes
 * in under a subfolder of [downloadDir] and keeps it: Downloads/my-domain/
 * <folder>/... .
 */
object FileActions {
    private const val TAG = "mydomain_files"
    const val CH_PROGRESS = "file_progress"
    const val CH_FILES = "files"
    const val ACTION_CANCEL = "com.mydomain.android.CANCEL_FILE"
    const val EXTRA_ID = "id"
    private const val SUBFOLDER = "my-domain"
    private const val PROGRESS_EVERY_MS = 1000L

    /** Last progress notification per transfer (throttle). */
    private val lastProgress = ConcurrentHashMap<String, Long>()
    /** Transfers that ended: late progress events must not re-post. */
    private val ended: MutableSet<String> = ConcurrentHashMap.newKeySet()

    fun createChannels(ctx: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannel(
            NotificationChannel(CH_PROGRESS, ctx.getString(R.string.channel_file_progress), NotificationManager.IMPORTANCE_LOW),
        )
        nm.createNotificationChannel(
            NotificationChannel(CH_FILES, ctx.getString(R.string.channel_files), NotificationManager.IMPORTANCE_DEFAULT),
        )
    }

    /** Where the core writes received files (app-private, no permission). */
    fun downloadDir(ctx: Context): File =
        (ctx.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: File(ctx.filesDir, "downloads")).apply { mkdirs() }

    // --- shared folders -----------------------------------------------------

    /**
     * The folders your other devices may browse and download from:
     *  - "my-domain": the files received from them (public Downloads/my-domain
     *    on Android 11+, where this app may read the files it saved; the app
     *    folder they stay in on Android 9 and older). Android 10 has neither
     *    (no path access to the public folder), so it shares nothing there.
     *  - "Pictures" and "Camera": only once the user has allowed photo access
     *    (READ_MEDIA_IMAGES / READ_MEDIA_VIDEO, or storage before Android 13).
     */
    fun sharedFolders(ctx: Context): List<SharedDir> = buildList {
        val sdk = Build.VERSION.SDK_INT
        if (sdk >= Build.VERSION_CODES.R) {
            val dl = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), SUBFOLDER)
            add(SharedDir(SUBFOLDER, dl.absolutePath))
        } else if (sdk < Build.VERSION_CODES.Q) {
            add(SharedDir(SUBFOLDER, downloadDir(ctx).absolutePath))
        }
        // All of it, once allowed (askFullAccess): first in the list.
        if (fullAccess(ctx)) add(0, SharedDir(STORAGE, Environment.getExternalStorageDirectory().absolutePath))
        if (canReadMedia(ctx)) {
            add(SharedDir("Pictures", Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES).absolutePath))
            add(SharedDir("Camera", File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM), "Camera").absolutePath))
        }
    }

    /** The name the whole storage is shared under. */
    const val STORAGE = "Storage"

    /** It may read all of its shared storage: "All files access" on Android
     *  11+, the storage permission before (this app targets Android 9). */
    fun fullAccess(ctx: Context): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) Environment.isExternalStorageManager() else canReadMedia(ctx)

    /**
     * Another device ([fromName]) asked to browse all of this storage. With
     * Shizuku it's granted at once (the app-op, the same switch as Android's
     * page); otherwise Android's "All files access" page opens here (on
     * screen, or allowed to draw over other apps), else a notification
     * opens it. True if granted or asked.
     */
    fun askFullAccess(ctx: Context, fromName: String): Boolean {
        if (fullAccess(ctx)) return true.also { shareFolders(ctx) }
        val app = ctx.applicationContext
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
        if (Privileged.ready() && Privileged.run("appops", "set", app.packageName, "MANAGE_EXTERNAL_STORAGE", "allow")) {
            shareFolders(app)
            Controls.onChange()
            return true
        }
        val page = Intent(android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:${app.packageName}"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if ((Core.visible || android.provider.Settings.canDrawOverlays(app)) && runCatching { app.startActivity(page) }.isSuccess) return true
        val pi = PendingIntent.getActivity(app, 0, page, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val n = NotificationCompat.Builder(app, CH_FILES)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(app.getString(R.string.storage_ask_title, fromName))
            .setContentText(app.getString(R.string.storage_ask_body))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()
        runCatching { nm(app)?.notify(notifId("storage-ask"), n) }
        return true
    }

    /** The settings page that lets this app read your files: "All files
     *  access" (Android 11+), else the app's own page (its Storage
     *  permission). */
    private fun accessPage(app: Context): Intent =
        (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Intent(android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:${app.packageName}"))
        } else {
            Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${app.packageName}"))
        }).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    /** Open [accessPage] (an Activity row's tap). */
    fun openAccessPage(ctx: Context) {
        runCatching { ctx.startActivity(accessPage(ctx.applicationContext)) }
            .onFailure { Log.w(TAG, "can't open the file access page: $it") }
    }

    private val deniedAt = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** Device [from] couldn't open a folder here: this app may not read it.
     *  A notification says so, and its tap opens [accessPage] (the Activity
     *  row does too). Once in 10 minutes per device: browsing tries again
     *  and again. Nothing is turned on by itself. */
    fun browseDenied(ctx: Context, from: String) {
        val now = System.currentTimeMillis()
        val last = deniedAt[from]
        if (last != null && now - last < 10 * 60_000L) return
        val app = ctx.applicationContext
        // Notifications off: the Activity entry is the way to it; say it
        // again once they're on.
        if (!androidx.core.app.NotificationManagerCompat.from(app).areNotificationsEnabled()) return
        deniedAt[from] = now
        val pi = PendingIntent.getActivity(app, notifId("browse-denied"), accessPage(app), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val n = NotificationCompat.Builder(app, CH_FILES)
            .setSmallIcon(android.R.drawable.stat_sys_warning)
            .setContentTitle(app.getString(R.string.browse_denied_title, Core.peerName(from)))
            .setContentText(app.getString(R.string.browse_denied_body))
            .setStyle(NotificationCompat.BigTextStyle().bigText(app.getString(R.string.browse_denied_body)))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()
        runCatching { nm(app)?.notify(notifId("browse-denied"), n) }
    }

    private fun canReadMedia(ctx: Context): Boolean {
        val granted = { p: String -> ContextCompat.checkSelfPermission(ctx, p) == PackageManager.PERMISSION_GRANTED }
        return if (Sdk.rules(Build.VERSION_CODES.TIRAMISU)) {
            granted(Manifest.permission.READ_MEDIA_IMAGES) || granted(Manifest.permission.READ_MEDIA_VIDEO)
        } else {
            granted(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
    }

    /** Hand [sharedFolders] to the core (at start, and when the app comes
     *  back to the front: a permission may have been granted meanwhile). */
    fun shareFolders(ctx: Context) {
        val engine = Core.engine() ?: return
        runCatching { engine.setSharedFolders(sharedFolders(ctx)) }
            .onFailure { Log.w(TAG, "can't set shared folders: $it") }
    }

    private fun notifId(id: String) = NotificationIds.of(NotificationIds.Family.FILE, id)

    private fun nm(ctx: Context) = ctx.getSystemService(NotificationManager::class.java)

    // --- events ---------------------------------------------------------------

    /** `file_progress`: a progress notification while receiving (with Cancel). */
    fun onProgress(ctx: Context, o: JSONObject) {
        if (!o.optBoolean("incoming")) return
        if (com.mydomain.android.ui.FilePreview.isPreview(o.optString("id"))) return
        // A folder's or batch's files are one notice, said when they're all in.
        if (!o.isNull("batch") && o.optString("batch").isNotEmpty()) return
        val id = o.optString("id")
        val link = com.mydomain.android.core.RemoteDownloadPlan.isDownloadId(id)
        if (link && o.optLong("done") == 0L) return
        val now = System.currentTimeMillis()
        synchronized(this) {
            if (id in ended) return
            if (now - (lastProgress[id] ?: 0L) < PROGRESS_EVERY_MS) return
            lastProgress[id] = now
        }
        val done = o.optLong("done")
        val total = o.optLong("total")
        val pct = if (total > 0) (done * 100 / total).toInt().coerceIn(0, 100) else 0
        val cancel = PendingIntent.getBroadcast(
            ctx, notifId(id),
            Intent(ctx, FileActionReceiver::class.java).setAction(ACTION_CANCEL).putExtra(EXTRA_ID, id),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val n = NotificationCompat.Builder(ctx, CH_PROGRESS)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(ctx.getString(if (link) R.string.dl_notif_downloading else R.string.file_receiving_title, o.optString("name")))
            .setContentText(ctx.getString(R.string.file_receiving_body, Core.peerName(o.optString("node_id")), pct))
            .setProgress(100, pct, total <= 0)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openApp(ctx))
            .addAction(0, ctx.getString(R.string.cancel), cancel)
            .build()
        synchronized(this) {
            if (id in ended) return
            runCatching { nm(ctx)?.notify(notifId(id), n) }
        }
    }

    /** `file_received`: move it into Downloads, then "Saved <name> from <device>". */
    fun onReceived(ctx: Context, o: JSONObject) {
        val id = o.optString("id")
        val name = o.optString("name")
        val from = Core.peerName(o.optString("from"))
        end(ctx, id)
        // A synced folder's file is already in its place (SyncFolders):
        // it stays there, without a notice.
        if (o.optBoolean("sync")) return
        // A copied picture is kept in the clipboard history: copied before
        // it's moved into Downloads.
        if (o.optBoolean("clipboard")) {
            runCatching { com.mydomain.android.core.ClipLog.pictureReceived(ctx, o.optString("from"), File(o.optString("path"))) }
        }
        val saved = save(ctx, File(o.optString("path")), name) ?: return
        val (uri, mime) = saved
        Core.fileSaved(id, uri, mime)
        // One of a batch (a folder, files sent together): the batch says it.
        if (TransferLog.inBatch(id)) return
        // A picture copied on the other device: on this clipboard too.
        if (o.optBoolean("clipboard")) {
            runCatching {
                ctx.getSystemService(android.content.ClipboardManager::class.java)
                    ?.setPrimaryClip(android.content.ClipData.newUri(ctx.contentResolver, name, uri))
            }
        }
        val open = PendingIntent.getActivity(
            ctx, notifId(id), viewIntent(uri, mime),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val n = NotificationCompat.Builder(ctx, CH_FILES)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(ctx.getString(R.string.file_saved_title, name, from))
            .setContentText(ctx.getString(R.string.file_saved_body))
            .setAutoCancel(true)
            .setContentIntent(open)
            .build()
        runCatching { nm(ctx)?.notify(notifId(id), n) }
    }

    /** `file_failed`: drop the progress notification; say so unless cancelled. */
    fun onFailed(ctx: Context, o: JSONObject) {
        if (!o.optBoolean("incoming")) return
        if (com.mydomain.android.ui.FilePreview.isPreview(o.optString("id"))) return
        val id = o.optString("id")
        end(ctx, id)
        val reason = o.optString("reason")
        if (reason == "cancelled") return
        // A batch shows its failed files in its own row.
        if (TransferLog.inBatch(id)) return
        val n = NotificationCompat.Builder(ctx, CH_FILES)
            .setSmallIcon(android.R.drawable.stat_notify_error)
            .setContentTitle(ctx.getString(R.string.file_failed_title, o.optString("name")))
            .setContentText(reason)
            .setAutoCancel(true)
            .setContentIntent(openApp(ctx))
            .build()
        runCatching { nm(ctx)?.notify(notifId(id), n) }
    }

    /** A folder or batch is all in: one notice instead of one per file. */
    fun onBatchSaved(ctx: Context, id: String, text: String) {
        val n = NotificationCompat.Builder(ctx, CH_FILES)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(text)
            .setContentText(ctx.getString(R.string.file_batch_saved_body))
            .setAutoCancel(true)
            .setContentIntent(openApp(ctx))
            .build()
        runCatching { nm(ctx)?.notify(notifId(id), n) }
    }

    private fun end(ctx: Context, id: String) {
        synchronized(this) {
            ended.add(id)
            lastProgress.remove(id)
            runCatching { nm(ctx)?.cancel(notifId(id)) }
        }
    }

    // --- saving and opening ---------------------------------------------------

    fun mimeOf(name: String): String {
        val ext = name.substringAfterLast('.', "").lowercase()
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
    }

    /** Public Downloads/my-domain (Android 10+), else a FileProvider Uri of
     *  the app-folder copy. Returns the Uri to open and its type. */
    private fun save(ctx: Context, file: File, name: String): Pair<Uri, String>? {
        val mime = mimeOf(name)
        if (!file.isFile) {
            Log.w(TAG, "received file missing: $file")
            return null
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val sub = subfolder(ctx, file)
            val uri = runCatching { toMediaStore(ctx, file, name, mime, sub) }
                .onFailure { Log.w(TAG, "MediaStore copy failed: $it") }.getOrNull()
            if (uri != null) {
                // Its (app-private) subfolder stays: other files of the
                // folder may be landing there right now.
                file.delete()
                return uri to mime
            }
        }
        return runCatching { FileProvider.getUriForFile(ctx, "${ctx.packageName}.files", file) to mime }
            .onFailure { Log.w(TAG, "can't share $file: $it") }.getOrNull()
    }

    /** The subfolder of [downloadDir] that [file] is in ("Trip/day 1"), ""
     *  for none. The core has already checked every part is a plain name. */
    private fun subfolder(ctx: Context, file: File): String {
        val root = downloadDir(ctx).canonicalFile
        val dir = file.canonicalFile.parentFile ?: return ""
        val rel = dir.relativeToOrNull(root)?.invariantSeparatorsPath ?: return ""
        return if (rel.isEmpty() || rel.startsWith("..")) "" else rel
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.Q)
    private fun toMediaStore(ctx: Context, file: File, name: String, mime: String, sub: String): Uri {
        val cr = ctx.contentResolver
        val folder = if (sub.isEmpty()) SUBFOLDER else "$SUBFOLDER/$sub"
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, mime)
            put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/$folder")
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw java.io.IOException("MediaStore insert failed")
        try {
            val out = cr.openOutputStream(uri) ?: throw java.io.IOException("can't write $uri")
            out.use { o -> file.inputStream().use { i -> i.copyTo(o, 256 * 1024) } }
            cr.update(uri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
        } catch (e: Exception) {
            runCatching { cr.delete(uri, null, null) }
            throw e
        }
        return uri
    }

    private fun viewIntent(uri: Uri, mime: String) = Intent(Intent.ACTION_VIEW)
        .setDataAndType(uri, mime)
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)

    /** Open a received file in another app. False when no app can. */
    fun open(ctx: Context, uri: String, mime: String?): Boolean {
        val u = Uri.parse(uri)
        return runCatching { ctx.startActivity(viewIntent(u, mime ?: "*/*")) }
            .onFailure { Log.w(TAG, "can't open $uri: $it") }.isSuccess
    }

    /**
     * Another device ([from]) asked to open [path], a file in a folder this
     * phone shares, here (`open_file`; its owner allowed it): the app for
     * its type opens it (a video plays on a TV). Started at once when the
     * app is on screen or may draw over other apps (a TV does), else a
     * notification opens it when tapped.
     */
    fun openHere(ctx: Context, from: String, name: String, path: String) {
        val app = ctx.applicationContext
        val file = runCatching { File(path).canonicalFile }.getOrNull() ?: return
        if (!file.isFile) return
        // Only a file inside a folder this phone shares: the file provider
        // can map any path, so never hand out one from anywhere else (its
        // own data above all), whatever asked.
        val inShare = sharedFolders(app).any { d ->
            val root = runCatching { File(d.path).canonicalFile }.getOrNull() ?: return@any false
            file.path.startsWith(root.path + File.separator)
        }
        if (!inShare) {
            Log.w(TAG, "open: not in a shared folder")
            return
        }
        val mime = mimeOf(name)
        val uri = mediaUriOf(app, file) ?: runCatching { FileProvider.getUriForFile(app, "${app.packageName}.files", file) }
            .onFailure { Log.w(TAG, "can't share $file: $it") }.getOrNull() ?: return
        val view = viewIntent(uri, mime)
        val canStart = Core.visible || runCatching { android.provider.Settings.canDrawOverlays(app) }.getOrDefault(false)
        if (canStart && runCatching { app.startActivity(view) }.isSuccess) return
        val pi = PendingIntent.getActivity(app, notifId("open-$path"), view, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val n = NotificationCompat.Builder(app, CH_FILES)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(app.getString(R.string.open_here_title, name))
            .setContentText(app.getString(R.string.open_here_body, Core.peerName(from)))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()
        runCatching { nm(app)?.notify(notifId("open-$path"), n) }
    }

    /** The MediaStore Uri of [file], if it's in the media index (the app
     *  that opens it can read it without this app's storage access). */
    private fun mediaUriOf(ctx: Context, file: File): Uri? = runCatching {
        ctx.contentResolver.query(
            MediaStore.Files.getContentUri("external"), arrayOf(MediaStore.Files.FileColumns._ID),
            "${MediaStore.Files.FileColumns.DATA}=?", arrayOf(file.absolutePath), null,
        )?.use { c ->
            if (c.moveToFirst()) android.content.ContentUris.withAppendedId(MediaStore.Files.getContentUri("external"), c.getLong(0)) else null
        }
    }.getOrNull()

    private fun openApp(ctx: Context) = PendingIntent.getActivity(
        ctx, 0,
        Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE,
    )
}

/** The receiving notification's Cancel action. */
class FileActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getStringExtra(FileActions.EXTRA_ID) ?: return
        // "Download on <device>": the ask notification's buttons.
        when (intent.action) {
            DownloadAsk.ACTION_ALLOW -> return DownloadAsk.answer(context, id, true)
            DownloadAsk.ACTION_DENY -> return DownloadAsk.answer(context, id, false)
        }
        if (intent.action != FileActions.ACTION_CANCEL) return
        Core.init(context)
        AppScope.bg("cancel file") { ffi("cancelFile") { Core.engine()?.cancelFile(id) } }
    }
}
