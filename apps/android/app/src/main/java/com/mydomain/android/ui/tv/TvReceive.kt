package com.mydomain.android.ui.tv

import android.content.SharedPreferences
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.mydomain.android.R
import com.mydomain.android.core.ActivityRow
import com.mydomain.android.ui.Attention
import com.mydomain.android.core.Core
import com.mydomain.android.core.niceName
import com.mydomain.android.ui.DeviceListRow
import com.mydomain.android.ui.FollowLinksMap
import com.mydomain.android.ui.Muted
import com.mydomain.android.ui.PrimaryButton
import com.mydomain.android.ui.RecentActivity
import com.mydomain.android.ui.SectionTitle
import com.mydomain.android.ui.SoftButton
import com.mydomain.android.ui.SoftCard
import com.mydomain.android.ui.T
import com.mydomain.android.ui.logoRes
import com.mydomain.android.ui.sortedPeers
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.key

/**
 * How the TV app looks. "Receive only", the default, is one quiet screen:
 * people mostly drive a TV from their phone or computer (send to it, show a
 * screen on it, use the phone as its remote), so the TV needn't show the
 * whole app. "Full" is the rail and every screen, as on a phone.
 * Saved in the app's "md" preferences under [PREF].
 */
object TvMode {
    const val PREF = "tv_mode"
    var receiveOnly by mutableStateOf(true)
        private set
    private var loaded = false

    fun load(prefs: SharedPreferences) {
        if (loaded) return
        loaded = true
        receiveOnly = prefs.getString(PREF, null) != "full"
    }

    fun set(prefs: SharedPreferences, receive: Boolean) {
        loaded = true
        receiveOnly = receive
        prefs.edit().putString(PREF, if (receive) "receive" else "full").apply()
    }
}

/**
 * The receive-only TV screen: the TV's name and whether it's ready on the
 * left, with Messages, Settings and "Open the full app"; on the right, which
 * of your devices are connected now and what came in lately.
 */
@Composable
fun TvReceiveScreen(
    onOpen: (String) -> Unit,
    onActivityRow: (ActivityRow) -> Unit,
    onAddDevice: () -> Unit,
    onMessages: () -> Unit,
    onSettings: () -> Unit,
    onFullApp: () -> Unit,
) {
    val devices = sortedPeers()
    val online = devices.filter { Core.links.containsKey(it) }
    FollowLinksMap()
    Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(56.dp)) {
        // Scrolls when banners leave less room than it needs.
        Column(
            Modifier.weight(1f).fillMaxHeight().verticalScroll(rememberScrollState()).padding(start = 8.dp),
            verticalArrangement = Arrangement.Center,
        ) {
            Image(painterResource(logoRes()), null, Modifier.size(88.dp))
            Spacer(Modifier.height(20.dp))
            Text(
                niceName(Core.me?.name ?: ""), Modifier.semantics { heading() },
                style = MaterialTheme.typography.displaySmall, color = T.text, fontWeight = FontWeight.Bold,
            )
            Spacer(Modifier.height(10.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(12.dp).background(if (online.isEmpty()) T.text3 else T.success, CircleShape))
                Spacer(Modifier.width(10.dp))
                Text(
                    stringResource(if (online.isEmpty()) R.string.tv_receive_waiting else R.string.tv_receive_ready),
                    style = MaterialTheme.typography.titleMedium, color = if (online.isEmpty()) T.text2 else T.success,
                )
            }
            Spacer(Modifier.height(16.dp))
            Muted(stringResource(R.string.tv_receive_hint))
            Spacer(Modifier.height(32.dp))
            // One column, all the same width: a row squeezed the last label.
            Column(Modifier.width(IntrinsicSize.Max), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                val bell = Attention.newMessages
                val full = Modifier.fillMaxWidth()
                SoftButton(
                    stringResource(R.string.top_bell) + if (bell > 0) " · $bell" else "",
                    onMessages, full, icon = R.drawable.ic_lucide_bell,
                )
                SoftButton(stringResource(R.string.tab_settings), onSettings, full, icon = R.drawable.ic_lucide_settings)
                SoftButton(stringResource(R.string.tv_receive_full), onFullApp, full, icon = R.drawable.ic_lucide_layout_grid)
            }
        }
        LazyColumn(
            Modifier.weight(1f).fillMaxSize(),
            contentPadding = PaddingValues(top = 8.dp, bottom = 24.dp, end = 12.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            item { TvSharingCard() }
            item { SectionTitle(stringResource(R.string.tv_receive_connected)) }
            item {
                if (online.isEmpty()) {
                    SoftCard {
                        Muted(stringResource(if (devices.isEmpty()) R.string.tv_receive_no_devices else R.string.tv_receive_none))
                        if (devices.isEmpty() && Core.peersLoaded) {
                            Spacer(Modifier.height(12.dp))
                            PrimaryButton(stringResource(R.string.join_add_device), onAddDevice)
                        }
                    }
                } else {
                    SoftCard(padding = PaddingValues(4.dp)) { online.forEach { n -> key(n) { DeviceListRow(n) { onOpen(n) } } } }
                }
            }
            item { SectionTitle(stringResource(R.string.home_recent)) }
            item { SoftCard(padding = PaddingValues(8.dp)) { RecentActivity(6, onActivityRow) { com.mydomain.android.core.TvPlan.isReceived(it.action) } } }
        }
    }
}
