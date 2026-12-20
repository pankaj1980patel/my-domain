package com.mydomain.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.Alignment
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.mydomain.android.R
import com.mydomain.android.SyncFolders
import com.mydomain.android.core.Core
import com.mydomain.android.core.friendlyError
import com.mydomain.android.core.timeAgo
import com.mydomain.android.ffi.SyncPairInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Settings → Synced folders: every folder this phone keeps the same with a
 * computer (how it stands, Pause / Sync now / Remove), and a computer's
 * invitation to sync one (Accept: choose where it goes; Decline). The core
 * syncs them while NetService runs.
 */
@Composable
fun SyncFoldersTile() {
    LaunchedEffect(Unit) { withContext(Dispatchers.IO) { Core.refreshSync() } }
    Tile(title = stringResource(R.string.sync_title)) {
        if (Core.syncPairs.isEmpty()) {
            // Nothing yet: say where to start, in a few words.
            Row(verticalAlignment = Alignment.CenterVertically) {
                androidx.compose.material3.Icon(
                    painterResource(R.drawable.ic_lucide_folder), null, Modifier.size(20.dp), tint = T.text2,
                )
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.sync_empty_title), style = MaterialTheme.typography.titleSmall, color = T.text)
            }
            Muted(stringResource(R.string.sync_empty_body))
            Muted(stringResource(R.string.sync_hint))
        } else {
            Muted(stringResource(R.string.sync_hint_short))
        }
        Core.syncPairs.forEachIndexed { i, p ->
            if (i > 0) HorizontalDivider(color = T.border)
            SyncPairRow(p)
        }
    }
}

@Composable
private fun modeLabel(mode: String): String = stringResource(
    when (mode) {
        "send" -> R.string.sync_mode_send
        "receive" -> R.string.sync_mode_receive
        else -> R.string.sync_mode_both
    },
)

/** What the pair is doing, in words. */
@Composable
private fun stateLine(p: SyncPairInfo, device: String): String = when (p.state) {
    "invited" -> stringResource(R.string.sync_state_invited)
    "pending" -> stringResource(R.string.sync_state_pending, device)
    "paused" -> stringResource(R.string.sync_state_paused)
    "error" -> stringResource(R.string.sync_state_error, p.error.orEmpty())
    "syncing" -> {
        val n = p.syncing.toInt().coerceAtLeast(1)
        pluralStringResource(R.plurals.sync_state_syncing, n, n)
    }
    "waiting" -> stringResource(R.string.sync_state_waiting, device)
    else -> stringResource(R.string.sync_state_in_sync)
}

/** The state as a small chip: icon and short words, coloured like the
 *  computer's badge (green in sync, amber waiting or paused, red problem). */
