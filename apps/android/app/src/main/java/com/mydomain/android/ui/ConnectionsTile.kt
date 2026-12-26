package com.mydomain.android.ui

import androidx.annotation.DrawableRes
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.draw.clip
import androidx.compose.material3.Slider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.FilterChip
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.border
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.mydomain.android.R
import com.mydomain.android.core.BtDevice
import com.mydomain.android.core.Core
import com.mydomain.android.core.DeviceStatus
import com.mydomain.android.core.WifiNet
import com.mydomain.android.core.friendlyError
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject
import androidx.compose.runtime.key
import com.mydomain.android.ui.tv.tvSliderKeys

/** How long a tile or a connect shows its spinner without the device's
 *  status saying it changed (the device pushes its status when it does). */
private const val WAIT_MS = 20_000L

/** Shows the quick panel: the device has a switch, sound or screen
 *  setting, Wi-Fi or Bluetooth devices to show. */
internal fun hasConnections(st: DeviceStatus): Boolean =
    "bt_connect" in st.actions || "wifi" in st.actions || "flashlight" in st.actions || "keep_awake" in st.actions ||
        "screen_settings" in st.actions || st.actions.any { it in SOUND } ||
        ("radio" in st.actions && listOf(st.wifiOn, st.bluetooth, st.mobileData, st.hotspot, st.locationOn, st.airplane).any { it != null })

/** One quick tile: what it is, whether it's on, and how to switch it. */
private class QTile(
    val key: String,
    @DrawableRes val icon: Int,
    val label: String,
    val on: Boolean,
    val sub: String?,
    val flip: (Boolean) -> Unit,
)

/**
 * Another device's quick settings, in one tile, as on the computer: a tile
 * for each switch (Wi-Fi, Bluetooth, mobile data, hotspot, location,
 * airplane mode, flashlight, auto-rotate, keep awake), then its sound,
 * its screen, its Wi-Fi networks and its Bluetooth devices. All of it is
 * what it reports, and a tile spins until its status shows the change.
 */
