package com.mydomain.android.ui.device

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.mydomain.android.R
import com.mydomain.android.core.Core
import com.mydomain.android.core.DeviceFeature
import com.mydomain.android.core.DeviceKinds
import com.mydomain.android.core.DeviceStatus
import com.mydomain.android.core.Health
import com.mydomain.android.core.HealthPlan
import com.mydomain.android.core.LinkState
import com.mydomain.android.core.LinksMap
import com.mydomain.android.core.linkStateOf
import com.mydomain.android.core.progressLabel
import com.mydomain.android.core.friendlyError
import com.mydomain.android.core.timeAgo
import com.mydomain.android.ui.ArtAvatar
import com.mydomain.android.ui.Attention
import com.mydomain.android.ui.Field
import com.mydomain.android.ui.FileSender
import com.mydomain.android.ui.GhostButton
import com.mydomain.android.ui.Hue
import com.mydomain.android.ui.IconBubble
import com.mydomain.android.ui.KeyChangeBanner
import com.mydomain.android.ui.LIcon
import com.mydomain.android.ui.LocalToast
import com.mydomain.android.ui.Muted
import com.mydomain.android.ui.SectionTitle
import com.mydomain.android.ui.SoftCard
import com.mydomain.android.ui.StatusPill
import com.mydomain.android.ui.T
import com.mydomain.android.ui.WakeIt
import com.mydomain.android.ui.announce
import com.mydomain.android.ui.lastSeenText
import com.mydomain.android.ui.osName
import com.mydomain.android.ui.viaText
import kotlinx.coroutines.launch

/** Every feature this device offers, with why it can or can't run now.
 *  (Unsupported ones are not in it: they are not listed.) */
fun deviceDirectory(node: String, st: DeviceStatus?, available: Set<String>, linked: Boolean): List<Pair<DevFeature, FeatureState>> =
    DeviceFeatureRegistry.offered(available, st).map { it to DeviceFeatureRegistry.state(it, st, linked) }

/** The page tile to bring into view when [f] opens its screen. */
private fun focusOf(f: DevFeature, available: Set<String>): String? =
    DeviceFeatureRegistry.tileOf(f, available)?.let { "tile:$it" }

/** What a feature's fix does: Connect connects; the others open its screen. */
fun runFix(node: String, f: DevFeature, s: FeatureState, available: Set<String>, scope: kotlinx.coroutines.CoroutineScope, toast: (String) -> Unit, open: (DeviceFeature, String?) -> Unit) {
    if (s.fix == Fix.Connect) {
        scope.launch { try { Core.connect(node) } catch (e: Exception) { toast(friendlyError(e)) } }
    } else {
        open(f.opens, focusOf(f, available))
    }
}

/**
 * The phone's device page, one scrolling list in four layers: identity and
 * status (a strip, a metrics card, one warning line), the pinned actions,
 * "All features" (grouped, searchable), and management (recent activity;
 * Permissions, Health and Details as bottom sheets, [onSheet]). The
 * structure is the same offline: rows stay and say why they can't run.
 */
