package com.mydomain.android.ui

import com.mydomain.android.core.AppScope
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.foundation.background
import kotlinx.coroutines.delay
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.DisposableEffect
import androidx.compose.foundation.Image
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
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
import com.mydomain.android.core.ScreenPlayer
import com.mydomain.android.core.VirtualCursor
import android.content.res.Configuration
import android.os.SystemClock
import android.content.pm.ActivityInfo
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.sp

/** Pointer pixels on the computer per finger pixel on the pad, unless set
 *  otherwise (the settings' pointer speed; scroll speed multiplies scrolls). */
private const val DEFAULT_SPEED = 1.6f
private const val PREF_POINTER_SPEED = "touchpad_pointer_speed"
private const val PREF_SCROLL_SPEED = "touchpad_scroll_speed"
/** The computer's screen as the phone asks for it: picture quality and how often. */
private const val PREF_QUALITY = "touchpad_quality"
private const val PREF_SPEED = "touchpad_speed"
/** A tool button: smaller than Material's 48 dp so the row fits a phone upright. */
private val TOOL = 42.dp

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
                "wayland_input" -> stringResource(R.string.touchpad_needs_wayland)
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
 * The full-screen pad (TouchpadActivity). Upright: the computer's screen
 * (the pad), a row of tools, then the keyboard or the swipe and click
 * buttons. Sideways: the screen fills the phone and the tools float over
 * it (hide them to see it all), the keyboard laid over the bottom, see-
 * through. The computer's pointer is drawn here ([VirtualCursor]); zoomed
 * in, the picture follows it.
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
    val ctx = LocalContext.current
    val prefs = remember { ctx.getSharedPreferences("md", android.content.Context.MODE_PRIVATE) }
    var quality by remember { mutableStateOf(prefs.getString(PREF_QUALITY, "medium") ?: "medium") }
    var speed by remember { mutableStateOf(prefs.getString(PREF_SPEED, "normal") ?: "normal") }
    if (shares) {
        // A new choice asks again at once.
        LaunchedEffect(node, quality, speed) {
            while (true) {
                Core.awaitOnScreen()
                Core.screenWatchWith(node, true, quality, speed)
                delay(RENEW_MS)
            }
        }
        DisposableEffect(node) {
            onDispose {
                AppScope.bg("screen unwatch") { Core.screenWatch(node, false) }
                Core.screens.remove(node)
                Core.cursors.remove(node)
            }
        }
    }
    val os = com.mydomain.android.core.DeviceKinds.kinds[node]?.os.orEmpty()
    val landscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    var pointMode by remember { mutableStateOf(false) }
    var keyboard by remember { mutableStateOf(false) }
    var gestures by remember { mutableStateOf(false) }
    var tools by remember { mutableStateOf(true) }
    var settingsOpen by remember { mutableStateOf(false) }
    var pointerSpeed by remember { mutableStateOf(prefs.getFloat(PREF_POINTER_SPEED, DEFAULT_SPEED)) }
    var scrollSpeed by remember { mutableStateOf(prefs.getFloat(PREF_SCROLL_SPEED, 1f)) }
    val activity = ctx as? android.app.Activity
    val rotate = {
        // Locked the other way while this is open (the phone itself turned
        // doesn't undo it); the next time it opens it follows the phone again.
        activity?.requestedOrientation = if (landscape) ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
        else ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
    }
    // The picture's size only: each new frame is read where it's drawn
    // (Pad's ScreenPicture), so this screen doesn't redraw with every frame.
    val shape by remember(node) { derivedStateOf { screenShape(node) } }
    val settingsPanel = @Composable { m: Modifier ->
        ControlSettings(
            m, shape != null, quality, speed, pointerSpeed, scrollSpeed,
            onQuality = { quality = it; prefs.edit().putString(PREF_QUALITY, it).apply() },
            onSpeed = { speed = it; prefs.edit().putString(PREF_SPEED, it).apply() },
            onPointerSpeed = { pointerSpeed = it },
            onScrollSpeed = { scrollSpeed = it },
            onSlid = { prefs.edit().putFloat(PREF_POINTER_SPEED, pointerSpeed).putFloat(PREF_SCROLL_SPEED, scrollSpeed).apply() },
        )
    }
    val kb = rememberKeyboardSettings()
    // The picture's zoom; back to fitting when its shape changes.
    var zoom by remember { mutableStateOf(PicZoom()) }
    var padSize by remember { mutableStateOf(0f to 0f) }
    LaunchedEffect(shape) { zoom = PicZoom() }
    // The pointer: where the computer says, moved here at once with the finger.
    var cursor by remember { mutableStateOf(VirtualCursor()) }
    var tick by remember { mutableStateOf(0L) }
    val reported = Core.cursors[node]
    LaunchedEffect(reported) {
        reported?.let { (x, y, w, h) -> cursor = cursor.reported(x, y, w, h) }
    }
    // Once the phone's own guess stops winning, show what the computer said.
    LaunchedEffect(cursor.localAt) {
        delay(VirtualCursor.TRUST_LOCAL_MS + 20)
        tick = SystemClock.uptimeMillis()
    }
    val pointer = if (shape != null) cursor.shown(maxOf(tick, SystemClock.uptimeMillis() - 1)) else null
    val swipe = { fingers: Int, dir: String ->
        scope.launch {
            try { Core.inputGesture(node, fingers, dir) } catch (e: Exception) { toast(friendlyError(e)) }
        }
        Unit
    }
    val pad = @Composable { m: Modifier ->
        Pad(
            node, click, m, shape, { Core.screens[node] }, shares, pointMode,
            zoom = zoom, onZoom = { zoom = it }, onSize = { padSize = it },
            pointer = pointer,
            onMoved = { dx, dy -> cursor = cursor.moved(dx.toFloat(), dy.toFloat(), SystemClock.uptimeMillis()) },
            onPlaced = { x, y -> cursor = cursor.placed(x, y, SystemClock.uptimeMillis()) },
            edgeless = landscape,
            pointerSpeed = pointerSpeed,
            scrollSpeed = scrollSpeed,
        )
    }
    val needs = @Composable {
        if (shares && ScreenPlayer.lost[node] == true) {
            LostPicture(node) { AppScope.bg("screen watch") { Core.screenWatchWith(node, true, quality, speed) } }
        }
        // Moving the pointer and typing do nothing without these.
        status?.inputNeeds?.let { why ->
            Muted(
                when (why) {
                    "accessibility" -> stringResource(R.string.touchpad_needs_accessibility)
                    "wayland_input" -> stringResource(R.string.touchpad_needs_wayland)
                    else -> stringResource(R.string.touchpad_needs_display)
                }
            )
        }
        if (shares) status?.screenNeeds?.let { needs ->
            Muted(
                when (needs) {
                    "screen_recording" -> stringResource(R.string.screen_needs_recording)
                    "grim", "imagemagick" -> stringResource(R.string.screen_needs_tool)
                    else -> stringResource(R.string.screen_needs_other)
                }
            )
        }
    }
    val toolRow = @Composable { m: Modifier ->
        ToolRow(
            m, zoom, padSize, shape != null, pointMode, keyboard, gestures,
            onZoom = { zoom = it },
            onPoint = { pointMode = !pointMode },
            onKeyboard = { keyboard = !keyboard; if (keyboard) gestures = false },
            onGestures = { gestures = !gestures; if (gestures && landscape) keyboard = false },
            settings = settingsOpen,
            onSettings = { settingsOpen = !settingsOpen },
            onRotate = rotate,
            onHide = if (landscape) ({ tools = false }) else null,
            onDone = onDone,
        )
    }
    if (landscape) {
        Box(Modifier.fillMaxSize().background(Color.Black)) {
            pad(Modifier.fillMaxSize())
            Column(
                Modifier.align(Alignment.TopCenter).safeDrawingPadding().padding(top = 6.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (tools) {
                    toolRow(Modifier.background(T.bg.copy(alpha = 0.82f), RoundedCornerShape(50)).padding(horizontal = 6.dp))
                    needs()
                    if (settingsOpen) settingsPanel(Modifier
                        .background(T.bg.copy(alpha = 0.82f), RoundedCornerShape(16.dp)).padding(10.dp).width(420.dp))
                    if (gestures) GestureButtons(swipe, click, Modifier
                        .background(T.bg.copy(alpha = 0.82f), RoundedCornerShape(16.dp)).padding(8.dp).width(460.dp))
                } else {
                    // Hidden: a small tab brings them back.
                    Box(
                        Modifier.background(T.bg.copy(alpha = 0.6f), RoundedCornerShape(50)),
                    ) {
                        IconButton({ tools = true }, Modifier.size(width = 56.dp, height = 30.dp)) {
                            LIcon(R.drawable.ic_lucide_chevron_down, tint = T.text, size = 20.dp, description = stringResource(R.string.touchpad_controls_show))
                        }
                    }
                }
            }
            if (keyboard && kb.floating) {
                FloatingRemoteKeyboard(node, os, kb, onClose = { keyboard = false })
            } else if (keyboard) {
                RemoteKeyboard(
                    node, os, kb, onClose = { keyboard = false },
                    Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                        .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom)),
                    overlay = true,
                )
            }
        }
    } else Box(Modifier.fillMaxSize()) {
        Column(
            Modifier.fillMaxSize().background(T.bg).safeDrawingPadding().padding(horizontal = 8.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            needs()
            pad(Modifier.fillMaxWidth().weight(1f))
            if (shape != null) NearbyMediaBadge(node)
            toolRow(Modifier.fillMaxWidth())
            if (settingsOpen) settingsPanel(Modifier.fillMaxWidth().padding(horizontal = 4.dp))
            when {
                keyboard && !kb.floating -> RemoteKeyboard(node, os, kb, onClose = { keyboard = false }, Modifier.fillMaxWidth())
                else -> GestureButtons(swipe, click, Modifier.fillMaxWidth())
            }
        }
        if (keyboard && kb.floating) FloatingRemoteKeyboard(node, os, kb, onClose = { keyboard = false })
    }
}

