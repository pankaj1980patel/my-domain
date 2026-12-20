package com.mydomain.android.ui

import androidx.compose.ui.Modifier
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.mydomain.android.ComputerAudio
import com.mydomain.android.R

/** Play computer (or, [fromPhone], phone) [node]'s ([name]) sound on this phone and the earbuds on
 *  it. Shows its offer when it made one; while it plays, Stop. */
@Composable
fun ComputerAudioTile(node: String, name: String, fromPhone: Boolean = false) {
    val ctx = LocalContext.current
    val mine = ComputerAudio.playingFrom == node
    val offered = node in ComputerAudio.offers
    Tile(title = stringResource(if (fromPhone) R.string.paudio_hear_title else R.string.caudio_tile_title)) {
        when {
            mine -> {
                Muted(
                    if (ComputerAudio.flowing) stringResource(R.string.caudio_tile_playing, name)
                    else stringResource(if (fromPhone) R.string.paudio_hear_waiting else R.string.caudio_tile_waiting, name),
                    Modifier.announce(),
                )
                GhostButton(
                    stringResource(if (ComputerAudio.flowing) R.string.audio_stop else R.string.audio_cancel),
                    { ComputerAudio.stop() },
                    icon = R.drawable.ic_lucide_x,
                )
                NearbyMediaBadge(node)
                ViaBluetoothBadge(node)
                if (ComputerAudio.flowing) ComputerAudioDetails()
            }
            else -> {
                Muted(
                    if (offered) stringResource(R.string.caudio_tile_offered, name)
                    else stringResource(if (fromPhone) R.string.paudio_hear_body else R.string.caudio_tile_body, name),
                )
                ComputerAudio.lastStop?.let { Muted(it, Modifier.announce()) }
                SoftButton(
                    stringResource(R.string.caudio_tile_start, name), { ComputerAudio.playHere(ctx, node) },
                    icon = R.drawable.ic_lucide_volume_2,
                )
            }
        }
        AudioRoutePicker(node)
    }
}