@Composable
fun DevicePageList(
    node: String,
    name: String,
    st: DeviceStatus?,
    dir: List<Pair<DevFeature, FeatureState>>,
    available: Set<String>,
    send: FileSender,
    openFeature: (DeviceFeature, String?) -> Unit,
    onSheet: (DeviceSheetKind) -> Unit,
    onFix: (DevFeature, FeatureState) -> Unit,
    state: LazyListState,
) {
    val ctx = LocalContext.current
    val toast = LocalToast.current
    val scope = rememberCoroutineScope()
    val ringing = stringResource(R.string.find_ringing, name)
    val ringQueued = stringResource(R.string.find_ring_queued, name)
    val asked = stringResource(R.string.clipboard_asked)
    var query by rememberSaveable(node) { mutableStateOf("") }
    val linked = Core.links.containsKey(node)

    // Saved pins (else the class's defaults); what the device doesn't offer isn't shown.
    val offered = dir.map { it.first }
    val pinVersion = DevicePins.version
    val fullPins = remember(pinVersion, node) { DevicePins.saved(ctx, node) ?: DeviceFeatureRegistry.defaultPins(node) }
    val pinned = remember(pinVersion, node, dir) {
        val shown = fullPins.mapNotNull { id -> dir.firstOrNull { it.first.id == id } }
        if (shown.isEmpty() && DevicePins.saved(ctx, node) == null) dir.take(4) else shown
    }

    val run: (DevFeature) -> Unit = { f ->
        when {
            f.id == "send-file" -> if (!send.busy) send.files()
            f.id == "ring" -> scope.launch {
                try { toast(if (Core.ring(node) == "queued") ringQueued else ringing) } catch (e: Exception) { toast(friendlyError(e)) }
            }
            f.id == "clipboard" -> scope.launch {
                try { Core.pullClipboard(node); toast(asked) } catch (e: Exception) { toast(friendlyError(e)) }
            }
            f.panel == PanelId.Volume -> onSheet(DeviceSheetKind.Volume)
            f.panel == PanelId.Media -> onSheet(DeviceSheetKind.Media)
            else -> openFeature(f.opens, focusOf(f, available))
        }
    }
    // Offline and locked rows explain; a row with a fix runs it; the rest run.
    val activate: (DevFeature, FeatureState) -> Unit = { f, s ->
        when {
            s.kind == StateKind.Offline || s.kind == StateKind.Locked -> s.reason?.let { toast(ctx.getString(it)) }
            s.fix != null -> onFix(f, s)
            else -> run(f)
        }
    }
    val togglePin: (DevFeature) -> Unit = { f ->
        val ids = fullPins.toMutableList()
        if (f.id in ids) ids.remove(f.id) else if (ids.size < DeviceFeatureRegistry.MAX_PINS) ids.add(f.id)
        DevicePins.save(ctx, node, ids)
    }
    val movePin: (DevFeature, Int) -> Unit = { f, delta ->
        val ids = fullPins.toMutableList()
        val visible = pinned.map { it.first.id }
        val at = visible.indexOf(f.id)
        val other = visible.getOrNull(at + delta)
        if (at >= 0 && other != null) {
            val a = ids.indexOf(f.id)
            val b = ids.indexOf(other)
            if (a >= 0 && b >= 0) { ids[a] = other; ids[b] = f.id }
            DevicePins.save(ctx, node, ids)
        }
    }

    val groupLabels = FeatureGroup.entries.associateWith { stringResource(it.label) }
    val titles = dir.associate { it.first.id to stringResource(it.first.title) }

    LazyColumn(
        Modifier.fillMaxSize(),
        state = state,
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // Layer 1: who it is, how it is, one warning line.
        item(key = "identity") { IdentityStrip(node, name, linked) }
        item(key = "metrics") { MetricsCard(node, st) }
        item(key = "warning") {
            AttentionLine(node, dir) { onSheet(if (HealthPlan.deviceProblems(Health.checks, node).isNotEmpty()) DeviceSheetKind.Health else DeviceSheetKind.Permissions) }
        }
        // Layer 2: pinned actions.
        item(key = "pinned") {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                SectionTitle(stringResource(R.string.dp_pinned))
                if (pinned.isEmpty()) {
                    Muted(stringResource(R.string.dp_pinned_empty), Modifier.padding(start = 4.dp))
                } else {
                    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        pinned.forEachIndexed { i, (f, s) ->
                            PinnedAction(
                                f, s, titles[f.id] ?: "", canLeft = i > 0, canRight = i < pinned.size - 1,
                                onClick = { activate(f, s) }, onMove = { d -> movePin(f, d) }, onUnpin = { togglePin(f) },
                                onReset = { DevicePins.reset(ctx, node) },
                            )
                        }
                    }
                }
            }
        }
        // Layer 3: all features, grouped, searchable.
        item(key = "all-head") {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                SectionTitle(stringResource(R.string.dp_all_features))
                Field(query, { query = it }, stringResource(R.string.dp_search))
            }
        }
        var shownAny = false
        for (g in FeatureGroup.entries) {
            val here = dir.filter { (f, _) ->
                f.group == g && DeviceFeatureRegistry.matches(f, titles[f.id] ?: "", groupLabels[g] ?: "", query)
            }
            if (here.isEmpty()) continue
            shownAny = true
            item(key = "group:${g.id}") {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        groupLabels[g] ?: "", Modifier.padding(start = 4.dp).semantics { heading() },
                        style = MaterialTheme.typography.labelLarge, color = T.text2,
                    )
                    SoftCard(padding = PaddingValues(horizontal = 4.dp, vertical = 2.dp)) {
                        here.forEachIndexed { i, (f, s) ->
                            if (i > 0) HorizontalDivider(Modifier.padding(start = 56.dp, end = 8.dp), thickness = 0.5.dp, color = T.divider)
                            val n = if (f.id == "chat") Attention.newFrom(node) else 0
                            val sub = when {
                                n > 0 -> pluralStringResource(R.plurals.dev_sub_new_messages, n, n)
                                f.id == "media" -> Core.nowPlaying[node]?.title
                                else -> null
                            }
                            DirectoryRow(
                                f, s, titles[f.id] ?: "", sub, pinned = pinned.any { it.first.id == f.id },
                                onRun = { activate(f, s) }, onPin = { togglePin(f) },
                                onOpenFull = { openFeature(f.opens, focusOf(f, available)) }, onFix = { onFix(f, s) },
                            )
                        }
                    }
                }
            }
        }
        if (!shownAny) item(key = "none") { Muted(stringResource(R.string.dp_none, query), Modifier.padding(start = 4.dp)) }
        // Layer 4: activity, then permissions / health / details.
        item(key = "activity") { ActivityCard(name) }
        item(key = "manage") {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for ((label, sheet) in listOf(
                    R.string.dp_permissions to DeviceSheetKind.Permissions,
                    R.string.dp_health to DeviceSheetKind.Health,
                    R.string.dp_details to DeviceSheetKind.Details,
                )) {
                    GhostButton(stringResource(label), { onSheet(sheet) }, Modifier.weight(1f))
                }
            }
        }
    }
}

