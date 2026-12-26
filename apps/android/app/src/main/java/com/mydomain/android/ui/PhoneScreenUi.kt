package com.mydomain.android.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.activity.compose.BackHandler
import kotlin.math.roundToInt
import com.mydomain.android.core.ScreenPlayer
import com.mydomain.android.core.PicZoom
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.layout.layout
import androidx.compose.foundation.shape.RoundedCornerShape
import android.view.WindowManager
import android.view.SurfaceView
import android.view.SurfaceHolder
import com.mydomain.android.core.AppScope
import com.mydomain.android.PhoneScreenActivity
import com.mydomain.android.R
import com.mydomain.android.core.Core
import com.mydomain.android.core.DeviceStatus
import com.mydomain.android.core.PhoneScreenPlan
import com.mydomain.android.core.friendlyError
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject
import com.mydomain.android.ui.tv.LocalIsTv

/** The watch lasts 25 s at the phone: renewed this often (core `RENEW_EVERY`). */
private const val RENEW_MS = 10_000L

/** Another phone's page: view its screen (and control it, when it allows). */
@Composable
fun PhoneScreenTile(node: String, name: String, status: DeviceStatus?) {
    val ctx = LocalContext.current
    val control = controlOf(status)
    val body = if (isComputer(status)) R.string.phone_screen_body_computer else R.string.phone_screen_body
    Tile(title = stringResource(R.string.phone_screen_title)) {
        Muted(stringResource(body, name))
        controlHint(control, name)?.let { Muted(it) }
        SoftButton(
            stringResource(R.string.phone_screen_view),
            { PhoneScreenActivity.open(ctx, node) },
            icon = R.drawable.ic_lucide_monitor_smartphone,
        )
    }
}

private fun isComputer(st: DeviceStatus?) = st?.platform == "desktop"

/** A computer's screen is only watched here (its touchpad controls it). */
private fun controlOf(st: DeviceStatus?): PhoneScreenPlan.Control =
    if (isComputer(st)) PhoneScreenPlan.Control.UNKNOWN else PhoneScreenPlan.control(st != null, st?.screenSend == true, st?.helper == true, st?.screenControl == true)

@Composable
private fun controlHint(c: PhoneScreenPlan.Control, name: String): String? = when (c.takeUnless {
    // Watching from a TV: nothing to tap or swipe with, only why it's view only.
    LocalIsTv.current && it != PhoneScreenPlan.Control.NEEDS_HELPER
}) {
    PhoneScreenPlan.Control.OK -> stringResource(R.string.phone_screen_control_ok)
    PhoneScreenPlan.Control.NEEDS_HELPER -> stringResource(R.string.phone_screen_control_helper, name)
    PhoneScreenPlan.Control.NOT_ALLOWED -> stringResource(R.string.phone_screen_control_allow, name)
    PhoneScreenPlan.Control.UNKNOWN, null -> null
}

/**
 * The full-screen viewer. Watches while it shows (renewing), draws each
 * picture as it comes (never kept), and ends the watch when closed. When no
 * picture comes for a while after the first, the phone stopped sharing: it
 * says so and stops renewing, so "Watch again" asks the phone again.
 *
 * A press on the picture goes to the phone as a tap, long press or swipe
 * (core `phone_touch`, in ten-thousandths of the picture); Back, Home and
 * Recents are the phone's "key" action. Both only while the phone says its
 * helper is on and its owner allows control.
 */
