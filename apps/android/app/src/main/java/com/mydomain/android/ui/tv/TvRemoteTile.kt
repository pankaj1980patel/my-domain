package com.mydomain.android.ui.tv

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.mydomain.android.R
import com.mydomain.android.core.Core
import com.mydomain.android.core.friendlyError
import com.mydomain.android.ui.LIcon
import com.mydomain.android.ui.LocalToast
import com.mydomain.android.ui.Muted
import com.mydomain.android.ui.T
import com.mydomain.android.ui.Tile
import kotlinx.coroutines.channels.Channel
import org.json.JSONObject

/**
 * This phone as a TV's remote, on the TV's page: a D-pad (arrows and OK),
 * Back and Home, volume, and media keys. Each press is the TV's `key`
 * action ([com.mydomain.android.core.TvRemotePlan] names), played there by
 * [com.mydomain.android.TvRemote]. Presses go one after another in order,
 * and only over a live link: a key that waited for a link and arrived
 * minutes later would press something you no longer mean.
 */
@Composable
fun TvRemoteTile(node: String, name: String, live: Boolean) {
    val toast = LocalToast.current
    val haptic = LocalHapticFeedback.current
    val queue = remember(node) { Channel<String>(Channel.UNLIMITED) }
    LaunchedEffect(node) {
        for (key in queue) {
            try {
                Core.call { it.runAction(node, "key", JSONObject().put("key", key).toString()) }
            } catch (e: Exception) {
                toast(friendlyError(e))
            }
        }
    }
    val press = { key: String ->
        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        queue.trySend(key)
        Unit
    }
    Tile(title = stringResource(R.string.tvr_title)) {
        Muted(stringResource(if (live) R.string.tvr_hint else R.string.tvr_offline, name))
        val enabled = live
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
            // The D-pad: a cross with OK in the middle.
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                RemoteKey(R.drawable.ic_lucide_arrow_up, R.string.tvr_up, "dpad_up", enabled, press)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    RemoteKey(R.drawable.ic_lucide_arrow_left, R.string.tvr_left, "dpad_left", enabled, press)
                    RemoteKey(null, R.string.tvr_ok, "dpad_center", enabled, press, accent = true)
                    RemoteKey(R.drawable.ic_lucide_arrow_right, R.string.tvr_right, "dpad_right", enabled, press)
                }
                RemoteKey(R.drawable.ic_lucide_arrow_down, R.string.tvr_down, "dpad_down", enabled, press)
            }
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                RemoteKey(R.drawable.ic_lucide_chevron_left, R.string.tvr_back, "back", enabled, press, caption = true)
                RemoteKey(R.drawable.ic_lucide_house, R.string.tvr_home, "home", enabled, press, caption = true)
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
            RemoteKey(R.drawable.ic_lucide_volume_1, R.string.tvr_vol_down, "volume_down", enabled, press, caption = true)
            RemoteKey(R.drawable.ic_lucide_volume_x, R.string.tvr_mute, "mute", enabled, press, caption = true)
            RemoteKey(R.drawable.ic_lucide_volume_2, R.string.tvr_vol_up, "volume_up", enabled, press, caption = true)
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
            RemoteKey(R.drawable.ic_lucide_skip_back, R.string.tvr_previous, "previous", enabled, press, caption = true)
            RemoteKey(R.drawable.ic_lucide_play, R.string.tvr_play_pause, "play_pause", enabled, press, caption = true)
            RemoteKey(R.drawable.ic_lucide_skip_forward, R.string.tvr_next, "next", enabled, press, caption = true)
        }
        Muted(stringResource(R.string.tvr_needs, name))
    }
}

/** One round remote key: an icon (or "OK") and, for the smaller keys
 *  ([caption]), its words under it. One button for TalkBack. */
@Composable
private fun RemoteKey(
    @DrawableRes icon: Int?,
    @StringRes words: Int,
    key: String,
    enabled: Boolean,
    press: (String) -> Unit,
    accent: Boolean = false,
    caption: Boolean = false,
) {
    val text = stringResource(words)
    Column(
        Modifier.alpha(if (enabled) 1f else 0.45f).semantics(mergeDescendants = true) { contentDescription = text },
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            Modifier.size(60.dp).clip(CircleShape)
                .background(if (accent) T.accentBg else T.surface2)
                .clickable(enabled = enabled, role = Role.Button) { press(key) },
            contentAlignment = Alignment.Center,
        ) {
            if (icon != null) {
                LIcon(icon, if (accent) T.accentFg else T.text, 26.dp)
            } else {
                Text(text, style = MaterialTheme.typography.titleSmall, color = T.accentFg, fontWeight = FontWeight.ExtraBold)
            }
        }
        if (caption) {
            Text(text, style = MaterialTheme.typography.labelMedium, color = T.text2, maxLines = 1)
        }
    }
}