/** Name, status, what it is and how it is reached; Wake or Connect when
 *  it isn't online; the security-key warning. */
@Composable
private fun IdentityStrip(node: String, name: String, linked: Boolean) {
    val scope = rememberCoroutineScope()
    val toast = LocalToast.current
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            ArtAvatar(node, 64.dp)
            Column(Modifier.weight(1f).padding(start = 14.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(
                    name, style = MaterialTheme.typography.headlineSmall, color = T.text, maxLines = 2, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.semantics { heading() },
                )
                StatusPill(node)
                val line = listOfNotNull(
                    DeviceKinds.describe(node).takeIf { it.isNotEmpty() } ?: osName(node),
                    viaText(node) ?: lastSeenText(node),
                ).joinToString(" · ")
                if (line.isNotEmpty()) Muted(line)
                val link = linkStateOf(node)
                if (link == LinkState.Connecting || link == LinkState.Waking || link == LinkState.Failed) {
                    progressLabel(Core.progress[node])?.let { Muted(it, Modifier.announce()) }
                }
            }
        }
        if (!linked) {
            Muted(stringResource(R.string.dp_why_offline))
            GhostButton(stringResource(R.string.connect), {
                scope.launch { try { Core.connect(node) } catch (e: Exception) { toast(friendlyError(e)) } }
            }, small = true)
        }
        WakeIt(node)
        KeyChangeBanner(node)
    }
}

/** One card, four cells with dividers: battery, storage, memory, latency
 *  (rings; "–" for what it didn't say yet). A device with no battery gets
 *  three. */
