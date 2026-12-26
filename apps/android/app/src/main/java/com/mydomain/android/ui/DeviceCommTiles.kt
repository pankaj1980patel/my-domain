package com.mydomain.android.ui

import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.TextButton
import java.util.Locale
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.derivedStateOf
import android.content.Context
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.activity.compose.BackHandler
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.DropdownMenu
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.lazy.LazyListScope
import com.mydomain.android.ChatNotifs
import androidx.compose.runtime.DisposableEffect
import com.mydomain.android.core.DeviceIconShapes
import com.mydomain.android.core.DeviceKinds
import com.mydomain.android.core.DeviceLabels
import androidx.compose.ui.platform.LocalContext
import android.net.Uri
import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import org.json.JSONObject
import com.mydomain.android.core.DeviceStatus
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import java.util.Calendar
import java.util.Date
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.mydomain.android.ComputerNotifs
import com.mydomain.android.PhoneAudio
import com.mydomain.android.R
import com.mydomain.android.core.ChatHistory
import com.mydomain.android.core.ChatMessage
import com.mydomain.android.core.ChatPage
import com.mydomain.android.core.ChatSeen
import com.mydomain.android.core.ChatStatus
import com.mydomain.android.core.ClipLog
import com.mydomain.android.core.Core
import com.mydomain.android.core.LinkState
import com.mydomain.android.core.friendlyError
import com.mydomain.android.core.linkStateOf
import com.mydomain.android.core.progressLabel
import kotlinx.coroutines.launch
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.runtime.snapshotFlow

// The device features' Messages and Clipboard tiles (DeviceTiles.kt lists them).

/** Saved messages a chat shows at first, and adds per step back. */
private const val CHAT_PAGE = 100

/** The chat with [node] as a whole screen (the Messages feature);
 *  [found]: a message a search opened (marked, scrolled to). */