/** The tools: zoom out, the level (back to fitting), zoom in, Point &
 *  click, the keyboard, the swipes, hide (sideways) and Done. */
@Composable
private fun ToolRow(
    modifier: Modifier,
    zoom: PicZoom,
    padSize: Pair<Float, Float>,
    hasPicture: Boolean,
    pointMode: Boolean,
    keyboard: Boolean,
    gestures: Boolean,
    onZoom: (PicZoom) -> Unit,
    onPoint: () -> Unit,
    onKeyboard: () -> Unit,
    onGestures: () -> Unit,
    onHide: (() -> Unit)?,
    onDone: () -> Unit,
    settings: Boolean,
    onSettings: () -> Unit,
    onRotate: () -> Unit,
) {
    val (bw, bh) = padSize
    // The tools scroll sideways on a narrow phone; Done always stays in view.
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        Row(
            Modifier.weight(1f).horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
        if (hasPicture) {
            IconButton(modifier = Modifier.size(TOOL), onClick = { onZoom(zoom.zoomTo(zoom.scale / PicZoom.STEP, bw / 2, bh / 2, bw, bh)) }, enabled = zoom.scale > 1f) {
                LIcon(R.drawable.ic_lucide_minus, tint = if (zoom.scale > 1f) T.text else T.text3, size = 22.dp, description = stringResource(R.string.touchpad_zoom_out))
            }
            TextButtonSmall("${(zoom.scale * 100).toInt()}%") { onZoom(PicZoom()) }
            IconButton(modifier = Modifier.size(TOOL), onClick = { onZoom(zoom.zoomTo(zoom.scale * PicZoom.STEP, bw / 2, bh / 2, bw, bh)) }, enabled = zoom.scale < PicZoom.MAX) {
                LIcon(R.drawable.ic_lucide_plus, tint = if (zoom.scale < PicZoom.MAX) T.text else T.text3, size = 22.dp, description = stringResource(R.string.touchpad_zoom_in))
            }
            Toggle(R.drawable.ic_lucide_mouse_pointer_2, stringResource(R.string.touchpad_point), pointMode, onPoint)
        }
        Toggle(R.drawable.ic_lucide_keyboard, stringResource(R.string.touchpad_keyboard), keyboard, onKeyboard)
        Toggle(R.drawable.ic_lucide_layers, stringResource(R.string.touchpad_gestures), gestures, onGestures)
        Toggle(R.drawable.ic_lucide_settings, stringResource(R.string.touchpad_settings), settings, onSettings)
        IconButton(onRotate, Modifier.size(TOOL)) {
            LIcon(R.drawable.ic_lucide_rotate_cw_square, tint = T.text, size = 22.dp, description = stringResource(R.string.touchpad_rotate))
        }
        if (onHide != null) {
            IconButton(onHide, Modifier.size(TOOL)) {
                LIcon(R.drawable.ic_lucide_chevron_up, tint = T.text, size = 22.dp, description = stringResource(R.string.touchpad_controls_hide))
            }
        }
        }
        IconButton(onDone, Modifier.size(TOOL)) {
            LIcon(R.drawable.ic_lucide_x, tint = T.text, size = 22.dp, description = stringResource(R.string.touchpad_shrink))
        }
    }
}

