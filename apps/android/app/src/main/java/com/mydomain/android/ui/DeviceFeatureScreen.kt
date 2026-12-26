package com.mydomain.android.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.mydomain.android.R
import com.mydomain.android.core.Core
import com.mydomain.android.core.DeviceFeature
import com.mydomain.android.core.DeviceFeatures
import com.mydomain.android.ui.tv.LocalIsTv

/**
 * One feature of a device on its own screen: Back and the device's name with
 * the feature's, then the tiles the feature holds (DeviceTiles.kt; the
 * Messages chat fills the screen, a feature with a single tile shows it
 * without a card). [spec] is [DeviceFeatures.encode]'s: the feature, and
 * what to bring up ("msg:<id>" a message, "clip:<id>" a clip, "tile:<id>" a
 * tile, "edit" the name editor). Settings has the name editor, Security
 * and, kept apart at the bottom, Remove. [onLeave]: the device is gone
 * (removed), so leave its screens.
 */
@Composable
fun DeviceFeatureScreen(node: String, spec: String?, onBack: () -> Unit, onLeave: () -> Unit) {
    val (feature, focus) = DeviceFeatures.decode(spec)
    val link = DeviceFeatures.resolve(focus)
    val peer = Core.peers.firstOrNull { it.nodeId == node }
    val name = Core.peerName(node)
    // Its status (what it offers can change the tiles), over a live link only.
    val linked = Core.links.containsKey(node)
    LaunchedEffect(node, linked) { if (linked) runCatching { Core.requestStatus(node) } }
    FollowLinksMap()
    var editing by rememberSaveable(node, spec) { mutableStateOf(link.edit) }
    BackHandler(enabled = editing) { editing = false }

    Column(Modifier.fillMaxSize()) {
        BackBar(
            if (feature == null || peer == null) stringResource(R.string.dev_card_info) else stringResource(featureTitle(feature)),
            onBack,
            subtitle = if (feature == null || peer == null) null else name,
        )
        if (feature == null || peer == null) {
            EmptyState(stringResource(R.string.device_not_found_title), stringResource(R.string.device_not_found_body))
            return
        }
        val kind = pageKind(node)
        val tv = LocalIsTv.current
        val tiles = remember(node, name, link.message, link.clip, kind) {
            deviceTiles(node, name, link.message, link.clip)
                .filter { kind in it.kinds && !(tv && it.id in TV_HIDDEN_TILES) }.associateBy { it.id }
        }
        val st = Core.deviceStatus[node]
        val here = feature.tiles.mapNotNull { tiles[it] }.filter { it.available(st) }
        if (feature.fillsScreen) {
            Box(Modifier.weight(1f).fillMaxWidth()) { here.forEach { it.content(st) } }
            return
        }
        val list = rememberLazyListState()
        // A tile to bring into view (a card's action, a search), once: it may
        // only be there when its status arrives, and coming back keeps your place.
        var jumped by rememberSaveable(node, spec) { mutableStateOf(false) }
        val at = here.indexOfFirst { it.id == link.tile }
        LaunchedEffect(at >= 0) {
            if (jumped || at < 0) return@LaunchedEffect
            // Settings has its name, security and remove cards first.
            list.scrollToItem(at + if (feature == DeviceFeature.Settings) 3 else 0)
            jumped = true
        }
        CompositionLocalProvider(LocalFlatTiles provides (here.size == 1 && !feature.own)) {
            LazyColumn(
                Modifier.weight(1f).fillMaxWidth(),
                state = list,
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (feature == DeviceFeature.Settings) {
                    item(key = "label") { NameRow(node, name, editing) { editing = it } }
                    // Compare security keys with it; "Verified" once you have.
                    item(key = "verify") { Tile(title = stringResource(R.string.dev_security)) { VerifyRow(node) } }
                    // Remove it for good (asks first; "Allow again" in Settings),
                    // apart at the very bottom.
                    item(key = "remove") {
                        Column {
                            Spacer(Modifier.height(24.dp))
                            Tile(title = stringResource(R.string.dev_remove_title)) {
                                Muted(stringResource(R.string.dev_remove_hint))
                                RemoveDeviceRow(node, name, onLeave)
                            }
                        }
                    }
                }
                for (t in here) item(key = t.id) { t.content(st) }
                if (here.isEmpty() && !feature.own) item { Muted(stringResource(R.string.dev_feature_gone, name)) }
            }
        }
    }
}

/** Settings' first card: its name (and icon, colour) with Rename, which
 *  opens the editor in place. */
@Composable
private fun NameRow(node: String, name: String, editing: Boolean, setEditing: (Boolean) -> Unit) {
    if (editing) {
        DeviceLabelEditor(node) { setEditing(false) }
    } else {
        Tile(title = stringResource(R.string.dev_rename)) {
            Muted(name)
            SoftButton(stringResource(R.string.dev_rename), { setEditing(true) }, Modifier.fillMaxWidth())
        }
    }
}
