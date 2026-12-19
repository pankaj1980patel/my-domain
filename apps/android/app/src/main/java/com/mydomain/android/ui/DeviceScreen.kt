package com.mydomain.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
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
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.mydomain.android.PhoneScreenActivity
import com.mydomain.android.R
import com.mydomain.android.core.Core
import com.mydomain.android.core.DeviceFeature
import com.mydomain.android.core.DeviceFeatures
import com.mydomain.android.core.FrequentUse
import com.mydomain.android.core.DeviceIconShapes
import com.mydomain.android.core.DeviceKinds
import com.mydomain.android.core.DeviceLabels
import com.mydomain.android.core.DeviceStatus
import com.mydomain.android.core.LinkState
import com.mydomain.android.core.friendlyError
import com.mydomain.android.core.linkStateOf
import com.mydomain.android.core.progressLabel
import com.mydomain.android.ui.tv.LocalIsTv
import com.mydomain.android.ui.tv.tvInitialFocus
import kotlinx.coroutines.launch

/** One device: a short hub. Back (its name once the header has scrolled
 *  away) and a menu; its art, status and when it was last seen; a row of
 *  quick actions; then one large row per feature the device offers (its
 *  summary under the title), each opening its own screen
 *  ([DeviceFeatureScreen]) through [onOpenFeature] (feature, what to bring
 *  up there). On a TV the header is the left pane and the rows the right.
 *  The tiles the features hold are in DeviceTiles.kt, DeviceCommTiles.kt
 *  and DeviceControlTiles.kt. */
