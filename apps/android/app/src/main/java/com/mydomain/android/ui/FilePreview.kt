package com.mydomain.android.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.text.format.Formatter
import android.webkit.MimeTypeMap
import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.FileProvider
import com.mydomain.android.R
import com.mydomain.android.core.Core
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import com.mydomain.android.ui.tv.tvScrollable

/**
 * Preview a file of another device's shared folder without downloading it:
 * the core fetches it into a temporary folder (emptied at the next start,
 * see mdcore `Engine::preview_file`) and says `preview_ready` with its path.
 * A picture or text shows here; a video, song or PDF opens in the phone's
 * own viewer. Its transfer events are the viewer's: [Core] and
 * `FileActions` leave them out of the transfers and notifications.
 */
object FilePreview {
    /** The largest file previewed (the core's `PREVIEW_MAX`). */
    const val MAX = 200L * 1024 * 1024
    private const val TEXT_MAX = 256 * 1024

    enum class Kind { Image, Text, Other, None }

    private val IMAGE = setOf("jpg", "jpeg", "png", "gif", "webp", "bmp", "heic", "heif", "avif")
    private val TEXT = setOf("txt", "md", "csv", "json", "xml", "log", "yaml", "yml", "toml", "ini", "conf", "srt", "vtt", "html", "css", "js", "ts", "py", "rs", "kt", "java", "c", "h", "cpp", "go", "sh")
    private val OTHER = setOf("mp4", "webm", "mov", "m4v", "mkv", "3gp", "mp3", "m4a", "aac", "wav", "flac", "ogg", "opus", "pdf")

    private fun ext(name: String) = name.substringAfterLast('.', "").lowercase()

    fun kindOf(name: String): Kind = when (ext(name)) {
        in IMAGE -> Kind.Image
        in TEXT -> Kind.Text
        in OTHER -> Kind.Other
        else -> Kind.None
    }

    fun canPreview(name: String, size: Long) = kindOf(name) != Kind.None && size <= MAX

    data class State(
        val node: String,
        val root: String,
        val path: String,
        val name: String,
        val size: Long,
        val id: String? = null,
        val done: Long = 0,
        val file: String? = null,
        val error: String? = null,
    )

    var current by mutableStateOf<State?>(null)
        private set
    private val ids = java.util.Collections.synchronizedSet(mutableSetOf<String>())

    fun isPreview(id: String) = id in ids

    /** From the core's event stream (any thread). True: it was a preview's. */
    fun onEvent(kind: String, o: JSONObject): Boolean {
        val id = o.optString("id")
        if (kind != "preview_ready" && !(kind == "file_progress" || kind == "file_failed") || id !in ids) return false
        Core.onMain {
            val s = current ?: return@onMain
            if (s.id != id) return@onMain
            current = when (kind) {
                "file_progress" -> if (s.file == null) s.copy(done = o.optLong("done")) else s
                "file_failed" -> s.copy(error = o.optString("reason"))
                else -> s.copy(file = o.optString("path"))
            }
        }
        if (kind != "file_progress") ids.remove(id)
        return true
    }

    suspend fun open(node: String, root: String, path: String, name: String, size: Long) {
        val s = State(node, root, path, name, size)
        current = s
        try {
            val id = Core.previewFile(node, root, path)
            ids.add(id)
            if (current === s) current = s.copy(id = id)
        } catch (e: Exception) {
            if (current === s) current = s.copy(error = e.message ?: "")
        }
    }

    fun close() { current = null }

    /** A video, song or PDF: handed to the app that shows it. */
    fun openElsewhere(ctx: Context, file: File, name: String): Boolean {
        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext(name)) ?: "application/octet-stream"
        val uri = runCatching { FileProvider.getUriForFile(ctx, "${ctx.packageName}.files", file) }.getOrNull() ?: return false
        val view = Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        return try {
            ctx.startActivity(Intent.createChooser(view, name).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            true
        } catch (_: ActivityNotFoundException) {
            false
        }
    }

