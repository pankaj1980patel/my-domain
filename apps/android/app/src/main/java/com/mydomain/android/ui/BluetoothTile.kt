package com.mydomain.android.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.mydomain.android.R
import com.mydomain.android.core.BtDevice
import com.mydomain.android.core.Core
import com.mydomain.android.core.DeviceStatus
import com.mydomain.android.core.friendlyError
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject

/** How long a connect or disconnect shows its spinner without the device's
 *  status saying it changed (the device pushes its status when it does). */
private const val BT_WAIT_MS = 20_000L

/**
 * Another device's Bluetooth: its switch, and its paired devices with
 * Connect / Disconnect. The list and states are what it reports
 * (`bt_devices`, pushed to this phone when they change).
 */
@Composable
internal fun BluetoothTile(node: String, st: DeviceStatus) {
    val toast = LocalToast.current
    val scope = rememberCoroutineScope()
    // Devices asked to change, until the status shows the change (or a while).
    val waiting = remember { mutableStateMapOf<String, Boolean>() }
    var powerWait by remember { mutableStateOf<Boolean?>(null) }
    LaunchedEffect(st.btDevices) {
        st.btDevices.forEach { d -> if (waiting[d.id] == d.connected) waiting.remove(d.id) }
    }
    LaunchedEffect(st.bluetooth) { if (powerWait == st.bluetooth) powerWait = null }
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
    Tile(title = stringResource(R.string.bt_title)) {
        val on = st.bluetooth
        if ("radio" in st.actions && on != null) {
            SwitchRow(
                label = stringResource(R.string.radio_bluetooth),
                checked = powerWait ?: on,
                icon = R.drawable.ic_lucide_bluetooth,
                enabled = powerWait == null,
            ) { want ->
                powerWait = want
                run("radio", JSONObject().put("what", "bluetooth").put("on", want)) { powerWait = null }
                scope.launch { delay(BT_WAIT_MS); powerWait = null }
            }
        }
        if (st.btDevices.isEmpty()) {
            Muted(stringResource(R.string.bt_none))
        }
        if (on == false && st.btDevices.isNotEmpty()) {
            Muted(stringResource(R.string.bt_off_hint))
        }
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            // Connected ones first, then by name.
            for (d in st.btDevices.sortedWith(compareBy<BtDevice>({ !it.connected }, { it.name.lowercase() }))) {
                BtRow(d, busy = d.id in waiting, canConnect = on != false) {
                    val want = !d.connected
                    waiting[d.id] = want
                    run(if (want) "bt_connect" else "bt_disconnect", JSONObject().put("id", d.id)) { waiting.remove(d.id) }
                    scope.launch { delay(BT_WAIT_MS); if (waiting[d.id] == want) waiting.remove(d.id) }
                }
            }
        }
    }
}

@Composable
private fun BtRow(d: BtDevice, busy: Boolean, canConnect: Boolean, toggle: () -> Unit) {
    val state = stringResource(if (d.connected) R.string.bt_connected else R.string.bt_not_connected)
    Row(
        Modifier.fillMaxWidth().heightIn(min = 52.dp).semantics { stateDescription = state },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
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
        if (busy) {
            CircularProgressIndicator(Modifier.size(20.dp), color = T.accent, strokeWidth = 2.dp)
        } else if (d.connected || canConnect) {
            GhostButton(
                stringResource(if (d.connected) R.string.bt_disconnect else R.string.bt_connect),
                toggle, small = true,
            )
        }
    }
}