@Composable
fun DeviceScreen(
    node: String,
    onBack: () -> Unit,
    onOpenFeature: (DeviceFeature, String?) -> Unit,
    onHealth: () -> Unit = {},
) {
    val peer = Core.peers.firstOrNull { it.nodeId == node }
    val toast = LocalToast.current
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    // Its status, whichever feature opens first: rows shown only for what
    // it can do (Browse files needs its shared folders) wait for it. Over a
    // live link only (asking would otherwise wake it by push), and again
    // when one comes up.
    val linked = Core.links.containsKey(node)
    LaunchedEffect(node, linked) { if (linked) runCatching { Core.requestStatus(node) } }
    var menu by remember { mutableStateOf(false) }
    val list = rememberLazyListState()
    FollowLinksMap()
    val kind = pageKind(node)
    val name = Core.peerName(node)
    // The tiles are made once per device (not on every status update);
    // what the status changes is read below (PageTile.available).
    val tiles = remember(node, name, kind) { deviceTiles(node, name, null, null).filter { kind in it.kinds } }
    val send = rememberFileSender { node }
    // The name shows in the bar once the header has scrolled away.
    val scrolled by remember { derivedStateOf { list.firstVisibleItemIndex > 0 } }
    val tv = LocalIsTv.current

    Column(Modifier.fillMaxSize()) {
        BackBar(
            when {
                peer == null -> stringResource(R.string.dev_card_info)
                scrolled && !tv -> name
                else -> ""
            },
            onBack,
        ) {
            if (peer != null) {
                Box {
                    IconButton(onClick = { menu = true }) {
                        LIcon(R.drawable.ic_lucide_ellipsis_vertical, T.text, 24.dp, stringResource(R.string.dev_menu, name))
                    }
                    DeviceMenu(node, menu, onDismiss = { menu = false }, onRename = { onOpenFeature(DeviceFeature.Settings, "edit") })
                }
            }
        }
        if (peer == null) {
            EmptyState(stringResource(R.string.device_not_found_title), stringResource(R.string.device_not_found_body))
            return
        }
        val s = linkStateOf(node)
        val st = Core.deviceStatus[node]
        val available = tiles.filter { it.available(st) }.map { it.id }.toSet()
        val features = DeviceFeatures.visible(available)
        // What you open most on this device, on top (learnt as you go).
        val frequent = remember(FrequentUse.version, features) {
            FrequentUse.top(ctx, if (tv) 3 else 2) { u -> u.node == node && DeviceFeature.of(u.feature) in features }
                .mapNotNull { DeviceFeature.of(it.feature) }
        }
        // Another phone's or TV's Screen opens its screen at once: a page
        // with only a "View screen" button on it would be a second tap.
        val openFeature: (DeviceFeature, String?) -> Unit = { f, focus ->
            FrequentUse.opened(ctx, node, f)
            if (f == DeviceFeature.Screen && DeviceFeatures.tilesOf(f, available) == listOf("phone-screen")) {
                PhoneScreenActivity.open(ctx, node)
            } else {
                onOpenFeature(f, focus)
            }
        }
        // The device's header (art, name, status, facts, banners): the first
        // item of the phone's list, the left pane's top on a TV.
        val heroBlock: @Composable () -> Unit = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    ArtAvatar(node, 80.dp)
                    Spacer(Modifier.width(14.dp))
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                name, style = MaterialTheme.typography.headlineSmall, color = T.text,
                                maxLines = 2, overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.semantics { heading() },
                            )
                        }
                        // What it is: "Apple MacBook Pro", "Samsung Galaxy S23".
                        DeviceKinds.describe(node).takeIf { it.isNotEmpty() }?.let { Muted(it) }
                        StatusPill(node)
                        (viaText(node) ?: lastSeenText(node))?.let { Muted(it) }
                        if (s == LinkState.Connecting || s == LinkState.Waking || s == LinkState.Failed) {
                            progressLabel(Core.progress[node])?.let { Muted(it, Modifier.announce()) }
                        }
                    }
                }
                FactChips(node)
                // Not online: Wake (a push, plus the network wake-up for a
                // computer that allows it).
                WakeIt(node)
                // About the whole device: its security key changed (refused
                // until you decide); the health check found something red.
                KeyChangeBanner(node)
                HealthDeviceBanner(node, onHealth)
            }
        }
        if (tv) {
            Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                // Left pane: who it is, and the quick actions.
                Column(
                    Modifier.width(400.dp).fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = 24.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    heroBlock()
                    QuickActions(node, name, st, available, send, openFeature)
                }
                LazyColumn(
                    Modifier.weight(1f).fillMaxSize(),
                    contentPadding = PaddingValues(end = 8.dp, bottom = 24.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) { featureRows(node, name, st, features, available, openFeature, grid = !tv, frequent = frequent) }
            }
        } else {
            LazyColumn(
                Modifier.fillMaxSize(),
                state = list,
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                item(key = "hero") { heroBlock() }
                item(key = "cards") { QuickActions(node, name, st, available, send, openFeature) }
                // A phone: each section one card of compact rows; no
                // "Frequently used" (it only repeated the rows below).
                featureRows(node, name, st, features, available, openFeature, grouped = true)
            }
        }
    }
}

/** The hub's rows: each feature the device offers, under its group's
 *  small heading. The first row takes focus on a TV. */