@Composable
fun PhoneScreenViewer(node: String, onClose: () -> Unit) {
    val ctx = LocalContext.current
    val toast = LocalToast.current
    val scope = rememberCoroutineScope()
    val name = Core.peerName(node)
    val status = Core.deviceStatus[node]
    // Each new picture is read only where it's drawn (ScreenFrame below):
    // here just whether there is one, so the bar and buttons don't redraw
    // with every frame.
    val hasFrame by remember(node) { derivedStateOf { screenShape(node) != null } }
    val lost = ScreenPlayer.lost[node] == true
    val control = controlOf(status)
    val localTv = LocalIsTv.current
    val computer = isComputer(status)

    // When the last picture came: not state (it changes every frame); read
    // by the once-a-second `now` tick.
    val lastFrame = remember { longArrayOf(0L) }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    // Bumped by "Watch again": the watch starts over.
    var round by remember { mutableIntStateOf(0) }
    var failure by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(node) {
        snapshotFlow { Core.screens[node] }.collect { if (it != null) lastFrame[0] = System.currentTimeMillis() }
    }
    LaunchedEffect(Unit) {
        while (true) {
            delay(1_000)
            // Video frames change no state: their arrival is read here.
            lastFrame[0] = maxOf(lastFrame[0], ScreenPlayer.lastFrameAt(node))
            now = System.currentTimeMillis()
        }
    }
    val ended = PhoneScreenPlan.stalled(lastFrame[0], now)

    // Watch while this shows and the phone still shares; stop renewing once
    // it stopped (a renewal would keep its old watch alive, and it would
    // never ask its owner again).
    LaunchedEffect(node, round, ended) {
        if (ended) {
            AppScope.bg("screen unwatch") { Core.screenWatch(node, false) }
            Core.screens.remove(node)
            Core.cursors.remove(node)
            return@LaunchedEffect
        }
        while (true) {
            Core.awaitOnScreen()
            failure = Core.screenWatch(node, true)?.let { friendlyError(it) }
            delay(RENEW_MS)
        }
    }
    // Status is asked for, never pushed: once when the picture starts, so
    // this shows whether control is on for this share.
    val showing = hasFrame
    LaunchedEffect(node, round, showing) { if (showing) runCatching { Core.requestStatus(node) } }
    DisposableEffect(node) {
        onDispose {
            AppScope.bg("screen unwatch") { Core.screenWatch(node, false) }
            Core.screens.remove(node)
            Core.cursors.remove(node)
        }
    }
    BackHandler(onBack = onClose)

    // A TV takes its remote's keys (D-pad, OK, Back, Home) whenever it's
    // linked, control or not (TvRemote): the arrows below steer it.
    val tv = com.mydomain.android.core.DeviceKinds.kinds[node]?.form == "tv"
    val tvKeys = tv && Core.links.containsKey(node)
    val keys = control == PhoneScreenPlan.Control.OK || tvKeys
    // In order: one press after another, as on a remote.
    val keyOrder = remember { kotlinx.coroutines.sync.Mutex() }
    val key = { k: String ->
        scope.launch {
            keyOrder.lock()
            try { Core.runAction(node, "key", JSONObject().put("key", k)) } catch (e: Exception) { toast(friendlyError(e)) } finally { keyOrder.unlock() }
        }
        Unit
    }

    Column(Modifier.fillMaxSize().background(T.bg).safeDrawingPadding().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            stringResource(R.string.phone_screen_viewing, name),
            style = MaterialTheme.typography.titleMedium, color = T.text,
        )
        var box by remember { mutableStateOf(0f to 0f) }
        val shows = !ended && hasFrame
        val endedNow = rememberUpdatedState(ended)
        val canTouch = rememberUpdatedState(keys && shows)
        val desc = stringResource(R.string.phone_screen_desc, name)
        Box(
            Modifier.fillMaxWidth().weight(1f)
                .onSizeChanged { box = it.width.toFloat() to it.height.toFloat() }
                .pointerInput(node) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        var last = down
                        // Follow the first finger until it lifts.
                        while (true) {
                            val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                            last = change
                            if (!change.pressed) break
                        }
                        val img = if (endedNow.value) null else screenShape(node)
                        if (!canTouch.value || img == null) return@awaitEachGesture
                        val (vw, vh) = box
                        val from = PhoneScreenPlan.spot(down.position.x, down.position.y, vw, vh, img.first, img.second)
                            ?: return@awaitEachGesture
                        val to = PhoneScreenPlan.spot(last.position.x, last.position.y, vw, vh, img.first, img.second, clamp = true)
                            ?: return@awaitEachGesture
                        val ms = (last.uptimeMillis - down.uptimeMillis).coerceAtLeast(0L)
                        scope.launch {
                            try { Core.phoneTouch(node, from.first, from.second, to.first, to.second, ms) } catch (e: Exception) { toast(friendlyError(e)) }
                        }
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            // Always there while watching: the decoder needs its surface.
            if (!ended) ScreenFrame(node, desc)
            if (shows) {
                ScreenPointer(node)
                if (lost) LostPicture(node) { round++ }
            } else if (ended) {
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.phone_screen_stopped, name), color = T.text, textAlign = TextAlign.Center, modifier = Modifier.announce())
                    Muted(stringResource(R.string.phone_screen_stopped_hint), center = true)
                    SoftButton(stringResource(R.string.phone_screen_again), {
                        lastFrame[0] = 0L
                        failure = null
                        round++
                    }, icon = R.drawable.ic_lucide_monitor_smartphone)
                }
            } else {
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        failure ?: stringResource(R.string.phone_screen_waiting, name),
                        color = T.text, textAlign = TextAlign.Center, modifier = Modifier.announce(),
                    )
                    if (failure == null && !computer) Muted(stringResource(R.string.phone_screen_waiting_hint), center = true)
                }
            }
        }
        // From a TV, control of a phone is only taps (no touch screen here); a
        // TV's keys work with the D-pad.
        val canAsk = control == PhoneScreenPlan.Control.NOT_ALLOWED && hasFrame && (tv || !localTv)
        if (!canAsk) controlHint(control, name)?.let { Muted(it, Modifier.fillMaxWidth(), center = true) }
        // Not allowed yet: ask for it. A TV allows it at once; a phone asks
        // its owner (then this checks back a few times while they answer).
        if (canAsk) {
            SoftButton(stringResource(R.string.phone_screen_control_it), {
                scope.launch {
                    try {
                        // Asks, then reads its status once (runAction).
                        Core.runAction(node, "screen_control")
                        if (controlOf(Core.deviceStatus[node]) != PhoneScreenPlan.Control.OK) {
                            toast(ctx.getString(R.string.phone_screen_control_asked, name))
                        }
                    } catch (e: Exception) {
                        toast(friendlyError(e))
                    }
                }
            }, Modifier.align(Alignment.CenterHorizontally), icon = R.drawable.ic_lucide_mouse_pointer_2)
        }
        if (tv) {
            // The TV's D-pad: arrows round OK.
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                KeyButton(R.drawable.ic_lucide_arrow_left, stringResource(R.string.tvr_left), tvKeys) { key("dpad_left") }
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    KeyButton(R.drawable.ic_lucide_arrow_up, stringResource(R.string.tvr_up), tvKeys) { key("dpad_up") }
                    SoftButton(stringResource(R.string.tvr_ok), { key("dpad_center") }, enabled = tvKeys)
                    KeyButton(R.drawable.ic_lucide_arrow_down, stringResource(R.string.tvr_down), tvKeys) { key("dpad_down") }
                }
                KeyButton(R.drawable.ic_lucide_arrow_right, stringResource(R.string.tvr_right), tvKeys) { key("dpad_right") }
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
            if (!computer) {
                KeyButton(if (tv) R.drawable.ic_lucide_chevron_left else R.drawable.ic_lucide_arrow_left, stringResource(R.string.phone_screen_back), keys) { key("back") }
                KeyButton(R.drawable.ic_lucide_house, stringResource(R.string.phone_screen_home), keys) { key("home") }
                // A TV has no recent-apps key.
                if (!tv) KeyButton(R.drawable.ic_lucide_square, stringResource(R.string.phone_screen_recents), keys) { key("recents") }
                Spacer(Modifier.width(8.dp))
            }
            KeyButton(R.drawable.ic_lucide_x, stringResource(R.string.phone_screen_close), true, onClose)
        }
    }
}