@Composable
private fun StateChip(p: SyncPairInfo, device: String, modifier: Modifier = Modifier) {
    val (icon, tint, fill) = when (p.state) {
        "error" -> Triple(R.drawable.ic_lucide_triangle_alert, T.danger, T.dangerSoft)
        "syncing" -> Triple(R.drawable.ic_lucide_refresh_cw, T.accent, T.accentSoft)
        "paused" -> Triple(R.drawable.ic_lucide_pause, T.warning, T.warningSoft)
        "invited", "pending", "waiting" -> Triple(R.drawable.ic_lucide_clock, T.warning, T.warningSoft)
        else -> Triple(R.drawable.ic_lucide_check, T.success, T.successSoft)
    }
    val text = when (p.state) {
        "error" -> stringResource(R.string.sync_badge_error)
        "pending", "waiting" -> stringResource(R.string.sync_badge_wait, device)
        else -> stateLine(p, device)
    }
    Row(
        modifier.background(fill, RoundedCornerShape(50)).padding(horizontal = 10.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        androidx.compose.material3.Icon(painterResource(icon), null, Modifier.size(14.dp), tint = tint)
        Spacer(Modifier.width(6.dp))
        Text(text, style = MaterialTheme.typography.labelMedium, color = T.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SyncPairRow(p: SyncPairInfo) {
    val ctx = LocalContext.current
    val toast = LocalToast.current
    val scope = rememberCoroutineScope()
    var confirming by remember(p.id) { mutableStateOf(false) }
    var choosing by remember(p.id) { mutableStateOf(false) }
    val device = Core.peerName(p.peer)
    val act = { block: suspend () -> Unit ->
        scope.launch {
            try { block() } catch (e: Exception) { toast(friendlyError(e)) }
        }
    }
    val accepted = stringResource(R.string.sync_accepted, p.name, device)
    val removed = stringResource(R.string.sync_removed, p.name)

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                p.name, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall, color = T.text,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            // One TalkBack stop with the full sentence, which is also announced.
            StateChip(p, device, Modifier.announce())
        }
        if (p.state == "error" && !p.error.isNullOrEmpty()) {
            Text(p.error.orEmpty(), style = MaterialTheme.typography.bodySmall, color = T.danger)
        }
        if (p.state == "waiting") Muted(stringResource(R.string.sync_wait_hint, device))
        if (p.state == "invited") {
            Muted(stringResource(R.string.sync_invited_line, device, modeLabel(p.mode)))
            if (!choosing) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PrimaryButton(stringResource(R.string.sync_accept), { choosing = true }, icon = R.drawable.ic_lucide_check)
                    GhostButton(stringResource(R.string.sync_decline), { act { Core.syncRemove(p.id) } }, icon = R.drawable.ic_lucide_x)
                }
            } else {
                Muted(stringResource(R.string.sync_where))
                val main = remember(p.id) { SyncFolders.destination(ctx, p.name) }
                val own = remember(p.id) { SyncFolders.destination(ctx, p.name, appOnly = true) }
                val accept = { dir: java.io.File ->
                    act {
                        Core.syncAccept(p.id, dir.absolutePath)
                        choosing = false
                        toast(accepted)
                    }
                }
                val publicOk = remember(p.id) { SyncFolders.publicPossible }
                if (publicOk) {
                    SoftButton(
                        stringResource(R.string.sync_where_downloads_easy) + " · " + stringResource(R.string.sync_where_recommended),
                        { accept(main) }, Modifier.fillMaxWidth(), icon = R.drawable.ic_lucide_folder,
                    )
                    Text(
                        main.absolutePath.substringAfter("/0/", main.absolutePath),
                        style = MaterialTheme.typography.bodySmall, color = T.text2, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                    SoftButton(stringResource(R.string.sync_where_private), { accept(own) }, Modifier.fillMaxWidth(), icon = R.drawable.ic_lucide_folder)
                } else {
                    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) Muted(stringResource(R.string.sync_where_app_only))
                    SoftButton(stringResource(R.string.sync_where_private), { accept(main) }, Modifier.fillMaxWidth(), icon = R.drawable.ic_lucide_folder)
                }
                Muted(stringResource(R.string.sync_where_hint))
                GhostButton(stringResource(R.string.cancel), { choosing = false }, small = true)
            }
        } else {
            if (p.path.isNotEmpty()) {
                Text(
                    p.path, style = MaterialTheme.typography.bodySmall, color = T.text2,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            }
            Muted(details(p))
            if (p.conflicts.toInt() > 0) Muted(stringResource(R.string.sync_conflicts_hint))
            if (p.skipped.toInt() > 0) Muted(stringResource(R.string.sync_skipped_hint))
            val renamed = p.renamed.toInt()
            if (renamed > 0) {
                Muted(pluralStringResource(R.plurals.sync_renamed, renamed, renamed))
                Muted(stringResource(R.string.sync_renamed_hint))
            }
            val started = stringResource(R.string.sync_now_started)
            val noOpen = stringResource(R.string.sync_open_failed, p.path)
            if (!confirming) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (p.state != "pending") {
                        GhostButton(
                            stringResource(if (p.paused) R.string.sync_resume else R.string.sync_pause),
                            { act { Core.syncPause(p.id, !p.paused) } }, small = true,
                            icon = if (p.paused) R.drawable.ic_lucide_play else R.drawable.ic_lucide_pause,
                        )
                        if (!p.paused) {
                            GhostButton(
                                stringResource(R.string.sync_now),
                                { act { Core.syncNow(p.id); toast(started) } }, small = true,
                                icon = R.drawable.ic_lucide_refresh_cw,
                            )
                        }
                        GhostButton(
                            stringResource(R.string.sync_open),
                            { if (!SyncFolders.openFolder(ctx, p.path)) toast(noOpen) }, small = true,
                            icon = R.drawable.ic_lucide_folder_open,
                        )
                    }
                    GhostButton(
                        stringResource(R.string.sync_remove), { confirming = true }, small = true,
                        icon = R.drawable.ic_lucide_trash_2, danger = true,
                    )
                }
            } else {
                Muted(stringResource(R.string.sync_remove_confirm, p.name, device))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    // The safe choice is the main button; Remove is the quiet red one.
                    PrimaryButton(stringResource(R.string.cancel), { confirming = false }, icon = R.drawable.ic_lucide_x)
                    GhostButton(
                        stringResource(R.string.sync_remove),
                        {
                            act {
                                Core.syncRemove(p.id)
                                confirming = false
                                toast(removed)
                            }
                        },
                        icon = R.drawable.ic_lucide_trash_2, danger = true,
                    )
                }
            }
        }
    }
}

/** "Both ways · 12 files · 1 conflict copy · in sync 2 min ago". */
@Composable
private fun details(p: SyncPairInfo): String {
    val parts = mutableListOf(modeLabel(p.mode))
    val files = p.files.toInt()
    if (files > 0) parts += pluralStringResource(R.plurals.sync_files, files, files)
    val conflicts = p.conflicts.toInt()
    if (conflicts > 0) parts += pluralStringResource(R.plurals.sync_conflicts, conflicts, conflicts)
    val skipped = p.skipped.toInt()
    if (skipped > 0) parts += pluralStringResource(R.plurals.sync_skipped, skipped, skipped)
    if (p.lastSynced > 0u) parts += stringResource(R.string.sync_last_synced, timeAgo(p.lastSynced.toLong() * 1000))
    return parts.joinToString(" · ")
}