    internal fun readText(file: File): String = file.inputStream().use { input ->
        val buf = ByteArray(TEXT_MAX)
        val n = input.read(buf).coerceAtLeast(0)
        String(buf, 0, n) + if (file.length() > n) "\n…" else ""
    }

    internal fun decode(file: File, max: Int): ImageBitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= max || bounds.outHeight / (sample * 2) >= max) sample *= 2
        return BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = sample })?.asImageBitmap()
    }
}

/** The viewer, over the screen while a preview is open. */
@Composable
fun FilePreviewDialog() {
    val s = FilePreview.current ?: return
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val kind = FilePreview.kindOf(s.name)
    // A video, song or PDF: once it's here, the phone's own viewer opens it.
    LaunchedEffect(s.file) {
        val path = s.file ?: return@LaunchedEffect
        if (kind == FilePreview.Kind.Other) {
            if (!FilePreview.openElsewhere(ctx, File(path), s.name)) {
                Toast.makeText(ctx, ctx.getString(R.string.preview_no_app), Toast.LENGTH_SHORT).show()
            }
            FilePreview.close()
        }
    }
    Dialog(onDismissRequest = { FilePreview.close() }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(Modifier.fillMaxSize().background(T.bg)) {
            Row(
                Modifier.fillMaxWidth().background(T.bar).padding(start = 16.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                LIcon(R.drawable.ic_lucide_eye, T.text2, 20.dp)
                Column(Modifier.weight(1f)) {
                    Text(s.name, color = T.text, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Muted(Formatter.formatShortFileSize(ctx, s.size) + " · " + stringResource(R.string.preview_from, Core.peerName(s.node)))
                }
                IconButton(onClick = {
                    scope.launch {
                        val msg = try {
                            Core.downloadFile(s.node, s.root, s.path)
                            ctx.getString(R.string.preview_downloading, s.name)
                        } catch (e: Exception) {
                            e.message ?: ""
                        }
                        Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show()
                    }
                }) { LIcon(R.drawable.ic_lucide_download, T.text, 24.dp, stringResource(R.string.rf_download, s.name)) }
                IconButton(onClick = { FilePreview.close() }) { LIcon(R.drawable.ic_lucide_x, T.text, 24.dp, stringResource(R.string.preview_close)) }
            }
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                when {
                    s.error != null -> Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(24.dp)) {
                        LIcon(R.drawable.ic_lucide_triangle_alert, T.text2, 32.dp)
                        Muted(stringResource(R.string.preview_failed, s.error), center = true)
                    }
                    s.file == null -> Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.padding(24.dp)) {
                        Muted(stringResource(R.string.preview_loading, Core.peerName(s.node)), center = true)
                        if (s.size > 0) LinearProgressIndicator(progress = { (s.done.toFloat() / s.size).coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth(0.6f))
                        else LinearProgressIndicator(Modifier.fillMaxWidth(0.6f))
                    }
                    kind == FilePreview.Kind.Image -> {
                        val bmp by produceState<ImageBitmap?>(null, s.file) {
                            value = withContext(Dispatchers.IO) { runCatching { FilePreview.decode(File(s.file), 2048) }.getOrNull() }
                        }
                        bmp?.let { Image(it, s.name, Modifier.fillMaxSize(), contentScale = ContentScale.Fit) }
                    }
                    kind == FilePreview.Kind.Text -> {
                        val text by produceState("", s.file) {
                            value = withContext(Dispatchers.IO) { runCatching { FilePreview.readText(File(s.file)) }.getOrDefault("") }
                        }
                        val scroll = rememberScrollState()
                        Text(
                            text,
                            color = T.text,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 13.sp,
                            modifier = Modifier.fillMaxSize().tvScrollable(scroll).verticalScroll(scroll)
                                .horizontalScroll(rememberScrollState()).padding(16.dp),
                        )
                    }
                    else -> Unit
                }
            }
        }
    }
}
