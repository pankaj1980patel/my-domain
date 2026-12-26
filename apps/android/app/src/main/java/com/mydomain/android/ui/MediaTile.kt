package com.mydomain.android.ui

import android.graphics.BitmapFactory
import android.util.Base64
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.mydomain.android.R
import com.mydomain.android.core.Core
import com.mydomain.android.core.MediaPlan
import com.mydomain.android.core.friendlyError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import com.mydomain.android.ui.tv.tvSliderKeys

/**
 * What plays on another of your devices ([node], [name]), with previous /
 * play-pause / next, a seek bar, its volume and which app to show when
 * several play (core `media_command`). While shown it asks the device to
 * keep it posted (`media_watch`, every few minutes); the position runs on
 * here between updates. A device with an older app shows what plays, no
 * controls.
 */
@Composable
fun MediaTile(node: String, name: String) {
    val toast = LocalToast.current
    val scope = rememberCoroutineScope()
    val controls = Core.deviceStatus[node]?.mediaCtl == true
    val p = Core.nowPlaying[node]
    val st = Core.deviceStatus[node]
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    var dragging by remember { mutableStateOf<Float?>(null) }

    LaunchedEffect(node, controls) {
        if (!controls) return@LaunchedEffect
        while (true) {
            Core.awaitOnScreen()
            Core.mediaWatch(node)
            delay(MediaPlan.WATCH_EVERY_MS)
        }
    }
    LaunchedEffect(node) {
        while (true) {
            delay(1000)
            Core.awaitOnScreen()
            now = System.currentTimeMillis()
        }
    }

    fun cmd(action: String, value: Long? = null, session: String? = p?.session) {
        scope.launch {
            try {
                Core.mediaCommand(node, action, value, session)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                toast(friendlyError(e))
            }
        }
    }

    Tile(title = stringResource(R.string.media_title)) {
        if (p == null) {
            // Nothing plays: a fixed picture box keeps the layout the same.
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                ArtBox()
                Muted(stringResource(R.string.media_nothing, name), Modifier.weight(1f))
            }
        } else {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                // Decoded off the main thread, down to the 64 dp it's shown at.
                val artPx = with(androidx.compose.ui.platform.LocalDensity.current) { 64.dp.roundToPx() }
                val art by produceState<androidx.compose.ui.graphics.ImageBitmap?>(null, p.art, artPx) {
                    value = p.art?.let { b64 ->
                        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                            runCatching {
                                val bytes = Base64.decode(b64, Base64.DEFAULT)
                                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                                var sample = 1
                                while (bounds.outWidth / (sample * 2) >= artPx && bounds.outHeight / (sample * 2) >= artPx) sample *= 2
                                val opts = BitmapFactory.Options().apply { inSampleSize = sample }
                                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)?.asImageBitmap()
                            }.getOrNull()
                        }
                    }
                }
                val shown = art
                if (shown != null) {
                    Image(
                        shown, stringResource(R.string.media_art, p.title),
                        Modifier.size(64.dp).clip(RoundedCornerShape(12.dp)), contentScale = ContentScale.Crop,
                    )
                } else {
                    ArtBox()
                }
                Column(Modifier.weight(1f)) {
                    Text(p.title, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    p.artist?.let { Text(it, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                    Muted(
                        stringResource(
                            if (p.playing) R.string.media_playing_in else R.string.media_paused_in,
                            p.app ?: name,
                        ),
                    )
                }
            }
        }
        if (!controls) {
            if (p != null) Muted(stringResource(R.string.media_older_app, name))
            return@Tile
        }
        val duration = p?.duration
        if (p != null && duration != null) {
            val pos = dragging?.let { MediaPlan.seekTarget(it, duration) } ?: p.positionNow(now) ?: 0L
            val label = stringResource(R.string.media_seek)
            Slider(
                value = (pos.toFloat() / duration).coerceIn(0f, 1f),
                onValueChange = { dragging = it },
                onValueChangeFinished = {
                    dragging?.let { cmd("seek", MediaPlan.seekTarget(it, duration)) }
                    dragging = null
                },
                enabled = p.canSeek,
                modifier = Modifier.fillMaxWidth().tvSliderKeys(
                    p.canSeek,
                    onStep = { dragging = ((dragging ?: (pos.toFloat() / duration)) + it * 0.05f).coerceIn(0f, 1f) },
                    onDone = {
                        dragging?.let { cmd("seek", MediaPlan.seekTarget(it, duration)) }
                        dragging = null
                    },
                ).semantics {
                    contentDescription = label
                    stateDescription = MediaPlan.clock(pos)
                },
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Muted(MediaPlan.clock(pos))
                Muted(MediaPlan.clock(duration))
            }
        }
        val playing = p?.playing == true
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SoftButton(
                stringResource(R.string.media_previous), { cmd("previous") }, Modifier.weight(1f),
                enabled = p?.canPrev != false, icon = R.drawable.ic_lucide_skip_back,
            )
            PrimaryButton(
                stringResource(if (playing) R.string.media_pause else R.string.media_play),
                { cmd(if (playing) "pause" else "play") }, Modifier.weight(1f),
                icon = if (playing) R.drawable.ic_lucide_pause else R.drawable.ic_lucide_play,
            )
            SoftButton(
                stringResource(R.string.media_next), { cmd("next") }, Modifier.weight(1f),
                enabled = p?.canNext != false, icon = R.drawable.ic_lucide_skip_forward,
            )
        }
        if (st?.volumeFixed == true) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                LIcon(R.drawable.ic_lucide_info, T.text2, 16.dp)
                Muted(stringResource(R.string.media_volume_fixed))
            }
        } else {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                val down = stringResource(R.string.media_volume_down)
                val up = stringResource(R.string.media_volume_up)
                val max = p?.volumeMax
                val volume = p?.volume ?: st?.volume
                IconButton({ cmd("volume_down", session = null) }) {
                    LIcon(
                        if (volume == 0) R.drawable.ic_lucide_volume_x else R.drawable.ic_lucide_volume_1,
                        T.text, 22.dp, description = down,
                    )
                }
                if (max != null) {
                    val label = stringResource(R.string.media_volume)
                    var level by remember(p?.volume) { mutableStateOf((p?.volume ?: 0).toFloat()) }
                    // No tick for every step: it rounds to a whole level on release.
                    Slider(
                        value = level,
                        onValueChange = { level = it },
                        onValueChangeFinished = { cmd("volume_set", Math.round(level).toLong(), session = null) },
                        valueRange = 0f..max.toFloat(),
                        modifier = Modifier.weight(1f).tvSliderKeys(
                            true,
                            onStep = { level = (Math.round(level) + it).toFloat().coerceIn(0f, max.toFloat()) },
                            onDone = { cmd("volume_set", Math.round(level).toLong(), session = null) },
                        ).semantics {
                            contentDescription = label
                            stateDescription = "${Math.round(level * 100 / max)}%"
                        },
                    )
                } else {
                    Muted(
                        volume?.let { stringResource(R.string.ctl_volume_level, it) } ?: stringResource(R.string.media_volume),
                        Modifier.weight(1f), center = true,
                    )
                }
                IconButton({ cmd("volume_up", session = null) }) {
                    LIcon(R.drawable.ic_lucide_volume_2, T.text, 22.dp, description = up)
                }
            }
            if (st?.audioBlocked == true) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    LIcon(R.drawable.ic_lucide_info, T.text2, 16.dp)
                    Muted(stringResource(R.string.media_volume_blocked))
                }
            }
        }
        if (p != null && p.sessions.size > 1) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                LIcon(R.drawable.ic_lucide_music, T.text2, 16.dp)
                Muted(stringResource(R.string.media_session))
            }
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                p.sessions.forEach { (id, label) ->
                    SoftButton(label, { cmd("session", session = id) }, Modifier.fillMaxWidth(), selected = id == p.session)
                }
            }
        }
    }
}

/** The empty picture: a note in a box the size of the artwork, so the
 *  title doesn't move when the picture arrives. */
@Composable
private fun ArtBox() {
    Box(
        Modifier.size(64.dp).clip(RoundedCornerShape(12.dp)).background(T.surface2),
        contentAlignment = Alignment.Center,
    ) { LIcon(R.drawable.ic_lucide_music, T.text2, 28.dp) }
}