/**
 * The settings: how the computer's screen comes (quality, speed; while it
 * shows), and how fast the pointer and scrolling go.
 */
@Composable
private fun ControlSettings(
    modifier: Modifier,
    picture: Boolean,
    quality: String,
    speed: String,
    pointerSpeed: Float,
    scrollSpeed: Float,
    onQuality: (String) -> Unit,
    onSpeed: (String) -> Unit,
    onPointerSpeed: (Float) -> Unit,
    onScrollSpeed: (Float) -> Unit,
    onSlid: () -> Unit,
) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (picture) {
            Choices(
                stringResource(R.string.touchpad_quality), quality,
                listOf("low" to R.string.touchpad_q_low, "medium" to R.string.touchpad_q_medium, "high" to R.string.touchpad_q_high),
                onQuality,
            )
            Choices(
                stringResource(R.string.touchpad_speed), speed,
                listOf("slow" to R.string.touchpad_s_slow, "normal" to R.string.touchpad_s_normal, "fast" to R.string.touchpad_s_fast),
                onSpeed,
            )
            Text(stringResource(R.string.touchpad_picture_hint), color = T.text3, fontSize = 12.sp)
        }
        SpeedSlider(stringResource(R.string.touchpad_pointer_speed), pointerSpeed, 0.4f..5f, onPointerSpeed, onSlid)
        SpeedSlider(stringResource(R.string.touchpad_scroll_speed), scrollSpeed, 0.3f..4f, onScrollSpeed, onSlid)
    }
}

