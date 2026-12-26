package com.mydomain.android.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.mydomain.android.PhoneScreenActivity
import com.mydomain.android.ui.tv.LocalIsTv
import com.mydomain.android.R
import com.mydomain.android.core.Core
import com.mydomain.android.core.DeviceFeature
import com.mydomain.android.core.FrequentUse

/**
 * Home's "Frequently used": the device features you open most (learnt as
 * you go: FrequentUse), two to a line, each one tap to that device's
 * feature, e.g. "Remote · Living Room". Nothing until something has been
 * opened twice.
 */
@Composable
fun FrequentShortcuts(onOpenFocus: (String, String) -> Unit) {
    val ctx = LocalContext.current
    val tv = LocalIsTv.current
    val peers = Core.peers
    val top = remember(FrequentUse.version, peers) {
        FrequentUse.top(ctx, 4) { u -> peers.any { it.nodeId == u.node } && DeviceFeature.of(u.feature) != null }
    }
    if (top.isEmpty()) return
    // All for one device: its name once in the title, not under each tile.
    val one = top.map { it.node }.distinct().singleOrNull()
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        SectionTitle(if (one != null) stringResource(R.string.frequent_title_for, Core.peerName(one)) else stringResource(R.string.frequent_title))
        for (row in top.chunked(2)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                for (u in row) {
                    val f = DeviceFeature.of(u.feature) ?: continue
                    SoftCard(Modifier.weight(1f), onClick = {
                        FrequentUse.opened(ctx, u.node, f)
                        // Another phone's or TV's screen opens at once, as on its
                        // page; a computer's too on a TV, which only watches it.
                        val st = Core.deviceStatus[u.node]
                        val watch = st?.platform == "android" || (tv && st != null && "screen" in st.actions)
                        if (f == DeviceFeature.Screen && watch) {
                            PhoneScreenActivity.open(ctx, u.node)
                        } else {
                            onOpenFocus(u.node, "tab:" + f.key)
                        }
                    }, padding = PaddingValues(12.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            IconBubble(featureIcon(f), featureHue(f), 36.dp)
                            Spacer(Modifier.width(10.dp))
                            Column(Modifier.weight(1f)) {
                                Text(
                                    stringResource(featureTitle(f)), style = MaterialTheme.typography.titleSmall, color = T.text,
                                    fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis,
                                )
                                if (one == null) {
                                    Text(
                                        Core.peerName(u.node), style = MaterialTheme.typography.bodySmall, color = T.text2,
                                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }
                }
                if (row.size == 1) Spacer(Modifier.weight(1f))
            }
        }
    }
}