@Composable
private fun KeyButton(icon: Int, label: String, enabled: Boolean, onClick: () -> Unit) {
    IconButton(onClick, enabled = enabled) {
        LIcon(icon, tint = if (enabled) T.text else T.text3, size = 26.dp, description = label)
    }
}

/** The picture's width and height ([node]'s newest JPEG, else its video);
 *  null before either. */
fun screenShape(node: String): Pair<Int, Int>? =
    Core.screens[node]?.let { it.width to it.height } ?: ScreenPlayer.shapes[node]

/** [node]'s screen: its video, or the newest JPEG over it. The only part
 *  that redraws with each picture. */
@Composable
private fun ScreenFrame(node: String, desc: String) {
    val shape by remember(node) { derivedStateOf { screenShape(node) } }
    ScreenSurface(node, Modifier.videoBox(shape, PicZoom()).semantics { contentDescription = desc })
    val img = Core.screens[node] ?: return
    Image(img, null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
}

/** A computer's pointer, which its picture leaves out. */
@Composable
private fun ScreenPointer(node: String) {
    val at = Core.cursors[node] ?: return
    val (pw, ph) = screenShape(node) ?: return
    Canvas(Modifier.fillMaxSize()) {
        val spot = pictureSpot(at[0] / 10_000f, at[1] / 10_000f, size.width.toInt(), size.height.toInt(), pw, ph)
        spot?.let { (x, y) -> drawPointer(x, y, 20.dp.toPx()) }
    }
}

/** The SurfaceView [ScreenPlayer] draws [node]'s video into. */
@Composable
fun ScreenSurface(node: String, modifier: Modifier) {
    AndroidView(
        factory = { ctx ->
            SurfaceView(ctx).apply {
                // Screenshots blocked there: the video's surface too.
                val flags = (ctx as? android.app.Activity)?.window?.attributes?.flags ?: 0
                setSecure(flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
                holder.addCallback(object : SurfaceHolder.Callback {
                    override fun surfaceCreated(h: SurfaceHolder) = ScreenPlayer.surface(node, h.surface)
                    override fun surfaceChanged(h: SurfaceHolder, format: Int, width: Int, height: Int) {}
                    override fun surfaceDestroyed(h: SurfaceHolder) = ScreenPlayer.surfaceGone(node, h.surface)
                })
            }
        },
        modifier = modifier,
    )
}

/** Lays a [shape] picture out fitted and centred in the whole box, then
 *  zoomed (a SurfaceView can't be scaled by a graphics layer). Before the
 *  shape is known it's a dot: there, and out of sight. */
fun Modifier.videoBox(shape: Pair<Int, Int>?, zoom: PicZoom): Modifier = layout { measurable, c ->
    val (bw, bh) = c.maxWidth to c.maxHeight
    val (pw, ph) = shape ?: (1 to 1)
    val fit = if (shape == null) 1f else minOf(bw.toFloat() / pw, bh.toFloat() / ph)
    val (w, h) = pw * fit to ph * fit
    val placed = measurable.measure(
        Constraints.fixed((w * zoom.scale).roundToInt(), (h * zoom.scale).roundToInt()),
    )
    layout(bw, bh) {
        placed.place(
            ((bw - w) / 2 * zoom.scale + zoom.x).roundToInt(),
            ((bh - h) / 2 * zoom.scale + zoom.y).roundToInt(),
        )
    }
}

/** The picture stopped and couldn't be recovered. */
@Composable
fun LostPicture(node: String, onAgain: () -> Unit) {
    Column(
        Modifier.background(T.bg.copy(alpha = 0.85f), RoundedCornerShape(16.dp)).padding(12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(stringResource(R.string.phone_screen_lost), color = T.text, modifier = Modifier.announce())
        SoftButton(stringResource(R.string.phone_screen_again), {
            ScreenPlayer.retry(node)
            onAgain()
        }, icon = R.drawable.ic_lucide_refresh_cw)
    }
}