@Composable
private fun Choices(label: String, value: String, options: List<Pair<String, Int>>, onPick: (String) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, color = T.text2, fontSize = 13.sp, modifier = Modifier.width(76.dp))
        SingleChoiceSegmentedButtonRow(Modifier.weight(1f)) {
            options.forEachIndexed { i, (key, res) ->
                SegmentedButton(
                    selected = value == key,
                    onClick = { onPick(key) },
                    shape = SegmentedButtonDefaults.itemShape(i, options.size),
                    label = { Text(stringResource(res), fontSize = 13.sp, maxLines = 1) },
                )
            }
        }
    }
}

@Composable
private fun SpeedSlider(label: String, value: Float, range: ClosedFloatingPointRange<Float>, onChange: (Float) -> Unit, onDone: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, color = T.text2, fontSize = 13.sp, modifier = Modifier.width(76.dp))
        androidx.compose.material3.Slider(value, onChange, Modifier.weight(1f), valueRange = range, onValueChangeFinished = onDone)
        Text("${"%.1f".format(value)}×", color = T.text2, fontSize = 13.sp, modifier = Modifier.width(40.dp), textAlign = androidx.compose.ui.text.style.TextAlign.End)
    }
}

/** An icon that's on or off (filled when on). */
@Composable
private fun Toggle(icon: Int, description: String, on: Boolean, onClick: () -> Unit) {
    val state = stringResource(if (on) R.string.state_on else R.string.state_off)
    IconButton(
        onClick,
        Modifier
            .size(TOOL)
            .background(if (on) T.accent else Color.Transparent, RoundedCornerShape(50))
            .semantics { stateDescription = state },
    ) {
        LIcon(icon, tint = if (on) T.onAccent else T.text, size = 22.dp, description = description)
    }
}