@Composable
private fun MetricsCard(node: String, st: DeviceStatus?) {
    val battery = st?.battery
    val storage = st?.let { s -> s.storageTotal?.takeIf { it > 0L }?.let { t -> (t - (s.storageFree ?: t)).toFloat() / t } }
    val memory = st?.let { s -> s.ramTotal?.takeIf { it > 0L }?.let { t -> (t - (s.ramFree ?: t)).toFloat() / t } }
    val rtt = LinksMap.info?.devices?.firstOrNull { it.nodeId == node }?.link?.rttMs
    val lowBattery = battery != null && battery <= 20 && st?.charging != true
    SoftCard(padding = PaddingValues(vertical = 12.dp, horizontal = 4.dp)) {
        Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), verticalAlignment = Alignment.CenterVertically) {
            // Its status came without a battery level: it has none (a TV, a
            // desktop), so no Battery cell.
            if (st == null || battery != null) {
                MetricCell(
                    R.string.dp_battery, battery?.let { it / 100f }, if (lowBattery) T.warning else T.success,
                    battery?.let { stringResource(R.string.dev_percent, it) }, Modifier.weight(1f),
                )
                MetricDivider()
            }
            MetricCell(
                R.string.dp_storage, storage, T.blue,
                storage?.let { stringResource(R.string.dev_percent, (it * 100).toInt()) }, Modifier.weight(1f),
            )
            MetricDivider()
            MetricCell(
                R.string.dp_memory, memory, T.purple,
                memory?.let { stringResource(R.string.dev_percent, (it * 100).toInt()) }, Modifier.weight(1f),
            )
            MetricDivider()
            MetricCell(
                R.string.dp_latency, rtt?.let { 1f - (it.coerceIn(0, 300) / 300f) }, T.accent,
                rtt?.let { stringResource(R.string.dp_ms, it) }, Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun MetricDivider() {
    Box(Modifier.width(1.dp).fillMaxHeight().background(T.divider))
}

@Composable
private fun MetricCell(label: Int, fraction: Float?, color: Color, value: String?, modifier: Modifier) {
    val text = stringResource(label)
    Column(
        modifier.semantics(mergeDescendants = true) { stateDescription = value ?: "–" },
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Ring(fraction, color, 52.dp) {
            Text(value ?: "–", style = MaterialTheme.typography.labelSmall, color = T.text, maxLines = 1)
        }
        Text(text, style = MaterialTheme.typography.labelMedium, color = T.text2, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** A thin progress ring on the theme's track colour, [content] in the middle. */
@Composable
private fun Ring(fraction: Float?, color: Color, ringSize: Dp, content: @Composable () -> Unit) {
    val track = T.ringTrack
    Box(Modifier.size(ringSize), contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize()) {
            val w = 5.dp.toPx()
            val topLeft = Offset(w / 2, w / 2)
            val arc = Size(this.size.width - w, this.size.height - w)
            drawArc(track, 0f, 360f, false, topLeft = topLeft, size = arc, style = Stroke(w))
            if (fraction != null) {
                drawArc(color, -90f, 360f * fraction.coerceIn(0f, 1f), false, topLeft = topLeft, size = arc, style = Stroke(w, cap = StrokeCap.Round))
            }
        }
        content()
    }
}

/** The one compact warning line: how many things need a look (a red or
 *  amber health check, a permission to grant, something to enable). */
@Composable
private fun AttentionLine(node: String, dir: List<Pair<DevFeature, FeatureState>>, onClick: () -> Unit) {
    val health = HealthPlan.deviceProblems(Health.checks, node)
    val needs = dir.count { it.second.kind == StateKind.Permission || it.second.kind == StateKind.Disabled }
    val n = health.size + needs
    if (n == 0) return
    val bad = health.any { it.bad }
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(MaterialTheme.shapes.small)
            .background(if (bad) T.dangerSoft else T.warningSoft)
            .clickable(role = Role.Button, onClick = onClick).padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        LIcon(R.drawable.ic_lucide_triangle_alert, if (bad) T.danger else T.warning, 20.dp)
        Text(
            pluralStringResource(R.plurals.dp_attention, n, n), Modifier.weight(1f).padding(horizontal = 10.dp),
            style = MaterialTheme.typography.bodyMedium, color = T.text,
        )
        LIcon(R.drawable.ic_lucide_chevron_right, T.text3, 20.dp)
    }
}

/** A pinned action: tap runs it, long-press opens move / unpin. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun PinnedAction(
    f: DevFeature,
    s: FeatureState,
    title: String,
    canLeft: Boolean,
    canRight: Boolean,
    onClick: () -> Unit,
    onMove: (Int) -> Unit,
    onUnpin: () -> Unit,
    onReset: () -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    val why = s.reason?.let { stringResource(it) }
    Box {
        Column(
            Modifier.width(80.dp).clip(RoundedCornerShape(16.dp))
                .combinedClickable(
                    role = Role.Button, onClick = onClick, onLongClick = { menu = true },
                    onLongClickLabel = stringResource(R.string.dp_pin_options),
                )
                .semantics { if (!s.ok && why != null) stateDescription = why }
                .padding(vertical = 6.dp, horizontal = 2.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Box(Modifier.alpha(if (s.kind == StateKind.Offline) 0.5f else 1f)) {
                IconBubble(f.icon, if (s.ok || s.kind == StateKind.Offline) Hue.Muted else Hue.Amber, 52.dp)
            }
            Text(
                title, style = MaterialTheme.typography.labelMedium, color = if (s.kind == StateKind.Offline) T.text2 else T.text,
                textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
            s.label?.let { Text(stringResource(it), style = MaterialTheme.typography.labelSmall, color = T.text3, maxLines = 1) }
        }
        DropdownMenu(menu, onDismissRequest = { menu = false }, containerColor = T.bar) {
            if (canLeft) DropdownMenuItem(text = { Text(stringResource(R.string.dp_move_left), color = T.text) }, onClick = { menu = false; onMove(-1) })
            if (canRight) DropdownMenuItem(text = { Text(stringResource(R.string.dp_move_right), color = T.text) }, onClick = { menu = false; onMove(1) })
            DropdownMenuItem(text = { Text(stringResource(R.string.dp_unpin, title), color = T.text) }, onClick = { menu = false; onUnpin() })
            DropdownMenuItem(text = { Text(stringResource(R.string.dp_reset_pins), color = T.text) }, onClick = { menu = false; onReset() })
        }
    }
}

/** One row of the directory with three separate targets (each 44 dp or
 *  more): the row (runs / opens it), the pin, and the chevron (its full
 *  screen). A permission or enabling shows its state and a fix button. */
@Composable
private fun DirectoryRow(
    f: DevFeature,
    s: FeatureState,
    title: String,
    subtitle: String?,
    pinned: Boolean,
    onRun: () -> Unit,
    onPin: () -> Unit,
    onOpenFull: () -> Unit,
    onFix: () -> Unit,
) {
    val why = s.reason?.let { stringResource(it) }
    val offline = s.kind == StateKind.Offline
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Row(
            Modifier.weight(1f).heightIn(min = 56.dp).clip(MaterialTheme.shapes.small)
                .clickable(role = Role.Button, onClick = onRun)
                .semantics { if (!s.ok && why != null) stateDescription = why }
                .padding(start = 8.dp, top = 6.dp, bottom = 6.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.alpha(if (offline) 0.5f else 1f)) {
                IconBubble(f.icon, if (s.ok || offline) Hue.Muted else Hue.Amber, 36.dp)
            }
            Column(Modifier.weight(1f).padding(start = 12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    title, style = MaterialTheme.typography.titleSmall, color = if (offline) T.text2 else T.text,
                    fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                s.label?.let { StateChip(s.kind, stringResource(it)) }
                // Offline is said once, on top of the page; the other states say why here.
                val line = if (!s.ok && !offline) why else subtitle
                if (line != null) {
                    Text(line, style = MaterialTheme.typography.bodySmall, color = T.text3, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
        }
        if (s.fix != null && s.fix != Fix.Connect) {
            GhostButton(stringResource(s.fix.label), onFix, small = true)
        }
        IconButton(onClick = onPin, Modifier.size(44.dp)) {
            LIcon(
                R.drawable.ic_lucide_bookmark, if (pinned) T.accent else T.text3, 20.dp,
                stringResource(if (pinned) R.string.dp_unpin else R.string.dp_pin, title),
            )
        }
        IconButton(onClick = onOpenFull, Modifier.size(44.dp)) {
            LIcon(R.drawable.ic_lucide_chevron_right, T.text3, 20.dp, stringResource(R.string.dp_open_full, title))
        }
    }
}

/** "Permission needed", "Offline"...: a small pill coloured by meaning. */
@Composable
private fun StateChip(kind: StateKind, text: String) {
    val (fg, bg) = when (kind) {
        StateKind.Permission, StateKind.Locked -> T.warning to T.warningSoft
        StateKind.Disabled -> T.text2 to T.surface2
        else -> T.text3 to T.surface2
    }
    Text(
        text, Modifier.background(bg, RoundedCornerShape(50)).padding(horizontal = 8.dp, vertical = 1.dp),
        style = MaterialTheme.typography.labelSmall, color = fg, maxLines = 1,
    )
}

/** The last few things that happened with this device (the activity log
 *  lines that name it). Nothing when there are none. */
@Composable
private fun ActivityCard(name: String) {
    val recent = Core.activity.filter { it.text.contains(name, ignoreCase = true) }.take(3)
    if (recent.isEmpty()) return
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        SectionTitle(stringResource(R.string.dp_activity))
        SoftCard(padding = PaddingValues(horizontal = 14.dp, vertical = 8.dp)) {
            recent.forEach { a ->
                Row(Modifier.fillMaxWidth().heightIn(min = 36.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        a.text, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = T.text,
                        maxLines = 2, overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.width(8.dp))
                    Muted(timeAgo(a.ts))
                }
            }
        }
    }
}
