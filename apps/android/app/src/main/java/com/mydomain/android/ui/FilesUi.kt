package com.mydomain.android.ui

import androidx.compose.ui.semantics.semantics
import android.text.format.Formatter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.mydomain.android.FileActions
import com.mydomain.android.R
import com.mydomain.android.core.Core
import com.mydomain.android.core.DeviceKinds
import com.mydomain.android.core.ReadLater
import com.mydomain.android.core.ReadLaterLinks
import com.mydomain.android.core.RemoteDownloads
import com.mydomain.android.core.Transfer
import com.mydomain.android.core.TransferState
import com.mydomain.android.core.friendlyError
import kotlinx.coroutines.launch
import android.content.Intent
import com.mydomain.android.ui.tv.LocalIsTv

/** Files: send some or a whole folder (system pickers), and this device's
 *  transfers. */
@Composable
fun FilesTile(node: String) {
    val toast = LocalToast.current
    var busy by remember { mutableStateOf(false) }
    // A picked folder being copied: files done and how many (null = not yet counted).
    var folderBusy by remember { mutableStateOf(false) }
    var copied by remember { mutableStateOf<Pair<Int, Int>?>(null) }
    val preparingFolder = stringResource(R.string.folder_preparing)
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        busy = true
        Core.sendFiles(node, uris, onDone = { busy = false }, onError = { toast(friendlyError(it)) })
    }
    val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { tree ->
        if (tree == null) return@rememberLauncherForActivityResult
        folderBusy = true
        toast(preparingFolder)
        Core.sendFolderAsync(
            node, tree,
            onProgress = { done, total -> copied = done to total },
            onSent = { n -> toast(Core.plural(R.plurals.folder_started, n, n, Core.peerName(node))) },
            onError = { toast(friendlyError(it)) },
            onDone = { folderBusy = false; copied = null },
        )
    }
    val list = Core.transfers.filter { it.node == node }.take(20)

    Tile(title = stringResource(R.string.files_title)) {
        Muted(stringResource(R.string.files_body))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            SoftButton(
                stringResource(if (busy) R.string.files_preparing else R.string.files_send),
                { picker.launch(arrayOf("*/*")) },
                Modifier.weight(1f), enabled = !busy && !folderBusy,
            )
            if (rememberHasPicker(Intent.ACTION_OPEN_DOCUMENT_TREE)) {
                SoftButton(
                    copied?.let { (done, total) -> stringResource(R.string.folder_preparing_count, done, total) }
                        ?: stringResource(if (folderBusy) R.string.files_preparing else R.string.files_send_folder),
                    { folderPicker.launch(null) },
                    Modifier.weight(1f), enabled = !busy && !folderBusy,
                )
            }
        }
        list.forEach { TransferRow(it) }
    }
}

@Composable
private fun TransferRow(t: Transfer) {
    val ctx = LocalContext.current
    val toast = LocalToast.current
    val noApp = stringResource(R.string.file_no_app)
    val size = { n: Long -> Formatter.formatShortFileSize(ctx, n) }
    val dlLine = if (t.link != null) dlActiveLine(t.id) else null
    val state = when (t.state) {
        TransferState.Active -> when {
            // A link downloaded here or on the other device: what it's doing.
            t.link != null && (dlLine != null || t.done == 0L) ->
                listOfNotNull(dlLine ?: dlHeadLine(t.incoming, t.node, t.link), t.done.takeIf { it > 0 }?.let { size(it) })
                    .joinToString(" · ")
            t.link != null -> dlHeadLine(t.incoming, t.node, t.link) + " · " +
                stringResource(R.string.file_receiving, size(t.done), size(t.total))
            t.incoming -> stringResource(R.string.file_receiving, size(t.done), size(t.total))
            t.done == 0L && !Core.links.containsKey(t.node) -> stringResource(R.string.file_waiting)
            else -> stringResource(R.string.file_sending, size(t.done), size(t.total))
        }
        TransferState.Done -> stringResource(if (t.incoming) R.string.file_saved else R.string.file_sent)
        TransferState.Failed ->
            if (t.reason == "cancelled") stringResource(R.string.file_cancelled)
            else stringResource(R.string.file_failed, t.reason ?: "")
    }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            // Name and state as one stop; Cancel or Open stays its own.
            Column(Modifier.weight(1f).semantics(mergeDescendants = true) {}) {
                Text(
                    t.name, style = MaterialTheme.typography.bodyMedium, color = T.text,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                Text(
                    state, style = MaterialTheme.typography.labelMedium,
                    color = if (t.state == TransferState.Failed && t.reason != "cancelled") T.danger else T.text2,
                )
            }
            Spacer(Modifier.width(8.dp))
            when {
                t.state == TransferState.Active -> GhostButton(stringResource(R.string.cancel), {
                    Core.cancelFileAsync(t.id)
                }, small = true)
                t.state == TransferState.Done && t.incoming && t.uri != null -> GhostButton(stringResource(R.string.file_open), {
                    if (!FileActions.open(ctx, t.uri, t.mime)) toast(noApp)
                }, small = true)
            }
        }
        if (t.state == TransferState.Active) {
            LinearProgressIndicator(
                progress = { t.fraction },
                modifier = Modifier.fillMaxWidth().progressInfo(t.name, t.fraction),
                color = T.accent,
                trackColor = T.surface2,
            )
        }
    }
}

