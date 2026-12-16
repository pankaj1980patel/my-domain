package com.mydomain.android.ui

import com.mydomain.android.core.AppScope
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.foundation.background
import kotlinx.coroutines.delay
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.DisposableEffect
import androidx.compose.foundation.Image
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalContext
import com.mydomain.android.R
import com.mydomain.android.core.Core
import com.mydomain.android.core.DeviceStatus
import com.mydomain.android.core.friendlyError
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.hypot
import androidx.compose.foundation.layout.size
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import com.mydomain.android.core.PicZoom

/** Pointer pixels on the computer per finger pixel on the pad. */
private const val SPEED = 1.6f
/** A touch shorter than this that barely moved is a tap (a click). */
private const val TAP_MS = 250L
private const val TAP_SLOP_PX = 24f
/** Setting: block screenshots while the full-screen pad is open (on by
 *  default), which on many phones also stops the three-finger screenshot
 *  swipe there. */
const val PREF_TOUCHPAD_SECURE = "touchpad_secure"
/** Point & click coordinates go from 0 to this across the screen. */
private const val POINT_SCALE = 10_000
/** How often a watched screen is renewed (the watch lasts 25 s). */
private const val RENEW_MS = 10_000L
/** How far three or four fingers must travel (on average) to be a swipe. */
private const val SWIPE_PX = 120f
/** Two fingers spreading (or moving together) this far decide pinch or scroll. */
private const val PINCH_PX = 36f

/**
 * The phone as a touchpad and keyboard for a computer that lists "input"
 * in its status (see mdcore `features::input`): drag one finger to move the
 * pointer, tap to click (two fingers: right click, three: middle click),
 * drag two fingers to scroll, swipe three or four fingers for the
 * computer's own shortcuts (switch apps or desktops, show all windows, show
 * the desktop), and type into the field. Enlarge opens the pad full screen.
 * Moves go to the core on every touch event; the core batches them.
 */
@Composable
fun TouchpadTile(node: String, status: DeviceStatus) {
    val toast = LocalToast.current
    val scope = rememberCoroutineScope()
    var text by remember { mutableStateOf("") }
    val ctx = LocalContext.current
    val click = { button: String ->
        scope.launch { try { Core.inputClick(node, button) } catch (e: Exception) { toast(friendlyError(e)) } }
        Unit
    }
    val key = { k: String ->
        scope.launch { try { Core.inputKey(node, k) } catch (e: Exception) { toast(friendlyError(e)) } }
        Unit
    }

    Tile(title = stringResource(R.string.touchpad_title)) {
        Muted(
            when (status.inputNeeds) {
                "accessibility" -> stringResource(R.string.touchpad_needs_accessibility)
                "display" -> stringResource(R.string.touchpad_needs_display)
                else -> stringResource(R.string.touchpad_body)
            }
        )
        Pad(node, click, Modifier.fillMaxWidth().height(220.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            GhostButton(stringResource(R.string.touchpad_left_click), { click("left") }, Modifier.weight(1f), small = true)
            GhostButton(stringResource(R.string.touchpad_right_click), { click("right") }, Modifier.weight(1f), small = true)
            GhostButton(stringResource(R.string.touchpad_enlarge), { com.mydomain.android.TouchpadActivity.open(ctx, node) }, Modifier.weight(1f), small = true)
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Field(text, { text = it }, stringResource(R.string.touchpad_type_hint), Modifier.weight(1f))
            Spacer(Modifier.width(8.dp))
            PrimaryButton(stringResource(R.string.touchpad_type), {
                val t = text
                scope.launch {
                    try { Core.inputText(node, t); text = "" } catch (e: Exception) { toast(friendlyError(e)) }
                }
            }, enabled = text.isNotEmpty())
        }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf(
                "left" to R.string.touchpad_key_left, "up" to R.string.touchpad_key_up,
                "down" to R.string.touchpad_key_down, "right" to R.string.touchpad_key_right,
            ).forEach { (k, label) -> GhostButton(stringResource(label), { key(k) }, Modifier.weight(1f), small = true) }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf(
                "enter" to R.string.touchpad_key_enter, "backspace" to R.string.touchpad_key_backspace,
                "esc" to R.string.touchpad_key_esc,
            ).forEach { (k, label) -> GhostButton(stringResource(label), { key(k) }, Modifier.weight(1f), small = true) }
        }
    }
}

