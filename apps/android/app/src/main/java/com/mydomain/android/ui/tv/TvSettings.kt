package com.mydomain.android.ui.tv

import android.content.SharedPreferences
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.mydomain.android.R
import com.mydomain.android.core.Core
import com.mydomain.android.core.TvPlan
import com.mydomain.android.ui.BackBar
import com.mydomain.android.ui.IconBubble
import com.mydomain.android.ui.Muted
import com.mydomain.android.ui.NavRow
import com.mydomain.android.ui.SettingsGroup
import com.mydomain.android.ui.SettingsGroupPage
import com.mydomain.android.ui.SoftCard
import com.mydomain.android.ui.T
import com.mydomain.android.BuildConfig
import androidx.compose.foundation.focusGroup
import androidx.compose.runtime.remember
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester

/**
 * Settings on a TV, as master-detail: the groups down the left (the signed-in
 * account first), the page of whichever group has focus on the right. Moving
 * Up and Down the list changes the page; Right (or OK) goes into it. Back
 * leaves Settings, from anywhere on it. The groups a TV has no use for
 * ([TvPlan.hiddenSettingsGroups]: Save battery) are left out.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun TvSettingsScreen(
    prefs: SharedPreferences,
    onAutomations: () -> Unit,
    onSetup: () -> Unit,
    onHealth: () -> Unit,
    onOnboarding: () -> Unit,
    onHelp: () -> Unit,
    focus: String?,
    onBack: () -> Unit,
) {
    val groups = SettingsGroup.entries.filter { it.name !in TvPlan.hiddenSettingsGroups }
    var selected by rememberSaveable(focus) { mutableStateOf((SettingsGroup.of(focus) ?: SettingsGroup.Account).name) }
    val group = groups.firstOrNull { it.name == selected } ?: SettingsGroup.Account
    val memory = rememberTvFocusMemory()
    val current = remember { FocusRequester() }
    Column(Modifier.fillMaxSize()) {
        BackBar(stringResource(R.string.settings_title), onBack)
        Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(24.dp)) {
            Column(
                Modifier.width(380.dp).fillMaxHeight()
                    // Back into the list (Left from the page) lands on the chosen
                    // group, not the card level with where you were.
                    .focusProperties { enter = { current } }.focusGroup()
                    .verticalScroll(rememberScrollState()).padding(end = 4.dp, bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                groups.forEach { g ->
                    val title = if (g == SettingsGroup.Account) {
                        Core.session?.username ?: prefs.getString("user", null) ?: stringResource(g.title)
                    } else {
                        stringResource(g.title)
                    }
                    val sub = if (g == SettingsGroup.Account) stringResource(g.title) else stringResource(g.sub)
                    // Focus (not only OK) chooses the page, so the right side follows
                    // the list as you move down it.
                    Column(Modifier.onFocusChanged { if (it.hasFocus) selected = g.name }) {
                        SoftCard(
                            (if (g == group) Modifier.focusRequester(current) else Modifier)
                                .tvInitialFocus(memory, g.name, g == group),
                            onClick = { selected = g.name },
                            color = if (g == group) T.surfaceSelected else T.surface,
                            padding = androidx.compose.foundation.layout.PaddingValues(10.dp),
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                IconBubble(if (g == SettingsGroup.Phone) R.drawable.ic_lucide_monitor else g.icon, g.hue, 44.dp)
                                Spacer(Modifier.width(12.dp))
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        title, style = MaterialTheme.typography.titleSmall,
                                        color = if (g == group) T.accentFg else T.text, maxLines = 1,
                                    )
                                    Muted(sub)
                                }
                            }
                        }
                    }
                }
                NavRow(
                    R.drawable.ic_lucide_circle_help, com.mydomain.android.ui.Hue.Cyan, stringResource(R.string.help_title),
                    null, onClick = onHelp,
                )
                Muted(stringResource(R.string.settings_version, BuildConfig.VERSION_NAME), Modifier.padding(start = 8.dp))
            }
            key(group) {
                Column(
                    Modifier.weight(1f).fillMaxHeight().verticalScroll(rememberScrollState()).padding(end = 8.dp, bottom = 24.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    SettingsGroupPage(group, prefs, focus, onAutomations, onSetup, onHealth, onOnboarding)
                }
            }
        }
    }
}