private fun LazyListScope.featureRows(
    node: String,
    name: String,
    st: DeviceStatus?,
    features: List<DeviceFeature>,
    available: Set<String>,
    open: (DeviceFeature, String?) -> Unit,
    grid: Boolean = false,
    frequent: List<DeviceFeature> = emptyList(),
    grouped: Boolean = false,
) {
    var first = true
    if (frequent.isNotEmpty()) {
        item(key = "section:frequent") {
            Text(
                stringResource(R.string.frequent_title), Modifier.padding(top = 10.dp, start = 4.dp).semantics { heading() },
                style = MaterialTheme.typography.labelLarge, color = T.text2,
            )
        }
        if (grid) {
            item(key = "frequent") {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    for (f in frequent) {
                        FeatureCard(
                            icon = featureIcon(f), hue = featureHue(f), title = stringResource(featureTitle(f)),
                            subtitle = featureSummary(f, node, name, st, available), badge = 0,
                            modifier = Modifier.weight(1f),
                        ) { open(f, null) }
                    }
                    if (frequent.size == 1) Spacer(Modifier.weight(1f))
                }
            }
        } else {
            for (f in frequent) {
                val focusFirst = first
                first = false
                item(key = "frequent:${f.key}") {
                    FeatureRow(
                        icon = featureIcon(f), hue = featureHue(f), title = stringResource(featureTitle(f)),
                        subtitle = featureSummary(f, node, name, st, available), badge = 0,
                        modifier = Modifier.tvInitialFocus(focusFirst),
                    ) { open(f, null) }
                }
            }
        }
    }
    for (section in DeviceFeature.Section.entries) {
        val here = features.filter { it.section == section }
        if (here.isEmpty()) continue
        item(key = "section:${section.name}") {
            Text(
                stringResource(sectionTitle(section)), Modifier.padding(top = 10.dp, start = 4.dp).semantics { heading() },
                style = MaterialTheme.typography.labelLarge, color = T.text2,
            )
        }
        if (grouped) {
            item(key = "group:${section.name}") {
                SoftCard(padding = PaddingValues(horizontal = 6.dp, vertical = 4.dp)) {
                    here.forEachIndexed { i, f ->
                        if (i > 0) {
                            androidx.compose.material3.HorizontalDivider(
                                Modifier.padding(start = 56.dp, end = 10.dp), thickness = 0.5.dp, color = T.text.copy(alpha = 0.08f),
                            )
                        }
                        val badge = if (f == DeviceFeature.Messages) Attention.newFrom(node) else 0
                        FeatureLine(
                            icon = featureIcon(f), hue = featureHue(f), title = stringResource(featureTitle(f)),
                            subtitle = featureSummary(f, node, name, st, available), badge = badge,
                        ) { open(f, null) }
                    }
                }
            }
            continue
        }
        if (grid) {
            // A phone: two to a line, so the page is half as long.
            for (pair in here.chunked(2)) {
                item(key = "features:${pair.joinToString { it.key }}") {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        for (f in pair) {
                            val badge = if (f == DeviceFeature.Messages) Attention.newFrom(node) else 0
                            FeatureCard(
                                icon = featureIcon(f), hue = featureHue(f), title = stringResource(featureTitle(f)),
                                subtitle = featureSummary(f, node, name, st, available), badge = badge,
                                modifier = Modifier.weight(1f),
                            ) { open(f, null) }
                        }
                        if (pair.size == 1) Spacer(Modifier.weight(1f))
                    }
                }
            }
            continue
        }
        for (f in here) {
            val focusFirst = first
            first = false
            item(key = "feature:${f.key}") {
                val badge = if (f == DeviceFeature.Messages) Attention.newFrom(node) else 0
                FeatureRow(
                    icon = featureIcon(f), hue = featureHue(f), title = stringResource(featureTitle(f)),
                    subtitle = featureSummary(f, node, name, st, available), badge = badge,
                    modifier = Modifier.tvInitialFocus(focusFirst),
                ) { open(f, null) }
            }
        }
    }
}

/** One row of a section's card: icon, title, what's in it now (one
 *  line), the new-message count, and a chevron. The whole row opens it. */
@Composable
private fun FeatureLine(
    icon: Int,
    hue: Hue,
    title: String,
    subtitle: String,
    badge: Int,
    onClick: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 60.dp).clip(MaterialTheme.shapes.small)
            .clickable(role = androidx.compose.ui.semantics.Role.Button, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconBubble(icon, hue, 36.dp)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall, color = T.text, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = T.text3, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (badge > 0) {
            Text(
                badge.toString(), color = T.onPrimary, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold,
                modifier = Modifier.background(T.primary, MaterialTheme.shapes.small).padding(horizontal = 8.dp, vertical = 2.dp),
            )
            Spacer(Modifier.width(8.dp))
        }
        LIcon(R.drawable.ic_lucide_chevron_right, T.text3, 20.dp)
    }
}

/** One large row: the feature's icon, its title, a line saying what's
 *  in it now, and (messages) how many are new. */