/**
 * The full-screen pad (TouchpadActivity): a big pad, buttons for the swipes
 * (some phones keep three-finger swipes for themselves, as a screenshot,
 * and never pass them on), the clicks, and Done.
 */
@Composable
fun FullTouchpad(node: String, onDone: () -> Unit) {
    val toast = LocalToast.current
    val scope = rememberCoroutineScope()
    val click = { button: String ->
        scope.launch { try { Core.inputClick(node, button) } catch (e: Exception) { toast(friendlyError(e)) } }
        Unit
    }
    // The computer's screen behind the pad, while it shares it: watch while
    // this is open, renewing before the watch runs out.
    val status = Core.deviceStatus[node]
    val shares = status?.actions?.contains("screen") == true
    if (shares) {
        LaunchedEffect(node) {
            while (true) {
                Core.awaitOnScreen()
                Core.screenWatch(node, true)
                delay(RENEW_MS)
            }
        }
        DisposableEffect(node) {
            onDispose {
                AppScope.bg("screen unwatch") { Core.screenWatch(node, false) }
                Core.screens.remove(node)
            }
        }
    }
    Column(
        Modifier.fillMaxSize().background(T.bg).safeDrawingPadding().padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (shares) status?.screenNeeds?.let { needs ->
            Muted(
                when (needs) {
                    "screen_recording" -> stringResource(R.string.screen_needs_recording)
                    "grim", "imagemagick" -> stringResource(R.string.screen_needs_tool)
                    else -> stringResource(R.string.screen_needs_other)
                }
            )
        }
        var pointMode by remember { mutableStateOf(false) }
        val shown = Core.screens[node]
        // The picture's zoom; back to fitting when its shape changes.
        var zoom by remember { mutableStateOf(PicZoom()) }
        var padSize by remember { mutableStateOf(0f to 0f) }
        val shape = shown?.let { it.width to it.height }
        LaunchedEffect(shape) { zoom = PicZoom() }
        Pad(
            node, click, Modifier.fillMaxWidth().weight(1f), shown, pointMode,
            zoom = zoom, onZoom = { zoom = it }, onSize = { padSize = it },
        )
        if (shown != null) {
            NearbyMediaBadge(node)
            // Zoom out, back to fitting (the level), zoom in; pinching the pad does it too.
            val (bw, bh) = padSize
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                IconButton({ zoom = zoom.zoomTo(zoom.scale / PicZoom.STEP, bw / 2, bh / 2, bw, bh) }, enabled = zoom.scale > 1f) {
                    LIcon(R.drawable.ic_lucide_minus, tint = if (zoom.scale > 1f) T.text else T.text3, size = 22.dp, description = stringResource(R.string.touchpad_zoom_out))
                }
                GhostButton("${(zoom.scale * 100).toInt()}%", { zoom = PicZoom() }, small = true)
                IconButton({ zoom = zoom.zoomTo(zoom.scale * PicZoom.STEP, bw / 2, bh / 2, bw, bh) }, enabled = zoom.scale < PicZoom.MAX) {
                    LIcon(R.drawable.ic_lucide_plus, tint = if (zoom.scale < PicZoom.MAX) T.text else T.text3, size = 22.dp, description = stringResource(R.string.touchpad_zoom_in))
                }
            }
            GhostButton(
                stringResource(if (pointMode) R.string.touchpad_point_on else R.string.touchpad_point_off),
                { pointMode = !pointMode }, Modifier.fillMaxWidth(), small = true,
            )
        }
        // The swipes as buttons too: some phones keep three-finger
        // swipes for themselves (a screenshot) and never pass them on.
        val swipe = { fingers: Int, dir: String ->
            scope.launch {
                try { Core.inputGesture(node, fingers, dir) } catch (e: Exception) { toast(friendlyError(e)) }
            }
            Unit
        }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            GhostButton(stringResource(R.string.touchpad_prev_app), { swipe(3, "left") }, Modifier.weight(1f), small = true)
            GhostButton(stringResource(R.string.touchpad_next_app), { swipe(3, "right") }, Modifier.weight(1f), small = true)
            GhostButton(stringResource(R.string.touchpad_all_windows), { swipe(3, "up") }, Modifier.weight(1f), small = true)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            // Fingers moving right show the desktop on the left.
            GhostButton(stringResource(R.string.touchpad_prev_desktop), { swipe(4, "right") }, Modifier.weight(1f), small = true)
            GhostButton(stringResource(R.string.touchpad_next_desktop), { swipe(4, "left") }, Modifier.weight(1f), small = true)
            GhostButton(stringResource(R.string.touchpad_show_desktop), { swipe(3, "down") }, Modifier.weight(1f), small = true)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            GhostButton(stringResource(R.string.touchpad_left_click), { click("left") }, Modifier.weight(1f))
            GhostButton(stringResource(R.string.touchpad_right_click), { click("right") }, Modifier.weight(1f))
            PrimaryButton(stringResource(R.string.touchpad_shrink), onDone, Modifier.weight(1f))
        }
    }
}