@Composable
internal fun ConnectionsTile(node: String, st: DeviceStatus) {
    val toast = LocalToast.current
    val scope = rememberCoroutineScope()
    // Tiles asked to switch (key → wanted), until the status shows it.
    val tileWait = remember { mutableStateMapOf<String, Boolean>() }
    val btWait = remember { mutableStateMapOf<String, Boolean>() }
    val run: (String, JSONObject, () -> Unit) -> Unit = { name, args, failed ->
        scope.launch {
            try {
                Core.runAction(node, name, args)
            } catch (e: Exception) {
                failed()
                toast(friendlyError(e))
            }
        }
    }
    var nowS by remember { mutableStateOf(System.currentTimeMillis() / 1000) }
    LaunchedEffect(Unit) { while (true) { delay(30_000); nowS = System.currentTimeMillis() / 1000 } }
    val awakeLeft = if (st.awakeUntil > nowS) ((st.awakeUntil - nowS + 59) / 60).toInt() else 0

    val onWord = stringResource(R.string.conn_on)
    val offWord = stringResource(R.string.conn_off)
    val tiles = buildList {
        if ("radio" in st.actions) {
            fun radio(k: String, v: Boolean?, @DrawableRes icon: Int, label: String, sub: String? = null) {
                if (v != null) add(QTile(k, icon, label, v, sub) { want -> run("radio", JSONObject().put("what", k).put("on", want)) { tileWait.remove(k) } })
            }
            radio("wifi", st.wifiOn, R.drawable.ic_lucide_wifi, stringResource(R.string.radio_wifi), st.ssid)
            radio("bluetooth", st.bluetooth, R.drawable.ic_lucide_bluetooth, stringResource(R.string.radio_bluetooth), st.btDevices.firstOrNull { it.connected }?.name)
            radio("data", st.mobileData, R.drawable.ic_lucide_signal, stringResource(R.string.conn_data))
            radio("hotspot", st.hotspot, R.drawable.ic_lucide_radio_tower, stringResource(R.string.conn_hotspot))
            radio("location", st.locationOn, R.drawable.ic_lucide_map_pin, stringResource(R.string.radio_location))
            radio("airplane", st.airplane, R.drawable.ic_lucide_plane, stringResource(R.string.conn_airplane))
        }
        if ("flashlight" in st.actions) {
            add(QTile("torch", R.drawable.ic_lucide_flashlight, stringResource(R.string.conn_torch), st.torch == true, null) { want ->
                run("flashlight", JSONObject().put("on", want)) { tileWait.remove("torch") }
            })
        }
        if ("screen_settings" in st.actions && st.autoRotate != null && st.writeSettings != false) {
            add(QTile("rotate", R.drawable.ic_lucide_rotate_cw_square, stringResource(R.string.conn_rotate), st.autoRotate, null) { want ->
                run("screen_settings", JSONObject().put("rotate", want)) { tileWait.remove("rotate") }
            })
        }
        if ("keep_awake" in st.actions) {
            add(QTile("awake", R.drawable.ic_lucide_coffee, stringResource(R.string.conn_awake), awakeLeft > 0,
                if (awakeLeft > 0) stringResource(R.string.ctl_awake_left, awakeLeft) else null) { want ->
                run("keep_awake", JSONObject().put("minutes", if (want) 60 else 0)) { tileWait.remove("awake") }
            })
        }
    }
    LaunchedEffect(st, awakeLeft) {
        tiles.forEach { t -> if (tileWait[t.key] == t.on) tileWait.remove(t.key) }
        st.btDevices.forEach { d -> if (btWait[d.id] == d.connected) btWait.remove(d.id) }
    }

    Tile(title = stringResource(R.string.conn_tile_title)) {
        // Two tiles a row.
        if (tiles.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                tiles.chunked(2).forEach { pair ->
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        pair.forEach { t ->
                            val busy = t.key in tileWait
                            QuickTile(t, on = tileWait[t.key] ?: t.on, busy = busy, onWord = onWord, offWord = offWord, Modifier.weight(1f)) {
                                val want = !t.on
                                tileWait[t.key] = want
                                t.flip(want)
                                scope.launch { delay(WAIT_MS); if (tileWait[t.key] == want) tileWait.remove(t.key) }
                            }
                        }
                        if (pair.size == 1) Box(Modifier.weight(1f))
                    }
                }
            }
            if ("radio" in st.actions && st.radioDirect.isEmpty()) Muted(stringResource(R.string.conn_panel_hint))
        }

        // Sound
        if (st.actions.any { it in SOUND }) {
            PartHead(R.drawable.ic_lucide_volume_2, stringResource(R.string.ctl_group_sound))
            SoundControls(node, st)
        }

        // Screen
        if ("screen_settings" in st.actions && (st.brightness != null || st.screenTimeoutS != null)) {
            PartHead(R.drawable.ic_lucide_sun, stringResource(R.string.conn_screen))
            ScreenPart(st, run)
        }

        // Wi-Fi
        if ("wifi" in st.actions) {
            PartHead(R.drawable.ic_lucide_wifi, stringResource(R.string.radio_wifi))
            WifiPart(st, run)
        }

        // Bluetooth
        if ("bt_connect" in st.actions) {
            PartHead(R.drawable.ic_lucide_bluetooth, stringResource(R.string.bt_title))
            val on = st.bluetooth
            if (st.btDevices.isEmpty()) Muted(stringResource(R.string.bt_none))
            if (on == false && st.btDevices.isNotEmpty()) Muted(stringResource(R.string.bt_off_hint))
            // About five rows, then it scrolls (connected ones are first).
            Column(Modifier.heightIn(max = 280.dp).verticalScroll(rememberScrollState())) {
                for (d in st.btDevices.sortedWith(compareBy<BtDevice>({ !it.connected }, { it.name.lowercase() }))) {
                    // Keyed: connecting re-sorts the rows, and focus follows the device.
                    key(d.id) {
                        BtRow(d, busy = d.id in btWait, canConnect = on != false) {
                            val want = !d.connected
                            btWait[d.id] = want
                            run(if (want) "bt_connect" else "bt_disconnect", JSONObject().put("id", d.id)) { btWait.remove(d.id) }
                            scope.launch { delay(WAIT_MS); if (btWait[d.id] == want) btWait.remove(d.id) }
                        }
                    }
                }
            }
        }
    }
}

