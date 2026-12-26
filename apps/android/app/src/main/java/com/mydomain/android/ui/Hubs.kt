package com.mydomain.android.ui

import androidx.compose.ui.draw.alpha
import androidx.compose.material3.IconButton
import com.mydomain.android.core.isLive
import com.mydomain.android.core.linkStateOf
import androidx.compose.material3.Badge
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.mydomain.android.PhoneAutomations
import com.mydomain.android.R
import com.mydomain.android.core.ActivityLog
import com.mydomain.android.core.ActivityQuery
import com.mydomain.android.core.ActivityRow
import com.mydomain.android.core.ChatHistory
import com.mydomain.android.core.Core
import com.mydomain.android.core.Health
import com.mydomain.android.core.Notes
import com.mydomain.android.core.ReadLater
import com.mydomain.android.core.Timers
import com.mydomain.android.core.TransferLog
import com.mydomain.android.core.timeAgo
import androidx.compose.runtime.key

// The redesign's tab and hub screens: Devices (a tab), More (a tab), and the
// hubs More opens: Files & transfers, and Messages & notifications. Each
// only gathers screens and tiles that already exist.

/** Devices: All / Online / Offline, a row per device (art, name, battery,
 *  status). "Add a device" is the shell's button ([AddDeviceSheet]). Pull
 *  down to refresh. */
@Composable
fun DevicesScreen(onOpen: (String) -> Unit, state: LazyListState = rememberLazyListState()) {
    var filter by rememberSaveable { mutableStateOf("all") }
    val all = sortedPeers()
    val online = all.filter { isOnline(it) }
    val offline = all.filter { !isOnline(it) }
    val list = when (if (all.size > 6) filter else "all") {
        "online" -> online
        "offline" -> offline
        else -> all
    }
    FollowLinksMap()
    RefreshDevices {
        LazyColumn(
            Modifier.fillMaxSize(), state = state,
            // Room at the end for the "Add a device" button.
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 96.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // The filter only earns its place with a long list.
            if (all.size > 6) item {
                Pills(
                    listOf(
                        Pill("all", stringResource(R.string.devices_all, all.size)),
                        Pill("online", stringResource(R.string.devices_online, online.size)),
                        Pill("offline", stringResource(R.string.devices_offline, offline.size)),
                    ),
                    filter, { filter = it }, role = Role.RadioButton,
                )
            }
            if (all.isEmpty()) {
                if (Core.peersLoaded) {
                    item { EmptyState(stringResource(R.string.home_empty_title), stringResource(R.string.home_empty_body)) }
                } else {
                    // Still reading the list: placeholder rows.
                    item(key = "skeleton") { DeviceSkeleton(rows = 4) }
                }
            } else if (list.isEmpty()) {
                item { Muted(stringResource(R.string.devices_none_here), Modifier.padding(8.dp)) }
            } else {
                item {
                    SoftCard(padding = PaddingValues(4.dp)) {
                        list.forEach { n -> key(n) { DeviceListRow(n) { onOpen(n) } } }
                    }
                }
            }
        }
    }
}

/** "Add a device": the join invite (QR code and code) in a bottom sheet;
 *  Back or a swipe closes it, which withdraws the invite. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AddDeviceSheet(onClose: () -> Unit) {
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(onDismissRequest = onClose, sheetState = sheet, containerColor = T.bar) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp).navigationBarsPadding()
                .padding(bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            CardTitle(stringResource(R.string.join_add_device))
            AddDevicePanel(onClose = onClose)
        }
    }
}

/** Where More's rows go. */
enum class MoreItem { Search, Files, Messages, Workspace, Automations, ConnHealth, Help }

/** Where the Workspace hub's rows go. */
enum class WorkItem { Notes, Timers, ReadLater }

/** More: seven rows with a chevron. Notes, Timers and Read later are under
 *  Workspace; the links map and the health check under Connections &
 *  health (red, read out, while the check has something red: the one
 *  place it shows, with the dot on the More tab). Settings is the top
 *  bar's gear; Help is the last row and behind every screen's "?". */