/**
 * The pad itself. One finger moves, two scroll; a quick touch that barely
 * moved clicks (left, right or middle by fingers). Once three or four
 * fingers are down, nothing moves: where they went decides the swipe, sent
 * when they lift.
 */
@Composable
private fun Pad(
    node: String,
    click: (String) -> Unit,
    modifier: Modifier,
    screen: ImageBitmap? = null,
    pointMode: Boolean = false,
    zoom: PicZoom = PicZoom(),
    onZoom: (PicZoom) -> Unit = {},
    onSize: (Pair<Float, Float>) -> Unit = {},
) {
    val toast = LocalToast.current
    val scope = rememberCoroutineScope()
    // Read inside the touch handler, which isn't restarted when they change.
    val pointing by rememberUpdatedState(pointMode && screen != null)
    val shot by rememberUpdatedState(screen?.let { it.width to it.height })
    val zoomNow by rememberUpdatedState(zoom)
    val setZoom by rememberUpdatedState(onZoom)
    // TalkBack: one stop that says what this is (and the computer's screen
    // when it shows) and points to the buttons, which do the same things.
    val padDesc = stringResource(R.string.a11y_touchpad)
    val screenDesc = stringResource(R.string.screen_desc)
    Box(
        modifier
            .background(T.surface2, MaterialTheme.shapes.small)
            .border(1.dp, T.border, MaterialTheme.shapes.small)
            .clearAndSetSemantics { contentDescription = if (screen != null) "$screenDesc. $padDesc" else padDesc }
            .clipToBounds()
            .onSizeChanged { onSize(it.width.toFloat() to it.height.toFloat()) }
            .pointerInput(node) {
                awaitEachGesture {
                    val at = awaitFirstDown(requireUnconsumed = false).position
                    val start = System.currentTimeMillis()
                    var travelled = 0f
                    var fingers = 1
                    // Where three or four fingers went, on average.
                    var swipeX = 0f
                    var swipeY = 0f
                    // Fractions of a pixel left over, sent with the next move.
                    var restX = 0f
                    var restY = 0f
                    var warned = false
                    // Two fingers: a pinch (they spread or close: the picture
                    // zooms and follows them) or a scroll (they move together),
                    // decided once they've done one or the other far enough.
                    var spread0 = -1f
                    var lastSpread = 0f
                    var lastMid: androidx.compose.ui.geometry.Offset? = null
                    var pinch: Boolean? = null
                    var heldX = 0f
                    var heldY = 0f
                    while (true) {
                        val event = awaitPointerEvent()
                        val down = event.changes.filter { it.pressed }
                        if (down.isEmpty()) break
                        fingers = maxOf(fingers, down.size)
                        var dx = 0f
                        var dy = 0f
                        down.forEach { val d = it.positionChange(); dx += d.x; dy += d.y }
                        dx /= down.size
                        dy /= down.size
                        travelled += abs(dx) + abs(dy)
                        event.changes.forEach { it.consume() }
                        if (fingers >= 3) {
                            swipeX += dx
                            swipeY += dy
                            continue
                        }
                        val two = down.size >= 2
                        if (two && shot != null && pinch != false) {
                            val a = down[0].position
                            val b = down[1].position
                            val spread = hypot(a.x - b.x, a.y - b.y)
                            val mid = androidx.compose.ui.geometry.Offset((a.x + b.x) / 2, (a.y + b.y) / 2)
                            if (spread0 < 0f) {
                                spread0 = spread
                                lastSpread = spread
                                lastMid = mid
                            }
                            if (pinch == null) {
                                heldX += dx
                                heldY += dy
                                when {
                                    abs(spread - spread0) > PINCH_PX -> pinch = true
                                    abs(heldX) + abs(heldY) > PINCH_PX -> {
                                        // A scroll: send what was held back, then go on.
                                        pinch = false
                                        restX -= heldX
                                        restY -= heldY
                                        dx = 0f
                                        dy = 0f
                                    }
                                    else -> continue
                                }
                            }
                            if (pinch == true) {
                                val w = size.width.toFloat()
                                val h = size.height.toFloat()
                                var z = zoomNow
                                if (lastSpread > 0f) z = z.zoomTo(z.scale * spread / lastSpread, mid.x, mid.y, w, h)
                                lastMid?.let { z = z.movedBy(mid.x - it.x, mid.y - it.y, w, h) }
                                setZoom(z)
                                lastSpread = spread
                                lastMid = mid
                                travelled += PINCH_PX // never a click
                                continue
                            }
                        }
                        // Two fingers up scrolls down, as on a laptop's touchpad;
                        // pointing at the picture, one finger swipes it the
                        // same way (a touch screen: a tap clicks, a swipe scrolls).
                        val scrolls = two || pointing
                        restX += if (scrolls) -dx else dx * SPEED
                        restY += if (scrolls) -dy else dy * SPEED
                        val ix = restX.toInt()
                        val iy = restY.toInt()
                        if (ix == 0 && iy == 0) continue
                        restX -= ix
                        restY -= iy
                        val err = if (scrolls) Core.inputScroll(node, ix, iy) else Core.inputMove(node, ix, iy)
                        if (err != null && !warned) {
                            warned = true
                            toast(friendlyError(err))
                        }
                    }
                    val quick = System.currentTimeMillis() - start < TAP_MS
                    val swipe = swipeDir(swipeX, swipeY)
                    // Point & click: a tap puts the pointer where it landed on
                    // the picture, then clicks there.
                    val spot = if (pointing) shot?.let { (w, h) ->
                        val (ux, uy) = zoomNow.toUnzoomed(at.x, at.y)
                        spotOnPicture(androidx.compose.ui.geometry.Offset(ux, uy), size.width, size.height, w, h)
                    } else null
                    when {
                        spot != null && fingers == 1 && quick && travelled < TAP_SLOP_PX -> scope.launch {
                            try {
                                Core.inputPoint(node, spot.first, spot.second)
                                Core.inputClick(node, "left")
                            } catch (e: Exception) { toast(friendlyError(e)) }
                        }
                        fingers >= 3 && swipe != null -> scope.launch {
                            try { Core.inputGesture(node, minOf(fingers, 4), swipe) } catch (e: Exception) { toast(friendlyError(e)) }
                        }
                        quick && travelled < TAP_SLOP_PX -> click(
                            when (fingers) { 1 -> "left"; 2 -> "right"; else -> "middle" }
                        )
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        if (screen != null) {
            Image(
                screen, screenDesc,
                Modifier.fillMaxSize().graphicsLayer {
                    scaleX = zoom.scale
                    scaleY = zoom.scale
                    translationX = zoom.x
                    translationY = zoom.y
                    transformOrigin = TransformOrigin(0f, 0f)
                },
                contentScale = ContentScale.Fit,
            )
        } else {
            Muted(stringResource(R.string.touchpad_pad_hint), center = true)
        }
    }
}

/**
 * Where [at] (in a [boxW] x [boxH] pad) falls on a [picW] x [picH] picture
 * drawn fitted and centred in it: x and y from 0 to 10000 across the
 * picture, or null outside it (in the bars around it).
 */
private fun spotOnPicture(at: androidx.compose.ui.geometry.Offset, boxW: Int, boxH: Int, picW: Int, picH: Int): Pair<Int, Int>? {
    if (picW <= 0 || picH <= 0 || boxW <= 0 || boxH <= 0) return null
    val scale = minOf(boxW.toFloat() / picW, boxH.toFloat() / picH)
    val (w, h) = picW * scale to picH * scale
    val fx = (at.x - (boxW - w) / 2) / w
    val fy = (at.y - (boxH - h) / 2) / h
    if (fx !in 0f..1f || fy !in 0f..1f) return null
    return (fx * POINT_SCALE).toInt() to (fy * POINT_SCALE).toInt()
}

/** "left", "right", "up" or "down" for a swipe that went far enough. */
private fun swipeDir(dx: Float, dy: Float): String? = when {
    maxOf(abs(dx), abs(dy)) < SWIPE_PX -> null
    abs(dx) > abs(dy) -> if (dx < 0) "left" else "right"
    else -> if (dy < 0) "up" else "down"
}
