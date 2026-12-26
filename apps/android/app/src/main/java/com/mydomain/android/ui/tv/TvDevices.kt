package com.mydomain.android.ui.tv

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.mydomain.android.R
import com.mydomain.android.core.Core
import com.mydomain.android.ui.ArtAvatar
import com.mydomain.android.ui.EmptyState
import com.mydomain.android.ui.FollowLinksMap
import com.mydomain.android.ui.IconBubble
import com.mydomain.android.ui.Hue
import com.mydomain.android.ui.LabelDot
import com.mydomain.android.ui.Muted
import com.mydomain.android.ui.Pill
import com.mydomain.android.ui.Pills
import com.mydomain.android.ui.SoftCard
import com.mydomain.android.ui.StatusPill
import com.mydomain.android.ui.T
import com.mydomain.android.ui.isOnline
import com.mydomain.android.ui.lastSeenText
import com.mydomain.android.ui.sortedPeers
import com.mydomain.android.ui.viaText

/**
 * Devices on a TV: a grid of device cards (art, name, how it's connected)
 * with the All / Online / Offline filter above, and an "Add a device" card
 * last (the phone's floating button doesn't suit a remote). The D-pad moves
 * across and down the grid; OK opens a device.
 */
@Composable
fun TvDevicesScreen(onOpen: (String) -> Unit, onAdd: () -> Unit) {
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
    val focus = rememberTvFocusMemory()
    LazyVerticalGrid(
        GridCells.Adaptive(300.dp), Modifier.fillMaxSize(),
        contentPadding = PaddingValues(top = 8.dp, bottom = 24.dp, end = 12.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        // The filter only earns its place with a long list (as on the phone).
        if (all.size > 6) item(span = { GridItemSpan(maxLineSpan) }) {
            Pills(
                listOf(
                    Pill("all", stringResource(R.string.devices_all, all.size)),
                    Pill("online", stringResource(R.string.devices_online, online.size)),
                    Pill("offline", stringResource(R.string.devices_offline, offline.size)),
                ),
                filter, { filter = it }, role = Role.RadioButton,
            )
        }
        if (all.isEmpty() && Core.peersLoaded) {
            item(span = { GridItemSpan(maxLineSpan) }) {
                EmptyState(stringResource(R.string.home_empty_title), stringResource(R.string.home_empty_body))
            }
        } else if (list.isEmpty() && all.isNotEmpty()) {
            item(span = { GridItemSpan(maxLineSpan) }) { Muted(stringResource(R.string.devices_none_here), Modifier.padding(8.dp)) }
        }
        itemsIndexed(list, key = { _, n -> n }) { i, n -> DeviceCard(n, Modifier.tvInitialFocus(focus, n, i == 0)) { onOpen(n) } }
        item(key = "add") {
            SoftCard(onClick = onAdd) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconBubble(R.drawable.ic_lucide_plus, Hue.Cyan, 56.dp)
                    Spacer(Modifier.width(14.dp))
                    Text(
                        stringResource(R.string.join_add_device), style = MaterialTheme.typography.titleMedium,
                        color = T.text, fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun DeviceCard(node: String, modifier: Modifier, onOpen: () -> Unit) {
    val name = Core.peerName(node)
    SoftCard(modifier.semantics(mergeDescendants = true) {}, onClick = onOpen) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            ArtAvatar(node, 72.dp)
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    LabelDot(node)
                    Text(
                        name, style = MaterialTheme.typography.titleMedium, color = T.text,
                        fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                }
                StatusPill(node, compact = true)
                (viaText(node) ?: lastSeenText(node))?.let { Muted(it) }
            }
        }
    }
}