/** A quick tile: lit when on, its icon spinning while it waits. */
@Composable
private fun QuickTile(t: QTile, on: Boolean, busy: Boolean, onWord: String, offWord: String, modifier: Modifier, tap: () -> Unit) {
    val sub = t.sub ?: if (on) onWord else offWord
    Row(
        modifier
            .heightIn(min = 60.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(if (on) T.accent.copy(alpha = 0.18f) else T.surface2)
            .border(1.dp, if (on) T.accent.copy(alpha = 0.45f) else T.border, RoundedCornerShape(14.dp))
            // Stays enabled while busy (a disabled one drops TV focus): taps are ignored.
            .toggleable(value = on, role = Role.Switch) { if (!busy) tap() }
            .semantics { contentDescription = t.label; stateDescription = sub }
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(
            Modifier.size(36.dp).clip(CircleShape).background(if (on) T.accent else T.surface),
            contentAlignment = Alignment.Center,
        ) {
            if (busy) CircularProgressIndicator(Modifier.size(18.dp), color = if (on) T.onPrimary else T.accent, strokeWidth = 2.dp)
            else LIcon(t.icon, if (on) T.onPrimary else T.text2, 18.dp)
        }
        Column(Modifier.weight(1f)) {
            Text(t.label, color = T.text, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(sub, color = if (on) T.text2 else T.text3, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

/** A part's small heading inside the panel, a line above it. */
@Composable
private fun PartHead(@DrawableRes icon: Int, title: String) {
    HorizontalDivider(Modifier.padding(top = 4.dp), color = T.border)
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        LIcon(icon, T.text3, 16.dp)
        Text(title.uppercase(), color = T.text3, style = MaterialTheme.typography.labelSmall, modifier = Modifier.semantics { heading() })
    }
}

/** Screen timeouts offered, in seconds. */
private val TIMEOUTS = listOf(15, 30, 60, 120, 300, 600)

/** Its brightness (a level or automatic) and how long its screen stays on.
 *  They need its "Modify system settings"; until then a button asks it to
 *  open that. */
@Composable
private fun ScreenPart(st: DeviceStatus, run: (String, JSONObject, () -> Unit) -> Unit) {
    val off = st.writeSettings == false
    val send: (JSONObject) -> Unit = { run("screen_settings", it) {} }
    st.brightness?.let { b ->
        var drag by remember(b) { mutableStateOf<Float?>(null) }
        val level = drag ?: b.toFloat()
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            LIcon(R.drawable.ic_lucide_sun_dim, T.text2, 18.dp)
            Slider(
                value = level, onValueChange = { drag = it }, valueRange = 0f..100f, enabled = !off,
                onValueChangeFinished = { drag?.let { send(JSONObject().put("brightness", it.toInt())) } },
                modifier = Modifier.weight(1f)
                    .tvSliderKeys(!off, { drag = ((drag ?: b.toFloat()) + it * 10f).coerceIn(0f, 100f) }) {
                        drag?.let { send(JSONObject().put("brightness", it.toInt())) }
                    }
                    .semantics { contentDescription = "Brightness" },
            )
            Text("${level.toInt()}%", color = T.text2, style = MaterialTheme.typography.labelMedium)
        }
    }
    st.autoBrightness?.let { a ->
        SwitchRow(stringResource(R.string.conn_auto_brightness), a, icon = R.drawable.ic_lucide_sun, enabled = !off) {
            send(JSONObject().put("auto_brightness", it))
        }
    }
    st.screenTimeoutS?.let { now ->
        Text(stringResource(R.string.conn_screen_off), color = T.text, style = MaterialTheme.typography.bodyMedium)
        val opts = (TIMEOUTS + now).distinct().sorted()
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            opts.forEach { s ->
                val label = if (s < 60) "${s}s" else "${s / 60}m"
                FilterChip(selected = s == now, enabled = !off, onClick = { send(JSONObject().put("timeout_s", s)) }, label = { Text(label) })
            }
        }
    }
    if (off) {
        Muted(stringResource(R.string.conn_screen_needs))
        GhostButton(stringResource(R.string.conn_screen_allow), { send(JSONObject()) }, small = true)
    }
}

/** The network it's on (scan, leave or rejoin), and the ones it sees. */
@Composable
private fun WifiPart(st: DeviceStatus, run: (String, JSONObject, () -> Unit) -> Unit) {
    var asking by remember { mutableStateOf<String?>(null) }
    // What's running there, spinning its button until the status shows it
    // done: "scan" (a new list), "leave"/"rejoin" (the network changed), or
    // the network being joined; it gives up after WAIT_MS.
    var pending by remember { mutableStateOf<String?>(null) }
    var from by remember { mutableStateOf<Any?>(null) }
    LaunchedEffect(st.wifiNetworks, st.ssid, pending) {
        val p = pending ?: return@LaunchedEffect
        if (if (p == "scan") st.wifiNetworks != from else st.ssid != from) pending = null
    }
    LaunchedEffect(pending) { if (pending != null) { delay(WAIT_MS); pending = null } }
    val wifi: (JSONObject, String) -> Unit = { args, what ->
        from = if (what == "scan") st.wifiNetworks else st.ssid
        pending = what
        run("wifi", args) { pending = null }
    }
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(
            st.ssid?.let { stringResource(R.string.conn_wifi_on, it) } ?: stringResource(R.string.conn_wifi_none),
            Modifier.weight(1f), color = if (st.ssid != null) T.text else T.text3, maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
        TipIconButton(
            R.drawable.ic_lucide_refresh_cw,
            stringResource(if (st.wifiNetworks != null) R.string.conn_wifi_rescan else R.string.conn_wifi_scan),
            busy = pending == "scan",
        ) { wifi(JSONObject().put("op", "scan"), "scan") }
        if (st.ssid != null) {
            TipIconButton(R.drawable.ic_lucide_wifi_off, stringResource(R.string.conn_wifi_leave), busy = pending == "leave") {
                wifi(JSONObject().put("op", "disconnect"), "leave")
            }
        } else if (st.wifiOn == true) {
            TipIconButton(R.drawable.ic_lucide_wifi, stringResource(R.string.conn_wifi_rejoin), busy = pending == "rejoin") {
                wifi(JSONObject().put("op", "reconnect"), "rejoin")
            }
        }
    }
    st.wifiScanNeeds?.let {
        Muted(stringResource(when (it) {
            "location" -> R.string.conn_wifi_needs_location
            "background" -> R.string.conn_wifi_needs_background
            else -> R.string.conn_wifi_needs_permission
        }))
    }
    val nets = st.wifiNetworks
    if (nets != null) {
        if (nets.isEmpty()) Muted(stringResource(R.string.conn_wifi_none_seen))
        Column(Modifier.heightIn(max = 280.dp).verticalScroll(rememberScrollState())) {
            for (n in nets) {
                key(n.ssid) {
                    WifiRow(n, busy = pending == n.ssid) {
                        if (n.secure && !n.saved) asking = n.ssid
                        else wifi(JSONObject().put("op", "connect").put("ssid", n.ssid), n.ssid)
                    }
                }
            }
        }
    }
    asking?.let { ssid ->
        var pw by remember(ssid) { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { asking = null },
            title = { Text(stringResource(R.string.conn_wifi_password_title, ssid)) },
            text = {
                OutlinedTextField(
                    pw, { pw = it }, singleLine = true,
                    label = { Text(stringResource(R.string.conn_wifi_password)) },
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                )
            },
            confirmButton = {
                TextButton(enabled = pw.length >= 8, onClick = {
                    wifi(JSONObject().put("op", "connect").put("ssid", ssid).put("password", pw), ssid)
                    asking = null
                }) { Text(stringResource(R.string.conn_wifi_join)) }
            },
            dismissButton = { TextButton(onClick = { asking = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

@Composable
private fun WifiRow(n: WifiNet, busy: Boolean, join: () -> Unit) {
    val bars = n.signal.coerceIn(1, 4)
    val state = when {
        n.current -> stringResource(R.string.conn_wifi_connected)
        n.saved -> stringResource(R.string.conn_wifi_saved)
        else -> ""
    }
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .semantics { stateDescription = listOf(state, if (n.secure) "secured" else "", "$bars of 4 bars").filter { it.isNotEmpty() }.joinToString(", ") },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        LIcon(R.drawable.ic_lucide_wifi, if (n.current) T.accent else if (bars >= 3) T.text2 else T.text3, 18.dp)
        Column(Modifier.weight(1f)) {
            Text(n.ssid, color = T.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (state.isNotEmpty()) Muted(state)
        }
        if (n.secure) LIcon(R.drawable.ic_lucide_lock, T.text3, 14.dp)
        if (!n.current) {
            TipIconButton(R.drawable.ic_lucide_wifi, stringResource(R.string.conn_wifi_join_named, n.ssid), busy = busy, onClick = join)
        } else {
            Box(Modifier.size(48.dp))
        }
    }
}

@Composable
private fun BtRow(d: BtDevice, busy: Boolean, canConnect: Boolean, toggle: () -> Unit) {
    val state = stringResource(if (d.connected) R.string.bt_connected else R.string.bt_not_connected)
    Row(
        Modifier.fillMaxWidth().heightIn(min = 52.dp).semantics { stateDescription = state },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        LIcon(
            when (d.kind) {
                "audio" -> R.drawable.ic_lucide_headphones
                "phone" -> R.drawable.ic_lucide_smartphone
                "computer" -> R.drawable.ic_lucide_monitor
                "input" -> R.drawable.ic_lucide_keyboard
                else -> R.drawable.ic_lucide_bluetooth
            },
            if (d.connected) T.accent else T.text2, 20.dp,
        )
        Column(Modifier.weight(1f)) {
            Text(d.name, color = T.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Muted(state)
        }
        if (d.connected || canConnect) {
            TipIconButton(
                if (d.connected) R.drawable.ic_lucide_bluetooth_off else R.drawable.ic_lucide_bluetooth_connected,
                stringResource(if (d.connected) R.string.bt_disconnect_named else R.string.bt_connect_named, d.name),
                busy = busy, onClick = toggle,
            )
        }
    }
}

/** An icon-only button: [label] shows on a long press and is what TalkBack
 *  reads; a spinner in its place while [busy]. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TipIconButton(@DrawableRes icon: Int, label: String, busy: Boolean = false, onClick: () -> Unit) {
    TooltipBox(
        positionProvider = TooltipDefaults.rememberPlainTooltipPositionProvider(),
        tooltip = { PlainTooltip { Text(label) } },
        state = rememberTooltipState(),
    ) {
        // Stays enabled while busy (a disabled one drops TV focus): clicks are ignored.
        IconButton(onClick = { if (!busy) onClick() }) {
            if (busy) CircularProgressIndicator(Modifier.size(20.dp).padding(1.dp), color = T.accent, strokeWidth = 2.dp)
            else LIcon(icon, T.text, 20.dp, label)
        }
    }
}