@Composable
internal fun ChatTile(node: String, found: Long? = null) {
    val toast = LocalToast.current
    val scope = rememberCoroutineScope()
    var text by rememberSaveable(node) { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    // The newest [CHAT_PAGE] saved messages ([ChatHistory]), [CHAT_PAGE]
    // more per "Show older messages".
    var shown by remember(node) { mutableIntStateOf(CHAT_PAGE) }
    val keep = ChatHistory.enabled
    val saved = if (keep) ChatHistory.page(node, null, shown) else ChatPage(emptyList(), false, 0)
    val live = Core.messages.filter { it.node == node }
    // This session's bubbles carry the live state; a saved copy of one is left out.
    val liveIds = live.mapNotNull { it.msgId }.toHashSet()
    val older = saved.entries.filter { it.id !in liveIds }.map {
        ChatMessage(
            it.bubble, it.node, it.incoming, it.text, it.at, it.id,
            delivered = it.status == ChatStatus.Delivered,
            failed = it.status == ChatStatus.Failed,
            fromHistory = true,
            cut = it.truncated,
        )
    }
    // "Clear" waiting on its Undo: what it will remove is hidden already.
    val clearKey = "chat:$node"
    val merged = (older + live).filter { !PendingClears.hides(clearKey, it.ts) }.sortedBy { it.ts }
    val thread = merged.takeLast(if (keep) shown else 50)
    val undo = LocalUndo.current
    val cleared = stringResource(R.string.chat_cleared)
    val undoLabel = stringResource(R.string.notes_undo)
    val more = keep && !PendingClears.pending(clearKey) && (saved.more || merged.size > shown)

    // On screen: no notification for this chat, and the one shown goes.
    val notifCtx = LocalContext.current
    @Suppress("DEPRECATION")
    val lifecycle = androidx.compose.ui.platform.LocalLifecycleOwner.current.lifecycle
    DisposableEffect(node, lifecycle) {
        Core.chatOnScreen = node
        ChatNotifs.seen(notifCtx, node)
        ChatSeen.mark(node)
        // Back to the app with this chat open: what came meanwhile is seen.
        val back = androidx.lifecycle.LifecycleEventObserver { _, e ->
            if (e == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                ChatNotifs.seen(notifCtx, node)
                ChatSeen.mark(node)
            }
        }
        lifecycle.addObserver(back)
        onDispose {
            lifecycle.removeObserver(back)
            if (Core.chatOnScreen == node) Core.chatOnScreen = null
        }
    }
    // One key per bubble; a clash (saved and live ids) still gets its own.
    val keys = remember(thread) {
        val seen = HashSet<String>()
        thread.map { m ->
            var k = m.id.toString()
            while (!seen.add(k)) k += "+"
            k
        }
    }
    val state = rememberLazyListState()
    val lastTs = thread.lastOrNull()?.ts
    var jumped by remember(node, found) { mutableStateOf(false) }
    // Opens at the newest message (or the one a search found, once); a
    // new one scrolls into view.
    // One that comes in while older ones are being read doesn't pull the
    // reader down: "New message" offers the way instead.
    var newBelow by remember(node) { mutableStateOf(false) }
    LaunchedEffect(node, lastTs, thread.size > 0) {
        if (thread.isEmpty()) return@LaunchedEffect
        val lead = if (more) 1 else 0
        val first = !jumped
        val at = if (found != null && !jumped) thread.indexOfFirst { it.id == found } else -1
        jumped = true
        val info = state.layoutInfo
        val nearEnd = (info.visibleItemsInfo.lastOrNull()?.index ?: Int.MAX_VALUE) >= info.totalItemsCount - 4
        if (first || at >= 0 || nearEnd || !thread.last().incoming) {
            state.scrollToItem(if (at >= 0) at + lead else thread.size - 1 + lead)
            newBelow = false
        } else {
            newBelow = true
        }
    }
    LaunchedEffect(state.canScrollForward) { if (!state.canScrollForward) newBelow = false }
    // The keyboard (or a growing input) shrinks the list: at the newest, stay there.
    LaunchedEffect(state) {
        var height = 0
        var atEnd = true
        snapshotFlow { state.layoutInfo.viewportSize.height to !state.canScrollForward }.collect { (h, end) ->
            val shrunk = height - h
            height = h
            if (shrunk > 0 && atEnd) state.scrollBy(shrunk.toFloat()) else atEnd = end
        }
    }
    // Arriving while on screen: read as it comes.
    LaunchedEffect(node, lastTs) { if (Core.visible) ChatSeen.mark(node) }
    val live1 = linkStateOf(node)
    val offline = live1 != LinkState.Direct && live1 != LinkState.Relay
    val ctx = LocalContext.current
    val timeFmt = remember { android.text.format.DateFormat.getTimeFormat(ctx) }
    // The whole screen: the thread scrolls, the input stays at the bottom.
    Column(Modifier.fillMaxSize()) {
        if (thread.isNotEmpty()) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), horizontalArrangement = Arrangement.End) {
                // "Clear", small and away from the input: a trash icon with its word.
                TextButton({ PendingClears.ask(undo, clearKey, cleared, undoLabel) { Core.clearChat(node) } }, Modifier.heightIn(min = 40.dp)) {
                    LIcon(R.drawable.ic_lucide_trash_2, T.text2, 16.dp)
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.chat_clear), color = T.text2, style = MaterialTheme.typography.labelMedium)
                }
            }
        }
        Box(Modifier.weight(1f).fillMaxWidth()) {
        LazyColumn(
            Modifier.fillMaxSize(),
            state = state,
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            if (thread.isEmpty()) {
                item {
                    Muted(stringResource(R.string.chat_empty), Modifier.fillMaxWidth().padding(vertical = 8.dp), center = true)
                    if (offline) Muted(stringResource(R.string.chat_empty_offline), Modifier.fillMaxWidth().padding(vertical = 4.dp), center = true)
                }
            }
            if (more) {
                item(key = "more") {
                    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                        GhostButton(stringResource(R.string.chat_older), { shown += CHAT_PAGE }, small = true)
                    }
                }
            }
            items(thread.size, key = { keys[it] }) { i ->
                val m = thread[i]
                val prev = thread.getOrNull(i - 1)
                // A chip when the day changes; a run is the same sender within 5 minutes,
                // its first bubble has the tail and the rest sit closer.
                val newDay = prev == null || chatDayKey(prev.ts) != chatDayKey(m.ts)
                val first = newDay || prev == null || prev.incoming != m.incoming || m.ts - prev.ts > 5 * 60_000L
                Column(Modifier.fillMaxWidth()) {
                    if (newDay) ChatDayChip(chatDayLabel(ctx, m.ts))
                    val waiting = m.queued && m.pending
                    val way = stringResource(if (m.incoming) R.string.transfers_dir_received else R.string.transfers_dir_sent)
                    val big = 16.dp
                    val tail = 4.dp
                    val shape = if (m.incoming) RoundedCornerShape(if (first) tail else big, big, big, big)
                    else RoundedCornerShape(big, if (first) tail else big, big, big)
                    val ink = if (m.incoming) T.text else T.onPrimary
                    BoxWithConstraints(Modifier.fillMaxWidth().padding(top = if (first && i > 0 && !newDay) 6.dp else 0.dp)) {
                        // Long messages wrap at about 75% of the width.
                        Column(
                            // One stop per message, saying which way it went.
                            Modifier.semantics(mergeDescendants = true) { stateDescription = way }
                                .foundMark(m.id == found)
                                .align(if (m.incoming) Alignment.CenterStart else Alignment.CenterEnd)
                                .widthIn(max = maxWidth * 0.75f)
                                .alpha(if (waiting) 0.7f else 1f)
                                .background(if (m.incoming) { T.surface2 } else { T.primary }, shape)
                                .padding(start = 12.dp, end = 10.dp, top = 7.dp, bottom = 4.dp),
                        ) {
                            // A long one is cut to a few lines, "Show more" opens it.
                            val long = m.text.length > 800 || m.text.count { it == '\n' } > 14
                            var open by remember(m.id) { mutableStateOf(false) }
                            // Long-press selects, with the system's Copy.
                            androidx.compose.foundation.text.selection.SelectionContainer {
                                Text(
                                    m.text, color = ink, style = MaterialTheme.typography.bodyMedium,
                                    maxLines = if (long && !open) 12 else Int.MAX_VALUE, overflow = TextOverflow.Ellipsis,
                                )
                            }
                            if (long) {
                                TextButton({ open = !open }, Modifier.heightIn(min = 36.dp)) {
                                    Text(stringResource(if (open) R.string.chat_show_less else R.string.chat_show_more), color = ink, style = MaterialTheme.typography.labelMedium)
                                }
                            }
                            if (m.cut) {
                                Text(stringResource(R.string.chat_cut), color = ink.copy(alpha = 0.8f), style = MaterialTheme.typography.labelMedium)
                            }
                            if (waiting) {
                                Text(stringResource(R.string.chat_sends_when_connected), color = ink, style = MaterialTheme.typography.labelMedium)
                            }
                            if (m.failed) {
                                // An icon and the words (not only a colour), on a light chip.
                                Row(
                                    Modifier.background(T.surface, RoundedCornerShape(10.dp)).padding(horizontal = 8.dp, vertical = 3.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    LIcon(R.drawable.ic_lucide_triangle_alert, T.danger, 14.dp)
                                    Spacer(Modifier.width(4.dp))
                                    Text(stringResource(R.string.chat_failed), color = T.danger, style = MaterialTheme.typography.labelMedium)
                                }
                                if (!m.incoming && !m.cut && m.msgId != null) {
                                    TextButton(
                                        { scope.launch { try { Core.sendMessage(node, m.text, m.msgId) } catch (e: Exception) { toast(friendlyError(e)) } } },
                                        Modifier.heightIn(min = 40.dp),
                                    ) {
                                        LIcon(R.drawable.ic_lucide_refresh_cw, ink, 16.dp)
                                        Spacer(Modifier.width(6.dp))
                                        Text(stringResource(R.string.chat_retry), color = ink, style = MaterialTheme.typography.labelLarge)
                                    }
                                }
                            }
                            // Time at the bottom right, with the delivery tick on ours: a clock
                            // while it waits, one tick sent, two once the device confirmed it.
                            // There is no read receipt in the data, so no "read" state.
                            Row(Modifier.align(Alignment.End), verticalAlignment = Alignment.CenterVertically) {
                                Text(timeFmt.format(Date(m.ts)), color = ink.copy(alpha = 0.7f), style = MaterialTheme.typography.labelSmall)
                                if (!m.incoming && !m.failed) {
                                    val (icon, label) = when {
                                        m.delivered -> R.drawable.ic_lucide_check_check to R.string.chat_delivered
                                        m.pending && m.queued -> R.drawable.ic_lucide_clock to R.string.chat_sends_when_connected
                                        m.pending -> R.drawable.ic_lucide_clock to R.string.chat_sending
                                        else -> R.drawable.ic_lucide_check to R.string.chat_sent
                                    }
                                    Spacer(Modifier.width(3.dp))
                                    LIcon(icon, ink.copy(alpha = 0.7f), 14.dp, stringResource(label))
                                }
                            }
                        }
                    }
                }
            }
            if (keep) item(key = "kept") { Muted(stringResource(R.string.chat_kept)) }
        }
        if (newBelow) {
            Row(
                Modifier.align(Alignment.BottomCenter).padding(bottom = 8.dp)
                    .background(T.primary, RoundedCornerShape(20.dp))
                    .clickable { scope.launch { state.animateScrollToItem(state.layoutInfo.totalItemsCount - 1) } }
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                LIcon(R.drawable.ic_lucide_arrow_down, T.onPrimary, 16.dp)
                Spacer(Modifier.width(6.dp))
                Text(stringResource(R.string.chat_new_message), color = T.onPrimary, style = MaterialTheme.typography.labelLarge)
            }
        }
        }
        if (offline && thread.isNotEmpty()) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                LIcon(R.drawable.ic_lucide_clock, T.text2, 14.dp)
                Spacer(Modifier.width(6.dp))
                Text(stringResource(R.string.chat_offline_note), color = T.text2, style = MaterialTheme.typography.labelMedium)
            }
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.Bottom) {
            // A rounded pill that grows to a few lines.
            OutlinedTextField(
                text, { if (it.length <= 250_000) text = it }, Modifier.weight(1f).focusHalo(24.dp),
                placeholder = { Text(stringResource(R.string.chat_hint)) },
                maxLines = 5,
                shape = RoundedCornerShape(24.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = focusEdge, unfocusedBorderColor = T.controlBorder,
                    cursorColor = T.accent,
                    focusedContainerColor = focusFill, unfocusedContainerColor = T.surface2,
                    focusedTextColor = T.text, unfocusedTextColor = T.text,
                    focusedPlaceholderColor = T.text3, unfocusedPlaceholderColor = T.text3,
                ),
            )
            Spacer(Modifier.width(8.dp))
            // Send: a round icon button, active only with text.
            val canSend = !busy && text.isNotBlank()
            FilledIconButton(
                onClick = {
                    val t = text.trim()
                    if (t.isNotEmpty()) {
                        // The bubble holds the text from here (with "Try again" if
                        // it fails), so the box is free for the next one.
                        text = ""
                        scope.launch {
                            try { Core.sendMessage(node, t) } catch (e: Exception) { toast(friendlyError(e)) }
                        }
                    }
                },
                enabled = canSend,
                modifier = Modifier.size(48.dp),
                colors = IconButtonDefaults.filledIconButtonColors(
                    containerColor = T.primary, contentColor = T.onPrimary,
                    disabledContainerColor = T.surface2, disabledContentColor = T.text3,
                ),
            ) { LIcon(R.drawable.ic_lucide_send, if (canSend) T.onPrimary else T.text3, 20.dp, stringResource(R.string.send)) }
        }
    }
}

