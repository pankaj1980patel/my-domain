package com.mydomain.android.ui

import androidx.compose.ui.Modifier
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.mydomain.android.PhoneAudio
import com.mydomain.android.R

/** Play this phone's media audio on computer (or, [toPhone], phone) [node] ([name]): the
 *  microphone permission (once) and Android's own prompt (every time)
 *  first. While it waits for the other side: Cancel; while it plays: what's
 *  heard and what isn't, and Stop. A "no" or a lost link says why. */
@Composable
fun PhoneAudioTile(node: String, name: String, toPhone: Boolean = false) {
    val ctx = LocalContext.current
    val started = node in PhoneAudio.playingTo
    val playing = started && node in PhoneAudio.heard
    Tile(title = stringResource(if (toPhone) R.string.paudio_send_title else R.string.audio_tile_title)) {
        if (!started) {
            Muted(stringResource(R.string.audio_tile_body, name))
            PhoneAudio.lastStop?.let { Muted(it, Modifier.announce()) }
            SoftButton(
                stringResource(R.string.audio_tile_start, name), { PhoneAudio.playOn(ctx, node) },
                icon = R.drawable.ic_lucide_volume_2,
            )
        } else {
            if (playing) {
                Muted(stringResource(R.string.audio_tile_now, name), Modifier.announce())
            } else {
                Muted(stringResource(R.string.audio_tile_waiting, name), Modifier.announce())
            }
            GhostButton(
                stringResource(if (playing) R.string.audio_stop else R.string.audio_cancel), { PhoneAudio.stopWith(node) },
                icon = R.drawable.ic_lucide_x,
            )
            NearbyMediaBadge(node)
            ViaBluetoothBadge(node)
            if (playing) Muted(stringResource(R.string.audio_tile_hint))
        }
        MuteHereSwitch(node, name)
        AudioRoutePicker(node)
    }
}
