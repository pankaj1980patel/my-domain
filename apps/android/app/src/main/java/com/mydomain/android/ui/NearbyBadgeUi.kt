package com.mydomain.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.mydomain.android.ComputerAudio
import com.mydomain.android.R
import com.mydomain.android.core.Core
import com.mydomain.android.core.NearbyBadge

/** "Nearby · low latency" while a stream with [node] runs on a local link
 *  (nearby media mode), with its latency ("12 ms, was 140 ms"). Nothing
 *  otherwise. */
@Composable
fun NearbyMediaBadge(node: String) {
    val s = Core.nearby[node]
    val latency = NearbyBadge.latency(s)
    val show = NearbyBadge.show(s)
    if (!show && latency == null) return
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        if (show) NearbyPill()
        when (latency) {
            is NearbyBadge.Latency.Was -> Muted(stringResource(R.string.nearby_latency_was, latency.ms, latency.beforeMs))
            is NearbyBadge.Latency.Now -> Muted(stringResource(R.string.nearby_latency, latency.ms))
            null -> {}
        }
    }
}

/** The badge itself (also on the connection map's details). */
@Composable
fun NearbyPill(modifier: Modifier = Modifier) {
    Text(
        stringResource(R.string.nearby_badge),
        modifier = modifier
            .background(T.successSoft, RoundedCornerShape(50))
            .padding(horizontal = 8.dp, vertical = 2.dp),
        style = MaterialTheme.typography.labelSmall,
        color = T.success,
    )
}

/** The computer's sound playing here, in plain words: smooth, a few small
 *  gaps, or choppy (from the dropouts of the last ~10 seconds), with the
 *  numbers behind a tap on "Details". */
@Composable
fun ComputerAudioDetails() {
    val s = ComputerAudio.stats ?: return
    val trouble = s.underruns + s.late + s.outputUnderruns
    val trail = remember { ArrayDeque<Int>() }
    var recent by remember { mutableIntStateOf(0) }
    LaunchedEffect(s) {
        trail.addLast(trouble)
        if (trail.size > 20) trail.removeFirst()
        recent = trouble - (trail.firstOrNull() ?: trouble)
    }
    var open by remember { mutableStateOf(false) }
    val (icon, text) = when {
        recent <= 0 -> R.drawable.ic_lucide_check to R.string.caudio_quality_smooth
        recent <= 3 -> R.drawable.ic_lucide_triangle_alert to R.string.caudio_quality_gaps
        else -> R.drawable.ic_lucide_triangle_alert to R.string.caudio_quality_choppy
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        LIcon(icon, if (recent <= 0) T.success else T.warning, 16.dp)
        Muted(stringResource(text), Modifier.announce())
    }
    Muted(
        stringResource(if (open) R.string.caudio_details_hide else R.string.caudio_details_show),
        Modifier.clickable(role = Role.Button) { open = !open }.minimumInteractiveComponentSize(),
    )
    if (open) {
        Muted(stringResource(R.string.caudio_stats_buffer, s.bufferedMs, s.targetMs))
        Muted(
            stringResource(
                R.string.caudio_stats_loss,
                s.underruns, s.concealedMs, s.recovered.toInt(), s.outputUnderruns, s.plc.toInt(),
            ),
        )
    }
}