private fun chatDayKey(ts: Long): Long {
    val c = Calendar.getInstance().apply { timeInMillis = ts }
    return c.get(Calendar.YEAR) * 1000L + c.get(Calendar.DAY_OF_YEAR)
}

/** Today, Yesterday, or the date, for the chip between days. */
private fun chatDayLabel(ctx: Context, ts: Long): String {
    val now = System.currentTimeMillis()
    return when (chatDayKey(ts)) {
        chatDayKey(now) -> ctx.getString(R.string.activity_today)
        chatDayKey(now - 24 * 3600 * 1000L) -> ctx.getString(R.string.activity_yesterday)
        else -> android.text.format.DateFormat.getMediumDateFormat(ctx).format(Date(ts))
    }
}

/** The small centred pill that names a day in the thread. */
@Composable
private fun ChatDayChip(label: String) {
    Box(Modifier.fillMaxWidth().padding(top = 10.dp, bottom = 4.dp), contentAlignment = Alignment.Center) {
        Text(
            label, color = T.text2, style = MaterialTheme.typography.labelMedium,
            modifier = Modifier.background(T.surface2, RoundedCornerShape(50)).padding(horizontal = 12.dp, vertical = 3.dp),
        )
    }
}

@Composable
internal fun ClipboardTile(node: String) {
    val toast = LocalToast.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    val asked = stringResource(R.string.clipboard_asked)
    Tile(title = stringResource(R.string.clipboard_title)) {
        Muted(stringResource(R.string.clipboard_body))
        SoftButton(stringResource(if (busy) R.string.clipboard_getting else R.string.clipboard_get), {
            busy = true
            scope.launch {
                try { Core.pullClipboard(node); toast(asked) } catch (e: Exception) { toast(friendlyError(e)) } finally { busy = false }
            }
        }, Modifier.fillMaxWidth(), enabled = !busy, icon = R.drawable.ic_lucide_clipboard_paste)
        val ctx = androidx.compose.ui.platform.LocalContext.current
        val textSent = stringResource(R.string.clipboard_text_sent)
        val noText = stringResource(R.string.qs_nothing_copied)
        SoftButton(stringResource(R.string.clipboard_send_text), {
            scope.launch {
                try {
                    if (Core.sendClipboardText(ctx, node) != null) toast(textSent) else toast(noText)
                } catch (e: Exception) { toast(friendlyError(e)) }
            }
        }, Modifier.fillMaxWidth(), icon = R.drawable.ic_lucide_send)
        val pictureSent = stringResource(R.string.clipboard_picture_sent)
        val noPicture = stringResource(R.string.clipboard_no_picture)
        var sendingPicture by remember { mutableStateOf(false) }
        SoftButton(stringResource(if (sendingPicture) R.string.clipboard_sending else R.string.clipboard_send_picture), {
            sendingPicture = true
            scope.launch {
                try {
                    if (Core.sendClipboardImage(ctx, node)) toast(pictureSent) else toast(noPicture)
                } catch (e: Throwable) { toast(friendlyError(e)) } finally { sendingPicture = false }
            }
        }, Modifier.fillMaxWidth(), enabled = !sendingPicture, icon = R.drawable.ic_lucide_image)
        ClipSyncSwitch(stringResource(R.string.clipboard_sync))
        // One list: the kept history has its own tile; this short one only
        // shows while that history is off.
        if (!ClipLog.enabled) ClipHistory()
    }
}

