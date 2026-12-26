package com.mydomain.android.ui.tv

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.mydomain.android.R
import com.mydomain.android.core.ActivityLog
import com.mydomain.android.core.Core
import com.mydomain.android.core.ActivityRow
import com.mydomain.android.ui.DeviceListRow
import com.mydomain.android.ui.DeviceSkeleton
import com.mydomain.android.ui.EmptyState
import com.mydomain.android.ui.FollowLinksMap
import com.mydomain.android.ui.HeroCard
import com.mydomain.android.ui.HomeQuickActions
import com.mydomain.android.ui.KeyRotationPrompt
import com.mydomain.android.ui.Muted
import com.mydomain.android.ui.PrimaryButton
import com.mydomain.android.ui.RecentActivity
import com.mydomain.android.ui.SecureModeHomeCard
import com.mydomain.android.ui.SectionTitle
import com.mydomain.android.ui.SetupResumeCard
import com.mydomain.android.ui.SoftCard
import com.mydomain.android.ui.StatRow
import com.mydomain.android.ui.T
import com.mydomain.android.ui.greeting
import com.mydomain.android.ui.heroPeer
import com.mydomain.android.ui.rememberFileSender
import com.mydomain.android.ui.sortedPeers
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.layout.onSizeChanged
import kotlinx.coroutines.launch

/**
 * Home on a TV: two panes side by side. Left, the device you used last
 * (greeting, cards that need you, its hero, quick actions and stats);
 * right, your devices and recent activity. Each pane scrolls on its own, so
 * the D-pad moves between them with Left and Right. No battery card: a TV
 * has no battery to save (and no "Save battery" banner).
 */
@Composable
fun TvHomeScreen(
    onOpen: (String) -> Unit,
    onOpenFocus: (String, String) -> Unit,
    onRename: (String) -> Unit,
    onDevices: () -> Unit,
    onAddDevice: () -> Unit,
    onActivity: () -> Unit,
    onActivityRow: (ActivityRow) -> Unit,
    onOnboarding: () -> Unit,
) {
    // Re-sorted when peers, links or names change; redrawn only if the order did.
    val devices by remember { derivedStateOf { sortedPeers() } }
    val online by remember { derivedStateOf { devices.count { Core.links.containsKey(it) } } }
    val hero = remember(Core.peers, ActivityLog.version) { heroPeer() }
    val send = rememberFileSender { hero }
    FollowLinksMap()
    val pad = PaddingValues(top = 8.dp, bottom = 24.dp, end = 12.dp)
    // Headers above the first button can't be scrolled back with a D-pad:
    // when that button gets focus, the pane goes to the top.
    val leftList = rememberLazyListState()
    val scope = rememberCoroutineScope()
    var cardsHeight by remember { mutableIntStateOf(0) }
    val toTop = { focused: Boolean -> if (focused) scope.launch { leftList.animateScrollToItem(0) }; Unit }
    Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(24.dp)) {
        LazyColumn(Modifier.weight(1f).fillMaxSize(), state = leftList, contentPadding = pad, verticalArrangement = Arrangement.spacedBy(14.dp)) {
            item {
                Column(Modifier.padding(horizontal = 4.dp)) {
                    Text(
                        stringResource(greeting()), Modifier.semantics { heading() },
                        style = MaterialTheme.typography.headlineMedium, color = T.text, fontWeight = FontWeight.Bold,
                    )
                    if (Core.peersLoaded) {
                        Muted(
                            if (devices.isEmpty()) stringResource(R.string.home_subtitle_empty)
                            else pluralStringResource(R.plurals.home_online_of, devices.size, online, devices.size),
                        )
                    }
                }
            }
            item {
                Column(
                    Modifier.onSizeChanged { cardsHeight = it.height }.onFocusChanged { toTop(it.hasFocus) },
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    TvSharingCard()
                    SetupResumeCard(onOnboarding)
                    KeyRotationPrompt()
                    SecureModeHomeCard()
                }
            }
            if (hero == null) {
                if (Core.peersLoaded) {
                    item {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            EmptyState(stringResource(R.string.home_empty_title), stringResource(R.string.home_empty_body))
                            PrimaryButton(stringResource(R.string.join_add_device), onAddDevice)
                        }
                    }
                } else {
                    item(key = "skeleton") { DeviceSkeleton(rows = 3, hero = true) }
                }
            } else {
                item(key = "hero") {
                    // The first button, unless a card above has one.
                    Box(Modifier.onFocusChanged { toTop(it.hasFocus && cardsHeight == 0) }) {
                        HeroCard(hero, onOpen = { onOpen(hero) }, onRename = { onRename(hero) })
                    }
                }
                item(key = "quick") { HomeQuickActions(hero, send, onOpenFocus) }
                item(key = "stats") { StatRow(hero) { onOpen(hero) } }
            }
        }
        LazyColumn(Modifier.weight(1f).fillMaxSize(), contentPadding = pad, verticalArrangement = Arrangement.spacedBy(14.dp)) {
            if (devices.isNotEmpty()) {
                // The hero is the card on the left: not again here.
                val others = devices.filter { it != hero }
                if (others.isNotEmpty()) {
                    item { SectionTitle(stringResource(R.string.home_title), stringResource(R.string.home_view_all), onDevices) }
                    item {
                        SoftCard(padding = PaddingValues(4.dp)) {
                            others.take(5).forEach { n -> key(n) { DeviceListRow(n) { onOpen(n) } } }
                        }
                    }
                }
                item { SectionTitle(stringResource(R.string.home_recent), stringResource(R.string.home_view_all), onActivity) }
                item { SoftCard(padding = PaddingValues(8.dp)) { RecentActivity(5, onActivityRow) } }
            }
        }
    }
}