@Composable
private fun TextButtonSmall(text: String, onClick: () -> Unit) {
    androidx.compose.material3.TextButton(onClick, contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 6.dp)) {
        Text(text, color = T.text, fontSize = 13.sp)
    }
}

/**
 * The swipes as buttons (some phones keep three-finger swipes for
 * themselves, a screenshot, and never pass them on), and the clicks.
 */
@Composable
private fun GestureButtons(swipe: (Int, String) -> Unit, click: (String) -> Unit, modifier: Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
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
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            GhostButton(stringResource(R.string.touchpad_left_click), { click("left") }, Modifier.weight(1f), small = true)
            GhostButton(stringResource(R.string.touchpad_right_click), { click("right") }, Modifier.weight(1f), small = true)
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
    /** The picture's width and height, when there is one. */
    screen: Pair<Int, Int>? = null,
    /** The newest picture (read only where it's drawn). */
    frame: () -> ImageBitmap? = { null },
    /** It shares its screen: the video needs somewhere to go. */
    video: Boolean = false,
    pointMode: Boolean = false,
    zoom: PicZoom = PicZoom(),
    onZoom: (PicZoom) -> Unit = {},
    onSize: (Pair<Float, Float>) -> Unit = {},
    pointer: Pair<Float, Float>? = null,
    onMoved: (Int, Int) -> Unit = { _, _ -> },
    onPlaced: (Float, Float) -> Unit = { _, _ -> },
    edgeless: Boolean = false,
    pointerSpeed: Float = DEFAULT_SPEED,
    scrollSpeed: Float = 1f,
) {
    val moveK by rememberUpdatedState(pointerSpeed)
    val scrollK by rememberUpdatedState(scrollSpeed)
    val toast = LocalToast.current
    val moved by rememberUpdatedState(onMoved)
    val placed by rememberUpdatedState(onPlaced)
    // Zoomed in, the picture follows the pointer (kept this far in from the edges).
    val followPx = with(androidx.compose.ui.platform.LocalDensity.current) { 56.dp.toPx() }
    var box by remember { mutableStateOf(0 to 0) }
    val spot = pointer?.let { (px, py) -> screen?.let { (w, h) -> pictureSpot(px, py, box.first, box.second, w, h) } }
    LaunchedEffect(spot) {
        val (sx, sy) = spot ?: return@LaunchedEffect
        if (zoom.scale > 1f) {
            val next = zoom.follow(sx, sy, box.first.toFloat(), box.second.toFloat(), followPx)
            if (next != zoom) onZoom(next)
        }
    }
    val scope = rememberCoroutineScope()
    // Read inside the touch handler, which isn't restarted when they change.
    val pointing by rememberUpdatedState(pointMode && screen != null)
    val shot by rememberUpdatedState(screen)
    val zoomNow by rememberUpdatedState(zoom)
    val setZoom by rememberUpdatedState(onZoom)
    // TalkBack: one stop that says what this is (and the computer's screen
    // when it shows) and points to the buttons, which do the same things.
    val padDesc = stringResource(R.string.a11y_touchpad)
    val screenDesc = stringResource(R.string.screen_desc)
    val shape = if (edgeless) androidx.compose.ui.graphics.RectangleShape else MaterialTheme.shapes.small
    Box(
        modifier
            .background(if (edgeless) Color.Black else T.surface2, shape)
            .border(if (edgeless) 0.dp else 1.dp, T.border, shape)
            .clearAndSetSemantics { contentDescription = if (screen != null) "$screenDesc. $padDesc" else padDesc }
            .clipToBounds()
            .onSizeChanged {
                box = it.width to it.height
                onSize(it.width.toFloat() to it.height.toFloat())
            }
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
                        restX += if (scrolls) -dx * scrollK else dx * moveK
                        restY += if (scrolls) -dy * scrollK else dy * moveK
                        val ix = restX.toInt()
                        val iy = restY.toInt()
                        if (ix == 0 && iy == 0) continue
                        restX -= ix
                        restY -= iy
                        val err = if (scrolls) Core.inputScroll(node, ix, iy) else Core.inputMove(node, ix, iy)
                        if (!scrolls) moved(ix, iy)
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
                            placed(spot.first / POINT_SCALE.toFloat(), spot.second / POINT_SCALE.toFloat())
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
        if (video) ScreenSurface(node, Modifier.videoBox(screen, zoom))
        if (screen != null) {
            ScreenPicture(frame, screenDesc, zoom)
            // The computer's pointer, drawn here (the picture leaves it out).
            if (spot != null) {
                val (sx, sy) = spot
                androidx.compose.foundation.Canvas(Modifier.fillMaxSize()) {
                    drawPointer(sx * zoom.scale + zoom.x, sy * zoom.scale + zoom.y, 20.dp.toPx())
                }
            }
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

/**
 * Where spot ([fx], [fy]) (0 to 1 across the picture) is in the unzoomed
 * [boxW] x [boxH] pad, the [picW] x [picH] picture drawn fitted and centred.
 */
internal fun pictureSpot(fx: Float, fy: Float, boxW: Int, boxH: Int, picW: Int, picH: Int): Pair<Float, Float>? {
    if (picW <= 0 || picH <= 0 || boxW <= 0 || boxH <= 0) return null
    val scale = minOf(boxW.toFloat() / picW, boxH.toFloat() / picH)
    val (w, h) = picW * scale to picH * scale
    return (boxW - w) / 2 + fx * w to (boxH - h) / 2 + fy * h
}

/** An arrow pointer with its tip at ([x], [y]), [size] tall: white, outlined. */
internal fun androidx.compose.ui.graphics.drawscope.DrawScope.drawPointer(x: Float, y: Float, size: Float) {
    val path = androidx.compose.ui.graphics.Path().apply {
        moveTo(x, y)
        lineTo(x, y + size)
        lineTo(x + size * 0.28f, y + size * 0.74f)
        lineTo(x + size * 0.48f, y + size * 1.1f)
        lineTo(x + size * 0.62f, y + size * 1.03f)
        lineTo(x + size * 0.44f, y + size * 0.68f)
        lineTo(x + size * 0.72f, y + size * 0.68f)
        close()
    }
    drawPath(path, Color.White)
    drawPath(path, Color.Black, style = androidx.compose.ui.graphics.drawscope.Stroke(width = size / 12f))
}

/** "left", "right", "up" or "down" for a swipe that went far enough. */
private fun swipeDir(dx: Float, dy: Float): String? = when {
    maxOf(abs(dx), abs(dy)) < SWIPE_PX -> null
    abs(dx) > abs(dy) -> if (dx < 0) "left" else "right"
    else -> if (dy < 0) "up" else "down"
}

/** The computer's screen as it is now, zoomed: the only part of the pad that
 *  redraws with each frame. */
@Composable
private fun ScreenPicture(frame: () -> ImageBitmap?, desc: String, zoom: PicZoom) {
    val img = frame() ?: return
    Image(
        img, desc,
        Modifier.fillMaxSize().graphicsLayer {
            scaleX = zoom.scale
            scaleY = zoom.scale
            translationX = zoom.x
            translationY = zoom.y
            transformOrigin = TransformOrigin(0f, 0f)
        },
        contentScale = ContentScale.Fit,
    )
}