/** [PendingClears] key of the recent clipboard values. */
private const val RECENT_CLIPS = "recent-clips"

/** Recent clipboard values (memory only), each with a Copy button. */
@Composable
private fun ClipHistory() {
    val toast = LocalToast.current
    val copied = stringResource(R.string.clipboard_copied)
    val undo = LocalUndo.current
    val cleared = stringResource(R.string.clipboard_recent_cleared)
    val undoLabel = stringResource(R.string.notes_undo)
    val recent = Core.clipHistory.filter { !PendingClears.hides(RECENT_CLIPS, it.ts) }.take(8)
    if (recent.isEmpty()) return
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            stringResource(R.string.clipboard_recent), style = MaterialTheme.typography.labelLarge, color = T.text,
            modifier = Modifier.weight(1f).semantics { heading() },
        )
        GhostButton(stringResource(R.string.clipboard_clear), {
            PendingClears.ask(undo, RECENT_CLIPS, cleared, undoLabel) { Core.clearClipHistory() }
        }, small = true)
    }
    recent.forEach { e ->
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).semantics(mergeDescendants = true) {}) {
                Text(e.text, style = MaterialTheme.typography.bodyMedium, color = T.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    if (e.source == null) stringResource(R.string.clipboard_from_this_phone) else Core.peerName(e.source),
                    style = MaterialTheme.typography.labelMedium, color = T.text2, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.width(8.dp))
            GhostButton(stringResource(R.string.clipboard_copy), {
                runCatching { Core.copyFromHistory(e) }.onSuccess { toast(copied) }.onFailure { toast(friendlyError(it)) }
            }, small = true)
        }
    }
    Muted(stringResource(R.string.clipboard_recent_hint))
}