/** Files or text shared from another app: pick the device that gets them. */
@Composable
fun ShareChooser() {
    // Kept while the dialog closes: a save to Read later outlives it.
    val scope = rememberCoroutineScope()
    val uris = Core.pendingShare
    val text = Core.pendingText.takeIf { uris.isEmpty() }
    if (uris.isEmpty() && text == null) return
    val toast = LocalToast.current
    val peers = Core.peers
    val sendingTo = stringResource(R.string.share_sending)
    AlertDialog(
        onDismissRequest = { Core.clearShare() },
        containerColor = T.bar,
        title = { Text(stringResource(R.string.share_title), color = T.text) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Muted(if (text != null) stringResource(R.string.share_text_body) else pluralStringResource(R.plurals.share_body, uris.size, uris.size))
                // A shared link can go to Read later (all your devices) instead.
                val link = text?.let { ReadLaterLinks.fromShare(it, null) }
                if (link != null) {
                    // ...or be downloaded by another device itself.
                    SoftButton(stringResource(R.string.dl_share_label), {
                        Core.clearShare()
                        RemoteDownloads.pendingLink = link.url
                    }, Modifier.fillMaxWidth())
                    val savedMsg = stringResource(R.string.read_later_saved)
                    SoftButton(stringResource(R.string.read_later_share_label), {
                        Core.clearShare()
                        scope.launch {
                            runCatching { ReadLater.save(link.url, link.title) }.fold(
                                { toast(String.format(savedMsg, it.title)) },
                                { toast(friendlyError(it)) },
                            )
                        }
                    }, Modifier.fillMaxWidth())
                }
                if (peers.isEmpty()) Muted(stringResource(R.string.share_no_devices))
                val offline = stringResource(R.string.share_nearby_offline)
                peers.forEach { p ->
                    // Only Bluetooth reaches it (no network, no server): a
                    // big file still goes (the offer for Wi-Fi Direct or the
                    // hotspot goes over Bluetooth).
                    val name = Core.peerName(p.nodeId) + if (Core.links[p.nodeId] == "ble") " · $offline" else ""
                    SoftButton(name, {
                        Core.clearShare()
                        toast(String.format(sendingTo, name))
                        if (text != null) Core.sendSharedTextAsync(p.nodeId, text, onError = { toast(friendlyError(it)) })
                        else Core.sendFiles(p.nodeId, uris, onError = { toast(friendlyError(it)) })
                    }, Modifier.fillMaxWidth(), deviceIcon = DeviceKinds.iconOf(p.nodeId))
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton({ Core.clearShare() }) { Text(stringResource(R.string.cancel), color = T.text2) }
        },
    )
}

/** Send files or a folder to a device from anywhere (Home's quick action,
 *  the device page's Files & sharing card): the same system pickers and
 *  sending as [FilesTile]. [node] is read when a pick comes back. */
class FileSender(val files: () -> Unit, val folder: () -> Unit, val busy: Boolean)

@Composable
fun rememberFileSender(node: () -> String?): FileSender {
    val toast = LocalToast.current
    var busy by remember { mutableStateOf(false) }
    val preparingFolder = stringResource(R.string.folder_preparing)
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        val to = node() ?: return@rememberLauncherForActivityResult
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        busy = true
        Core.sendFiles(to, uris, onDone = { busy = false }, onError = { toast(friendlyError(it)) })
    }
    val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { tree ->
        val to = node() ?: return@rememberLauncherForActivityResult
        if (tree == null) return@rememberLauncherForActivityResult
        busy = true
        toast(preparingFolder)
        Core.sendFolderAsync(
            to, tree,
            onProgress = { _, _ -> },
            onSent = { n -> toast(Core.plural(R.plurals.folder_started, n, n, Core.peerName(to))) },
            onError = { toast(friendlyError(it)) },
            onDone = { busy = false },
        )
    }
    return FileSender({ picker.launch(arrayOf("*/*")) }, { folderPicker.launch(null) }, busy)
}

/** Whether Android's picker for [action] is there. A TV often has only a
 *  stub that says it can't, or nothing: no button for that. */
@Composable
internal fun rememberHasPicker(action: String): Boolean {
    val ctx = LocalContext.current
    val tv = LocalIsTv.current
    return remember(action, tv) {
        if (!tv) return@remember true
        val intent = Intent(action)
        if (action != Intent.ACTION_OPEN_DOCUMENT_TREE) intent.addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
        intent.resolveActivity(ctx.packageManager)?.packageName?.contains("frameworkpackagestubs") == false
    }
}