@Composable
private fun FeatureRow(
    icon: Int,
    hue: Hue,
    title: String,
    subtitle: String,
    badge: Int,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    SoftCard(modifier, onClick = onClick, padding = PaddingValues(horizontal = 16.dp, vertical = 14.dp)) {
        Row(Modifier.heightIn(min = 44.dp), verticalAlignment = Alignment.CenterVertically) {
            IconBubble(icon, hue, 48.dp)
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(title, style = MaterialTheme.typography.titleMedium, color = T.text, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(subtitle, style = MaterialTheme.typography.bodyMedium, color = T.text2, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            if (badge > 0) {
                Text(
                    badge.toString(), color = T.onPrimary, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.background(T.primary, MaterialTheme.shapes.small).padding(horizontal = 8.dp, vertical = 2.dp),
                )
                Spacer(Modifier.width(8.dp))
            }
            LIcon(R.drawable.ic_lucide_chevron_right, T.text3, 22.dp)
        }
    }
}

/** A phone's half-width feature card: icon (and new-message count) on
 *  top, the title, and what's in it now in two short lines. */
@Composable
private fun FeatureCard(
    icon: Int,
    hue: Hue,
    title: String,
    subtitle: String,
    badge: Int,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    SoftCard(modifier, onClick = onClick, padding = PaddingValues(12.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            IconBubble(icon, hue, 40.dp)
            Spacer(Modifier.weight(1f))
            if (badge > 0) {
                Text(
                    badge.toString(), color = T.onPrimary, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.background(T.primary, MaterialTheme.shapes.small).padding(horizontal = 8.dp, vertical = 2.dp),
                )
            }
        }
        Text(title, style = MaterialTheme.typography.titleSmall, color = T.text, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(subtitle, style = MaterialTheme.typography.bodySmall, color = T.text2, maxLines = 2, minLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

private fun sectionTitle(s: DeviceFeature.Section): Int = when (s) {
    DeviceFeature.Section.TALK -> R.string.dev_sect_talk
    DeviceFeature.Section.SEE -> R.string.dev_sect_see
    DeviceFeature.Section.SOUND -> R.string.dev_sect_sound
    DeviceFeature.Section.TOOLS -> R.string.dev_sect_tools
    DeviceFeature.Section.DEVICE -> R.string.dev_sect_device
}

internal fun featureTitle(f: DeviceFeature): Int = when (f) {
    DeviceFeature.Messages -> R.string.dev_tab_comm
    DeviceFeature.Files -> R.string.dev_tab_files
    DeviceFeature.Clipboard -> R.string.clipboard_title
    DeviceFeature.Notifications -> R.string.dev_act_notifications
    DeviceFeature.Screen -> R.string.home_q_screen
    DeviceFeature.Remote -> R.string.tvr_title
    DeviceFeature.Touchpad -> R.string.touchpad_title
    DeviceFeature.Audio -> R.string.dev_feat_audio
    DeviceFeature.Media -> R.string.ctl_group_sound
    DeviceFeature.Find -> R.string.dev_feat_find
    DeviceFeature.OpenLink -> R.string.ctl_group_open
    DeviceFeature.Control -> R.string.dev_act_controls
    DeviceFeature.Details -> R.string.dev_card_info
    DeviceFeature.Settings -> R.string.settings_title
}

internal fun featureIcon(f: DeviceFeature): Int = when (f) {
    DeviceFeature.Messages -> R.drawable.ic_lucide_message_circle
    DeviceFeature.Files -> R.drawable.ic_lucide_folder
    DeviceFeature.Clipboard -> R.drawable.ic_lucide_clipboard
    DeviceFeature.Notifications -> R.drawable.ic_lucide_bell
    DeviceFeature.Screen -> R.drawable.ic_lucide_monitor
    DeviceFeature.Remote -> R.drawable.ic_lucide_tv
    DeviceFeature.Touchpad -> R.drawable.ic_lucide_mouse_pointer_2
    DeviceFeature.Audio -> R.drawable.ic_lucide_volume_2
    DeviceFeature.Media -> R.drawable.ic_lucide_music
    DeviceFeature.Find -> R.drawable.ic_lucide_bell_ring
    DeviceFeature.OpenLink -> R.drawable.ic_lucide_external_link
    DeviceFeature.Control -> R.drawable.ic_lucide_sliders_horizontal
    DeviceFeature.Details -> R.drawable.ic_lucide_info
    DeviceFeature.Settings -> R.drawable.ic_lucide_settings
}

internal fun featureHue(f: DeviceFeature): Hue = when (f) {
    DeviceFeature.Messages -> Hues.messages
    DeviceFeature.Files, DeviceFeature.Clipboard -> Hues.files
    DeviceFeature.Notifications, DeviceFeature.Find -> Hues.alerts
    DeviceFeature.Audio, DeviceFeature.Media -> Hues.calls
    DeviceFeature.Screen, DeviceFeature.Remote, DeviceFeature.Touchpad, DeviceFeature.OpenLink, DeviceFeature.Control -> Hues.tools
    DeviceFeature.Details, DeviceFeature.Settings -> Hues.plain
}

/** The line under a feature's title: what's new or playing, else what it's for. */
@Composable
private fun featureSummary(f: DeviceFeature, node: String, name: String, st: DeviceStatus?, available: Set<String>): String = when (f) {
    DeviceFeature.Messages -> {
        val n = Attention.newFrom(node)
        if (n > 0) pluralStringResource(R.plurals.dev_sub_new_messages, n, n) else stringResource(R.string.dev_sub_messages)
    }
    DeviceFeature.Files ->
        stringResource(if ("browse" in available) R.string.dev_sub_files_browse else R.string.dev_sub_files)
    DeviceFeature.Clipboard -> stringResource(R.string.dev_sub_clipboard)
    DeviceFeature.Notifications -> stringResource(R.string.dev_sub_notifications)
    DeviceFeature.Screen -> stringResource(R.string.dev_sub_screen)
    DeviceFeature.Remote -> stringResource(R.string.dev_sub_remote)
    DeviceFeature.Touchpad -> stringResource(R.string.dev_sub_touchpad)
    DeviceFeature.Audio -> stringResource(R.string.dev_sub_audio)
    DeviceFeature.Media -> {
        val p = Core.nowPlaying[node]
        when {
            p != null && p.playing -> stringResource(R.string.dev_sub_playing, name)
            p != null -> stringResource(R.string.dev_sub_paused, name)
            else -> stringResource(R.string.dev_sub_media)
        }
    }
    DeviceFeature.Find -> stringResource(R.string.dev_sub_find)
    DeviceFeature.OpenLink -> stringResource(R.string.dev_sub_open)
    DeviceFeature.Control -> stringResource(R.string.dev_sub_control)
    DeviceFeature.Details -> stringResource(R.string.dev_sub_details)
    DeviceFeature.Settings -> stringResource(R.string.dev_sub_settings)
}

/** The ⋮ menu: rename, connect / reconnect / disconnect. */
@Composable
private fun DeviceMenu(
    node: String,
    open: Boolean,
    onDismiss: () -> Unit,
    onRename: () -> Unit,
) {
    val toast = LocalToast.current
    val scope = rememberCoroutineScope()
    val s = linkStateOf(node)
    val run = { block: suspend () -> Unit ->
        onDismiss()
        scope.launch { try { block() } catch (e: Exception) { toast(friendlyError(e)) } }
        Unit
    }
    DropdownMenu(open, onDismissRequest = onDismiss, containerColor = T.bar) {
        @Composable
        fun Item(icon: Int, label: Int, onClick: () -> Unit) = DropdownMenuItem(
            text = { Text(stringResource(label), color = T.text) },
            leadingIcon = { LIcon(icon, T.text2, 20.dp) },
            onClick = onClick,
        )
        Item(R.drawable.ic_lucide_pencil, R.string.dev_rename) { onDismiss(); onRename() }
        if (s == LinkState.Direct || s == LinkState.Relay) {
            // Connected: drop it, or drop it and connect afresh.
            Item(R.drawable.ic_lucide_refresh_cw, R.string.reconnect) { run { Core.reconnect(node) } }
            Item(R.drawable.ic_lucide_power, R.string.disconnect) { run { Core.disconnect(node) } }
        } else {
            Item(R.drawable.ic_lucide_link_2, R.string.connect) { run { Core.connect(node) } }
        }
    }
}

/** A short row of the quick actions (as Home's): message it, send it a
 *  file, get its clipboard, ring it, and see or control its screen when it
 *  can. The rest is in the rows below. */
@Composable
private fun QuickActions(
    node: String,
    name: String,
    st: DeviceStatus?,
    shown: Set<String>,
    send: FileSender,
    open: (DeviceFeature, String?) -> Unit,
) {
    val toast = LocalToast.current
    val scope = rememberCoroutineScope()
    val ringing = stringResource(R.string.find_ringing, name)
    val ringQueued = stringResource(R.string.find_ring_queued, name)
    val asked = stringResource(R.string.clipboard_asked)
    val sending = stringResource(R.string.dev_sending)
    // Messages, clipboard asks and rings wait for a link (the core queues
    // them), so these work offline too.
    val actions = listOfNotNull(
        if ("chat" in shown) {
            TileAction(R.drawable.ic_lucide_message_circle, stringResource(R.string.dev_act_chat), Hues.messages) {
                open(DeviceFeature.Messages, null)
            }
        } else {
            null
        },
        TileAction(R.drawable.ic_lucide_send, stringResource(R.string.home_q_send), Hues.files, !send.busy, sending) { send.files() },
        TileAction(R.drawable.ic_lucide_clipboard, stringResource(R.string.home_q_clipboard), Hues.files) {
            scope.launch { try { Core.pullClipboard(node); toast(asked) } catch (e: Exception) { toast(friendlyError(e)) } }
        },
        TileAction(R.drawable.ic_lucide_bell_ring, stringResource(R.string.home_q_ring), Hues.alerts) {
            scope.launch {
                try { toast(if (Core.ring(node) == "queued") ringQueued else ringing) } catch (e: Exception) { toast(friendlyError(e)) }
            }
        },
        when {
            "phone-screen" in shown || "screen-share" in shown ->
                TileAction(R.drawable.ic_lucide_monitor, stringResource(R.string.home_q_screen), Hues.tools) {
                    open(DeviceFeature.Screen, null)
                }
            "touchpad" in shown -> TileAction(R.drawable.ic_lucide_monitor, stringResource(R.string.home_q_screen), Hues.tools) {
                open(DeviceFeature.Touchpad, null)
            }
            st != null && "locate" in st.actions -> TileAction(R.drawable.ic_lucide_map_pin, stringResource(R.string.dev_act_find), Hues.tools) {
                open(DeviceFeature.Find, null)
            }
            else -> null
        },
    )
    SoftCard(padding = PaddingValues(horizontal = 6.dp, vertical = 10.dp)) {
        Row(Modifier.fillMaxWidth()) {
            actions.forEach { a -> QuickAction(a, Modifier.weight(1f)) }
        }
    }
}

/** "phone" or "computer": which layout [node]'s screen uses. Its own report
 *  first (its status, what kind of device it said it is), then its icon; a
 *  computer when nothing says. */
internal fun pageKind(node: String): String {
    Core.deviceStatus[node]?.platform?.let { return if (it == "android") "phone" else "computer" }
    DeviceKinds.kinds[node]?.os?.takeIf { it.isNotEmpty() }?.let {
        return if (it == "android" || it == "ios") "phone" else "computer"
    }
    val icon = DeviceLabels.labels[node]?.icon ?: DeviceKinds.kinds[node]?.icon
    return if (DeviceIconShapes.isHandheld(icon)) "phone" else "computer"
}