@Composable
fun MoreScreen(state: LazyListState = rememberLazyListState(), onItem: (MoreItem) -> Unit) {
    val activeTransfers = TransferLog.list.count { !it.finished }
    val rules = PhoneAutomations.items.size
    val bad = Health.bad
    LazyColumn(Modifier.fillMaxSize(), state = state, contentPadding = ScreenPadding, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            RowGroup {
                NavRow(
                    R.drawable.ic_lucide_search, Hues.plain, stringResource(R.string.more_search),
                    stringResource(R.string.more_search_sub), onClick = { onItem(MoreItem.Search) },
                )
                NavRow(
                    R.drawable.ic_lucide_arrow_left_right, Hues.files, stringResource(R.string.more_files),
                    if (activeTransfers > 0) pluralStringResource(R.plurals.transfers_under_way, activeTransfers, activeTransfers)
                    else stringResource(R.string.more_files_sub),
                    onClick = { onItem(MoreItem.Files) },
                )
                NavRow(
                    R.drawable.ic_lucide_message_circle, Hues.messages, stringResource(R.string.more_messages),
                    stringResource(R.string.more_messages_sub), onClick = { onItem(MoreItem.Messages) },
                )
                NavRow(
                    R.drawable.ic_lucide_sticky_note, Hues.plain, stringResource(R.string.more_workspace),
                    workspaceLine(), onClick = { onItem(MoreItem.Workspace) },
                )
                NavRow(
                    R.drawable.ic_lucide_zap, Hues.tools, stringResource(R.string.automations_title),
                    if (rules > 0) pluralStringResource(R.plurals.more_rules_count, rules, rules) else stringResource(R.string.more_automations_sub),
                    onClick = { onItem(MoreItem.Automations) },
                )
                HealthNavRow(
                    R.drawable.ic_lucide_network, stringResource(R.string.more_conn_health),
                    stringResource(R.string.more_conn_health_sub), bad,
                ) { onItem(MoreItem.ConnHealth) }
                NavRow(
                    R.drawable.ic_lucide_circle_help, Hues.plain, stringResource(R.string.help_title),
                    stringResource(R.string.more_help_sub), onClick = { onItem(MoreItem.Help) },
                )
            }
        }
    }
}

/** Workspace's line under its name: what's running or waiting, else
 *  what's in it. */
@Composable
private fun workspaceLine(): String {
    val running = Timers.sorted().count { it.state == "running" }
    val unread = ReadLater.unread()
    return when {
        running > 0 -> pluralStringResource(R.plurals.timers_running, running, running)
        unread > 0 -> pluralStringResource(R.plurals.read_later_unread_count, unread, unread)
        else -> stringResource(R.string.more_workspace_sub)
    }
}

/** A row that turns red (a shield, the count read out, a badge) while the
 *  health check has [bad] things to fix. */
@Composable
private fun HealthNavRow(icon: Int, title: String, sub: String, bad: Int, onClick: () -> Unit) {
    val state = if (bad > 0) pluralStringResource(R.plurals.health_needs_fixing, bad, bad) else null
    NavRow(
        if (bad > 0) R.drawable.ic_lucide_shield else icon,
        if (bad > 0) Hues.danger else Hues.plain, title, state ?: sub,
        onClick = onClick, state = state,
        trailing = {
            if (bad > 0) {
                Badge(containerColor = T.danger)
                Spacer(Modifier.width(8.dp))
            }
            Chevron()
        },
    )
}

/** Workspace: Notes, Timers and Read later. */
@Composable
fun WorkspaceScreen(onBack: () -> Unit, onItem: (WorkItem) -> Unit) {
    val notes = Notes.byId.size
    val unread = ReadLater.unread()
    val running = Timers.sorted().count { it.state == "running" }
    Column(Modifier.fillMaxSize()) {
        BackBar(stringResource(R.string.more_workspace), onBack)
        LazyColumn(Modifier.fillMaxSize(), contentPadding = ScreenPadding, verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item {
                RowGroup {
                    NavRow(
                        R.drawable.ic_lucide_sticky_note, Hues.plain, stringResource(R.string.notes_title),
                        if (notes > 0) pluralStringResource(R.plurals.more_notes_count, notes, notes) else stringResource(R.string.notes_subtitle),
                        onClick = { onItem(WorkItem.Notes) },
                    )
                    NavRow(
                        R.drawable.ic_lucide_timer, Hues.plain, stringResource(R.string.timers_title),
                        if (running > 0) pluralStringResource(R.plurals.timers_running, running, running) else stringResource(R.string.timers_entry_hint),
                        onClick = { onItem(WorkItem.Timers) },
                    )
                    NavRow(
                        R.drawable.ic_lucide_bookmark, Hues.plain, stringResource(R.string.read_later_title),
                        if (unread > 0) pluralStringResource(R.plurals.read_later_unread_count, unread, unread) else stringResource(R.string.more_read_later_sub),
                        onClick = { onItem(WorkItem.ReadLater) },
                    )
                }
            }
        }
    }
}