/** A computer's own notifications on this phone ([ComputerNotifs]): on
 *  unless turned off here; [sharing] is the computer's own switch. */
@Composable
internal fun ComputerNotifsTile(node: String, name: String, sharing: Boolean) {
    val ctx = LocalContext.current
    var on by remember(node) { mutableStateOf(ComputerNotifs.isOn(ctx, node)) }
    Tile(title = stringResource(R.string.computer_notifs_title)) {
        Muted(stringResource(R.string.computer_notifs_body, name))
        SwitchRow(stringResource(R.string.computer_notifs_switch), on) {
            on = it
            ComputerNotifs.setOn(ctx, node, it)
        }
        if (!sharing) Muted(stringResource(R.string.computer_notifs_off_there, name))
    }
}

@Composable
internal fun NotifyTile() {
    val toast = LocalToast.current
    val scope = rememberCoroutineScope()
    var title by remember { mutableStateOf("") }
    var body by remember { mutableStateOf("") }
    var sending by remember { mutableStateOf(false) }
    val sent = stringResource(R.string.notify_sent)
    Tile(title = stringResource(R.string.notify_title)) {
        Field(title, { title = it }, stringResource(R.string.notify_field_title))
        Field(body, { body = it }, stringResource(R.string.notify_field_message))
        SoftButton(stringResource(R.string.notify_send_all), {
            val t = title.trim()
            sending = true
            scope.launch {
                try { Core.shareNotification(t, body.trim()); title = ""; body = ""; toast(sent) } catch (e: Exception) { toast(friendlyError(e)) } finally { sending = false }
            }
        }, Modifier.fillMaxWidth(), enabled = title.isNotBlank() && !sending)
    }
}

@Composable
internal fun AppsTile(node: String) {
    val toast = LocalToast.current
    val scope = rememberCoroutineScope()
    var q by remember { mutableStateOf("") }
    val data = Core.apps[node]
    Tile(title = stringResource(R.string.apps_title)) {
        Muted(stringResource(R.string.apps_body))
        if (data == null) {
            SoftButton(stringResource(R.string.apps_show), {
                scope.launch { try { Core.requestApps(node) } catch (e: Exception) { toast(friendlyError(e)) } }
            })
        } else {
            Field(q, { q = it }, stringResource(R.string.apps_search))
            val shown = data.apps.filter { it.label.contains(q, ignoreCase = true) }.take(50)
            if (shown.isEmpty()) Muted(stringResource(R.string.apps_none))
            shown.forEach { a ->
                SwitchRow(a.label, a.pkg in data.subscribed) {
                    scope.launch { try { Core.toggleApp(node, a.pkg) } catch (e: Exception) { toast(friendlyError(e)) } }
                }
            }
        }
    }
}
