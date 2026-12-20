package com.mydomain.android.ui.device

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.mydomain.android.R
import com.mydomain.android.core.Core
import com.mydomain.android.core.DeviceKinds
import com.mydomain.android.core.DeviceStatus
import com.mydomain.android.core.Health
import com.mydomain.android.core.HealthPlan
import com.mydomain.android.ui.CardTitle
import com.mydomain.android.ui.ConnectionTile
import com.mydomain.android.ui.FilesAllowTile
import com.mydomain.android.ui.GhostButton
import com.mydomain.android.ui.InfoTile
import com.mydomain.android.ui.LIcon
import com.mydomain.android.ui.LocalFlatTiles
import com.mydomain.android.ui.LocalToast
import com.mydomain.android.ui.MediaTile
import com.mydomain.android.ui.Muted
import com.mydomain.android.ui.SoftButton
import com.mydomain.android.ui.SoundTile
import com.mydomain.android.ui.T
import com.mydomain.android.ui.hasInfo
import com.mydomain.android.ui.pageKind
import com.mydomain.android.core.friendlyError
import kotlinx.coroutines.launch

/** The bottom sheets the device page opens: panels of features (volume,
 *  media) and the management ones (permissions, health, details). */
enum class DeviceSheetKind { Permissions, Health, Details, Volume, Media }

/**
 * One sheet over the device page. [needs]: the features that wait on a
 * permission or an enabling (for Permissions); [onFix]: runs a row's fix;
 * [onHealth]: opens the full health check; [onSettings]: the device's own
 * settings screen (rename, security, remove).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DeviceSheet(
    kind: DeviceSheetKind,
    node: String,
    name: String,
    st: DeviceStatus?,
    needs: List<Pair<DevFeature, FeatureState>>,
    onFix: (DevFeature, FeatureState) -> Unit,
    onHealth: () -> Unit,
    onSettings: () -> Unit,
    onClose: () -> Unit,
) {
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = kind != DeviceSheetKind.Volume)
    ModalBottomSheet(onDismissRequest = onClose, sheetState = sheet, containerColor = T.bar) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp).navigationBarsPadding()
                .padding(bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            CardTitle(
                stringResource(
                    when (kind) {
                        DeviceSheetKind.Permissions -> R.string.dp_permissions
                        DeviceSheetKind.Health -> R.string.dp_health
                        DeviceSheetKind.Details -> R.string.dp_details
                        DeviceSheetKind.Volume -> R.string.dp_volume
                        DeviceSheetKind.Media -> R.string.media_title
                    },
                ),
            )
            when (kind) {
                DeviceSheetKind.Permissions -> PermissionsPanel(node, name, needs, onFix)
                DeviceSheetKind.Health -> HealthPanel(node, onHealth)
                DeviceSheetKind.Details -> DetailsPanel(node, name, st, onSettings)
                DeviceSheetKind.Volume -> VolumePanel(node, st)
                DeviceSheetKind.Media -> CompositionLocalProvider(LocalFlatTiles provides true) { MediaTile(node, name) }
            }
        }
    }
}

/** Features waiting on a permission or a switch, each with its fix, then
 *  what this phone lets it change. */
@Composable
private fun PermissionsPanel(node: String, name: String, needs: List<Pair<DevFeature, FeatureState>>, onFix: (DevFeature, FeatureState) -> Unit) {
    if (needs.isEmpty()) Muted(stringResource(R.string.dp_perm_none))
    for ((f, s) in needs) {
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
            LIcon(f.icon, T.warning, 22.dp)
            Column(Modifier.weight(1f).padding(start = 12.dp, end = 8.dp)) {
                Text(stringResource(f.title), style = MaterialTheme.typography.titleSmall, color = T.text)
                s.reason?.let { Muted(stringResource(it)) }
            }
            s.fix?.let { fix -> GhostButton(stringResource(fix.label), { onFix(f, s) }, small = true) }
        }
    }
    FilesAllowTile(node, name)
}

/** What the health check found about this device. */
@Composable
private fun HealthPanel(node: String, onHealth: () -> Unit) {
    val problems = HealthPlan.deviceProblems(Health.checks, node)
    if (problems.isEmpty()) {
        Muted(stringResource(R.string.dp_health_ok))
    } else {
        for (c in problems) {
            Row(Modifier.fillMaxWidth().heightIn(min = 40.dp), verticalAlignment = Alignment.CenterVertically) {
                LIcon(R.drawable.ic_lucide_triangle_alert, if (c.bad) T.danger else T.warning, 20.dp)
                Text(
                    c.reason, Modifier.padding(start = 10.dp), style = MaterialTheme.typography.bodyMedium,
                    color = if (c.bad) T.danger else T.text,
                )
            }
        }
    }
    SoftButton(stringResource(R.string.health_open), onHealth, Modifier.fillMaxWidth())
}

/** Model, battery, storage, memory, uptime (InfoTile), how it is reached
 *  (a computer: ConnectionTile), and its settings. */
@Composable
private fun DetailsPanel(node: String, name: String, st: DeviceStatus?, onSettings: () -> Unit) {
    DeviceKinds.describe(node).takeIf { it.isNotEmpty() }?.let { Muted(it) }
    if (st != null && hasInfo(st)) InfoTile(node, name, st)
    if (pageKind(node) == "computer") ConnectionTile(node, name)
    SoftButton(stringResource(R.string.dp_device_settings), onSettings, Modifier.fillMaxWidth(), icon = R.drawable.ic_lucide_settings)
}

/** A slider for the volume when the device reports its range (its media
 *  volume, `volume_set`); else the step buttons of SoundTile. */
@Composable
private fun VolumePanel(node: String, st: DeviceStatus?) {
    val p = Core.nowPlaying[node]
    val max = p?.volumeMax
    val v = p?.volume
    val toast = LocalToast.current
    val scope = rememberCoroutineScope()
    var drag by remember { mutableStateOf<Float?>(null) }
    if (st?.mediaCtl == true && max != null && max > 0 && v != null) {
        val label = stringResource(R.string.dp_volume)
        Slider(
            value = drag ?: v.toFloat(),
            onValueChange = { drag = it },
            onValueChangeFinished = {
                val to = drag?.toLong()
                drag = null
                if (to != null) scope.launch { try { Core.mediaCommand(node, "volume_set", to) } catch (e: Exception) { toast(friendlyError(e)) } }
            },
            valueRange = 0f..max.toFloat(),
            modifier = Modifier.fillMaxWidth().semantics { contentDescription = label },
        )
        Muted(stringResource(R.string.dp_volume_level, (drag ?: v.toFloat()).toInt()))
    }
    if (st != null) CompositionLocalProvider(LocalFlatTiles provides true) { SoundTile(node, st) }
}