/** Connections & health: the links map and the health check. */
@Composable
fun ConnHealthScreen(onBack: () -> Unit, onMap: () -> Unit, onHealth: () -> Unit) {
    Column(Modifier.fillMaxSize()) {
        BackBar(stringResource(R.string.more_conn_health), onBack)
        LazyColumn(Modifier.fillMaxSize(), contentPadding = ScreenPadding, verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item {
                RowGroup {
                    NavRow(
                        R.drawable.ic_lucide_network, Hues.plain, stringResource(R.string.more_connections),
                        stringResource(R.string.map_entry_body), onClick = onMap,
                    )
                    HealthNavRow(
                        R.drawable.ic_lucide_shield_check, stringResource(R.string.more_security_health),
                        stringResource(R.string.more_health_sub), Health.bad, onHealth,
                    )
                }
            }
        }
    }
}

/** The Files hub's tabs. */
enum class FilesTab(val key: String) { Files("files"), Transfers("transfers"), Sync("sync") }

/** Files & transfers: send to a device or browse its folders (Files), every
 *  transfer (Transfers), and synced folders (Sync, the same tile as in
 *  Settings). */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
fun FilesHubScreen(
    tab: FilesTab,
    onTab: (FilesTab) -> Unit,
    onBack: () -> Unit,
    onOpenDevice: (String, String?) -> Unit,
    foundTransfer: String? = null,
) {
    var target by remember { mutableStateOf<String?>(null) }
    val send = rememberFileSender { target }
    val canSendFolder = rememberHasPicker(android.content.Intent.ACTION_OPEN_DOCUMENT_TREE)
    val sending = stringResource(R.string.dev_sending)
    Column(Modifier.fillMaxSize()) {
        BackBar(stringResource(R.string.more_files), onBack)
        Pills(
            listOf(
                Pill(FilesTab.Files, stringResource(R.string.files_title), R.drawable.ic_lucide_folder),
                Pill(FilesTab.Transfers, stringResource(R.string.transfers_title), R.drawable.ic_lucide_arrow_left_right),
                Pill(FilesTab.Sync, stringResource(R.string.files_tab_sync), R.drawable.ic_lucide_refresh_cw),
            ),
            tab, onTab, Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
        )
        when (tab) {
            FilesTab.Transfers -> TransfersScreen(onOpenDevice = { onOpenDevice(it, null) }, found = foundTransfer)
            FilesTab.Sync -> Column(
                Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(ScreenPadding),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) { SyncFoldersTile() }
            FilesTab.Files -> LazyColumn(Modifier.fillMaxSize(), contentPadding = ScreenPadding, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                item { Muted(stringResource(R.string.files_hub_hint), Modifier.padding(horizontal = 4.dp)) }
                val peers = sortedPeers()
                if (peers.isEmpty()) item { EmptyState(stringResource(R.string.home_empty_title), stringResource(R.string.home_empty_body)) }
                // One card, one compact row per device: online first, then
                // the rest dimmed; its buttons send files or a folder, or
                // browse its shared folders. The row opens its Files tab.
                if (peers.isNotEmpty()) item(key = "devices") {
                    val ordered = peers.sortedBy { if (isLive(linkStateOf(it))) 0 else 1 }
                    SoftCard(padding = PaddingValues(horizontal = 6.dp, vertical = 4.dp)) {
                        ordered.forEachIndexed { i, n ->
                            if (i > 0) {
                                androidx.compose.material3.HorizontalDivider(
                                    Modifier.padding(start = 64.dp, end = 10.dp), thickness = 0.5.dp, color = T.text.copy(alpha = 0.08f),
                                )
                            }
                            val st = Core.deviceStatus[n]
                            val live = isLive(linkStateOf(n))
                            Row(
                                Modifier.fillMaxWidth().heightIn(min = 60.dp)
                                    .clip(MaterialTheme.shapes.small)
                                    .clickable { onOpenDevice(n, "tab:files") }
                                    .padding(horizontal = 8.dp, vertical = 6.dp)
                                    .alpha(if (live) 1f else 0.62f),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Box(Modifier.width(48.dp), contentAlignment = Alignment.Center) { DeviceArt(n, 36.dp, maxWidth = 44.dp) }
                                Spacer(Modifier.width(10.dp))
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text(Core.peerName(n), style = MaterialTheme.typography.titleSmall, color = T.text, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    StatusPill(n, compact = true)
                                    // Words with the icons: what each button does is plain.
                                    androidx.compose.foundation.layout.FlowRow(
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        verticalArrangement = Arrangement.spacedBy(4.dp),
                                    ) {
                                        GhostButton(stringResource(R.string.dev_act_send), { if (!send.busy) { target = n; send.files() } }, small = true, icon = R.drawable.ic_lucide_send)
                                        if (canSendFolder) {
                                            GhostButton(stringResource(R.string.dev_act_send_folder), { if (!send.busy) { target = n; send.folder() } }, small = true, icon = R.drawable.ic_lucide_folder_input)
                                        }
                                        if (st?.sharedFolders != null) {
                                            GhostButton(stringResource(R.string.dev_act_browse), { onOpenDevice(n, "tile:browse") }, small = true, icon = R.drawable.ic_lucide_folder_open)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                if (send.busy) item { Muted(sending, Modifier.padding(horizontal = 4.dp).announce()) }
            }
        }
    }
}

/** The Messages hub's tabs. */
enum class MessagesTab { Chats, Notifications }

/** The newest message with [node]: this session's, else the kept history's. */
private fun lastMessage(node: String): Pair<String, Long>? {
    val live = Core.messages.filter { it.node == node }.maxByOrNull { it.ts }
    val kept = if (ChatHistory.enabled) ChatHistory.page(node, null, 1).entries.lastOrNull() else null
    return when {
        live != null && (kept == null || live.ts >= kept.at) -> live.text to live.ts
        kept != null -> kept.text to kept.at
        else -> null
    }
}

/** Messages & notifications: a chat per device (Chats), and notifications
 *  (send one to all your devices, and the recent ones from Activity). */
@Composable
fun MessagesHubScreen(
    tab: MessagesTab,
    onTab: (MessagesTab) -> Unit,
    onBack: () -> Unit,
    onOpenDevice: (String, String?) -> Unit,
    onActivityRow: (ActivityRow) -> Unit,
) {
    val ctx = LocalContext.current
    Column(Modifier.fillMaxSize()) {
        BackBar(stringResource(R.string.more_messages), onBack)
        Pills(
            listOf(
                Pill(MessagesTab.Chats, stringResource(R.string.msg_tab_chats), R.drawable.ic_lucide_message_circle),
                Pill(MessagesTab.Notifications, stringResource(R.string.msg_tab_notifications), R.drawable.ic_lucide_bell),
            ),
            tab, onTab, Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
        )
        LazyColumn(Modifier.fillMaxSize(), contentPadding = ScreenPadding, verticalArrangement = Arrangement.spacedBy(12.dp)) {
            when (tab) {
                MessagesTab.Chats -> item {
                    // Each device's newest message, worked out once per change.
                    val sources = listOf(Core.messages.size, ChatHistory.version, Core.peers)
                    val peers = sortedPeers()
                    val last = remember(sources) { peers.associateWith { lastMessage(it) } }
                    val sorted = peers.sortedByDescending { last[it]?.second ?: 0L }
                    if (sorted.isEmpty()) {
                        EmptyState(stringResource(R.string.home_empty_title), stringResource(R.string.home_empty_body))
                    } else {
                        SoftCard(padding = PaddingValues(4.dp)) {
                            sorted.forEach { n -> ChatRow(n, last[n]) { onOpenDevice(n, "tile:chat") } }
                        }
                    }
                }
                MessagesTab.Notifications -> {
                    item { NotifyTile() }
                    item { SectionTitle(stringResource(R.string.msg_recent_notifications)) }
                    item {
                        val sources = listOf(ActivityLog.version, Core.peers)
                        val rows = remember(sources) {
                            ActivityLog.page(ActivityQuery(kinds = setOf("notifications"), limit = 30)).items
                        }
                        SoftCard(padding = PaddingValues(8.dp)) {
                            if (rows.isEmpty()) Muted(stringResource(R.string.msg_no_notifications), Modifier.padding(8.dp))
                            rows.forEach { a -> ActivityRowView(ctx, a, onActivityRow, last = a === rows.last()) }
                        }
                    }
                }
            }
        }
    }
}

/** A device's chat as a row: its art, name, the newest message and when;
 *  lined up with the device rows. */
@Composable
private fun ChatRow(node: String, last: Pair<String, Long>?, onOpen: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 72.dp).clip(RoundedCornerShape(16.dp))
            .clickable(role = Role.Button, onClick = onOpen).padding(horizontal = 12.dp, vertical = 8.dp)
            .semantics(mergeDescendants = true) {},
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.width(64.dp), contentAlignment = Alignment.Center) { DeviceArt(node, 48.dp, maxWidth = 64.dp) }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(Core.peerName(node), style = MaterialTheme.typography.titleSmall, color = T.text, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Text(
                last?.first ?: stringResource(R.string.chat_empty), style = MaterialTheme.typography.bodySmall,
                color = T.text2, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
        last?.second?.let {
            Spacer(Modifier.width(8.dp))
            Text(timeAgo(it), style = MaterialTheme.typography.bodySmall, color = T.text3)
        }
        Spacer(Modifier.width(6.dp))
        Chevron()
    }
}
