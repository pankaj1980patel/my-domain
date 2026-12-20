package com.mydomain.android.ui

import android.content.Context
import org.json.JSONObject
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mydomain.android.R
import com.mydomain.android.core.Core
import com.mydomain.android.core.RemoteKeys
import com.mydomain.android.core.friendlyError
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Settings (kept): key height (dp), the keypad, the arrows and navigation
 *  keys, how see-through, floating and where, and the floating width. */
private const val PREF_KEY_DP = "remote_kb_key_dp"
private const val PREF_NUMPAD = "remote_kb_numpad"
/** "full" (navigation keys and arrows), "arrows" (only) or "off". */
private const val PREF_NAV = "remote_kb_nav_mode"
/** The Fn row (brightness, volume, media keys) on or off. */
private const val PREF_FN = "remote_kb_fn"
private const val PREF_ALPHA = "remote_kb_alpha"
private const val PREF_FLOAT = "remote_kb_float"
private const val PREF_FLOAT_X = "remote_kb_float_x"
private const val PREF_FLOAT_Y = "remote_kb_float_y"
private const val PREF_FLOAT_W = "remote_kb_float_w"
private const val KEY_DP_MIN = 22f
private const val KEY_DP_MAX = 72f
private const val KEY_DP_DEFAULT = 40f
private const val ALPHA_MIN = 0.3f
private const val FLOAT_W_MIN = 220f
private const val FLOAT_W_DEFAULT = 380f
/** Narrowest key (one key width): narrower, the keyboard scrolls sideways. */
private val MIN_UNIT = 14.dp
/** Gap between the main block, the navigation keys and the keypad, in key widths. */
private const val BLOCK_GAP = 0.35f
/** Held down: first repeat after this, then one every [REPEAT_MS]. */
private const val REPEAT_AFTER_MS = 420L
private const val REPEAT_MS = 55L
/** A modifier held this long presses just it (the Windows key alone). */
private const val MOD_ALONE_MS = 500L

/** How the keyboard looks and sits, kept between uses. */
class KeyboardSettings internal constructor(private val prefs: android.content.SharedPreferences) {
    var keyDp by mutableStateOf(prefs.getFloat(PREF_KEY_DP, KEY_DP_DEFAULT))
    var numpad by mutableStateOf(prefs.getBoolean(PREF_NUMPAD, false))
    var nav by mutableStateOf(prefs.getString(PREF_NAV, "full") ?: "full")
    var fn by mutableStateOf(prefs.getBoolean(PREF_FN, true))

    /** The right section: full → only the arrows → none → full. */
    fun nextNav() {
        nav = when (nav) { "full" -> "arrows"; "arrows" -> "off"; else -> "full" }
    }
    var alpha by mutableStateOf(prefs.getFloat(PREF_ALPHA, 0.92f))
    var floating by mutableStateOf(prefs.getBoolean(PREF_FLOAT, false))
    /** Floating: its top-left corner (dp) and width (dp). */
    var floatX by mutableStateOf(prefs.getFloat(PREF_FLOAT_X, 12f))
    var floatY by mutableStateOf(prefs.getFloat(PREF_FLOAT_Y, 80f))
    var floatW by mutableStateOf(prefs.getFloat(PREF_FLOAT_W, FLOAT_W_DEFAULT))

    fun save() {
        prefs.edit()
            .putFloat(PREF_KEY_DP, keyDp).putBoolean(PREF_NUMPAD, numpad).putString(PREF_NAV, nav)
            .putBoolean(PREF_FN, fn)
            .putFloat(PREF_ALPHA, alpha).putBoolean(PREF_FLOAT, floating)
            .putFloat(PREF_FLOAT_X, floatX).putFloat(PREF_FLOAT_Y, floatY).putFloat(PREF_FLOAT_W, floatW)
            .apply()
    }
}

@Composable
fun rememberKeyboardSettings(): KeyboardSettings {
    val ctx = LocalContext.current
    return remember { KeyboardSettings(ctx.getSharedPreferences("md", Context.MODE_PRIVATE)) }
}

/**
 * The keyboard floating over everything: drag its bar to move it, its
 * corner to resize it. Put it in a layer that fills the screen.
 */
@Composable
fun FloatingRemoteKeyboard(node: String, os: String, kb: KeyboardSettings, onClose: () -> Unit) {
    BoxWithConstraints(Modifier.fillMaxSize().safeDrawingPadding()) {
        val w = kb.floatW.coerceIn(FLOAT_W_MIN, maxOf(FLOAT_W_MIN, maxWidth.value))
        val x = kb.floatX.coerceIn(0f, maxOf(0f, maxWidth.value - w))
        val y = kb.floatY.coerceIn(0f, maxOf(0f, maxHeight.value - 60f))
        RemoteKeyboard(
            node, os, kb, onClose,
            Modifier.offset(x.dp, y.dp).width(w.dp),
            onMove = { dx, dy ->
                kb.floatX = (x + dx).coerceIn(0f, maxOf(0f, maxWidth.value - w))
                kb.floatY = (y + dy).coerceIn(0f, maxOf(0f, maxHeight.value - 60f))
            },
            onResize = { dx, dy ->
                kb.floatW = (w + dx).coerceIn(FLOAT_W_MIN, maxOf(FLOAT_W_MIN, maxWidth.value - x))
                kb.keyDp = (kb.keyDp + dy / 6f).coerceIn(KEY_DP_MIN, KEY_DP_MAX)
            },
        )
    }
}

/**
 * The full keyboard for a computer (see [RemoteKeys]): the Mac's layout
 * for a Mac, the PC's otherwise; the keypad and the arrows and navigation
 * keys on or off. Docked: drag the bar on top to make the keys taller or
 * shorter. Floating ([onMove] given): drag the bar to move it, the corner
 * to resize it. See-through as you set it. [overlay]: docked over the
 * computer's screen.
 */
@Composable
fun RemoteKeyboard(
    node: String,
    os: String,
    kb: KeyboardSettings,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    overlay: Boolean = false,
    onMove: ((Float, Float) -> Unit)? = null,
    onResize: ((Float, Float) -> Unit)? = null,
) {
    var mods by remember { mutableStateOf(RemoteKeys.Mods()) }
    var settings by remember { mutableStateOf(false) }
    val layout = remember(os) { RemoteKeys.layout(os) }
    val toast = LocalToast.current
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val send = { held: List<Int>, key: Int ->
        scope.launch { try { Core.inputCombo(node, held, key) } catch (e: Exception) { toast(friendlyError(e)) } }
        Unit
    }
    val floating = onMove != null
    val move by rememberUpdatedState(onMove)
    val resize by rememberUpdatedState(onResize)
    val shape = if (floating) RoundedCornerShape(14.dp) else RoundedCornerShape(topStart = 14.dp, topEnd = 14.dp)
    val bg = if (overlay || floating) T.bg else T.surface
    Box(modifier.graphicsLayer { alpha = kb.alpha }) {
    Column(
        Modifier
            .background(bg, shape)
            .border(if (floating) 1.dp else 0.dp, if (floating) T.borderStrong else Color.Transparent, shape)
            .padding(horizontal = 4.dp)
            .padding(bottom = if (floating) 10.dp else 4.dp),
    ) {
        // The bar: the keypad and the navigation keys on or off; drag it to
        // resize (docked) or move (floating); settings; float or dock; close.
        Row(Modifier.fillMaxWidth().height(44.dp), verticalAlignment = Alignment.CenterVertically) {
            Spacer(Modifier.width(4.dp))
            Chip(stringResource(R.string.remote_kb_numpad), kb.numpad) { kb.numpad = !kb.numpad; kb.save() }
            Spacer(Modifier.width(6.dp))
            Chip(
                stringResource(when (kb.nav) { "full" -> R.string.remote_kb_nav_full; "arrows" -> R.string.remote_kb_nav_arrows; else -> R.string.remote_kb_nav_off }),
                kb.nav != "off",
            ) { kb.nextNav(); kb.save() }
            Spacer(Modifier.width(6.dp))
            Chip(stringResource(R.string.remote_kb_fn), kb.fn) { kb.fn = !kb.fn; kb.save() }
            val gripDesc = stringResource(if (floating) R.string.remote_kb_move else R.string.remote_kb_resize)
            Box(
                Modifier.weight(1f).height(44.dp)
                    .semantics { contentDescription = gripDesc }
                    .pointerInput(floating) {
                        if (floating) {
                            detectDragGestures(onDragEnd = { kb.save() }) { change, d ->
                                change.consume()
                                with(density) { move?.invoke(d.x.toDp().value, d.y.toDp().value) }
                            }
                        } else {
                            detectVerticalDragGestures(onDragEnd = { kb.save() }) { change, dy ->
                                change.consume()
                                // Up makes it taller: six rows share the drag.
                                val dpMoved = with(density) { dy.toDp().value }
                                kb.keyDp = (kb.keyDp - dpMoved / 6f).coerceIn(KEY_DP_MIN, KEY_DP_MAX)
                            }
                        }
                    },
                contentAlignment = Alignment.Center,
            ) {
                Box(Modifier.size(width = 44.dp, height = 5.dp).background(T.text3, RoundedCornerShape(3.dp)))
            }
            IconButton({ settings = !settings }, Modifier.size(44.dp)) {
                LIcon(R.drawable.ic_lucide_sliders_horizontal, tint = if (settings) T.accent else T.text2, size = 19.dp, description = stringResource(R.string.remote_kb_settings))
            }
            IconButton({ kb.floating = !kb.floating; kb.save() }, Modifier.size(44.dp)) {
                LIcon(
                    if (floating) R.drawable.ic_lucide_arrow_down else R.drawable.ic_lucide_external_link,
                    tint = T.text2, size = 19.dp,
                    description = stringResource(if (floating) R.string.remote_kb_dock else R.string.remote_kb_float),
                )
            }
            IconButton(onClose, Modifier.size(44.dp)) {
                LIcon(R.drawable.ic_lucide_x, tint = T.text2, size = 19.dp, description = stringResource(R.string.remote_kb_hide))
            }
        }
        if (settings) {
            // How see-through: never so faint it's lost.
            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.remote_kb_opacity), color = T.text2, fontSize = 13.sp)
                Spacer(Modifier.width(10.dp))
                androidx.compose.material3.Slider(
                    kb.alpha, { kb.alpha = it }, Modifier.weight(1f),
                    valueRange = ALPHA_MIN..1f, onValueChangeFinished = { kb.save() },
                )
                Spacer(Modifier.width(8.dp))
                Text("${(kb.alpha * 100).toInt()}%", color = T.text2, fontSize = 13.sp)
            }
        }
        if (kb.fn) FnRow(node)
        val right = when (kb.nav) { "full" -> layout.nav; "arrows" -> layout.arrows; else -> null }
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val units = RemoteKeys.widthOf(layout.main) +
                (if (right != null) BLOCK_GAP + RemoteKeys.widthOf(right) else 0f) +
                (if (kb.numpad) BLOCK_GAP + RemoteKeys.widthOf(layout.numpad) else 0f)
            val unit = maxOf(maxWidth / units, MIN_UNIT)
            val keyH = kb.keyDp.dp
            val fits = unit * units <= maxWidth + 0.5.dp
            val rowGap = 4.dp
            Row(
                if (fits) Modifier else Modifier.horizontalScroll(rememberScrollState()),
                verticalAlignment = Alignment.Bottom,
            ) {
                val press = { key: RemoteKeys.Key ->
                    if (key.mod) mods = mods.tap(key.code)
                    else {
                        send(mods.held, key.code)
                        mods = mods.afterPress()
                    }
                }
                KeyBlock(layout.main, unit, keyH, rowGap, mods, press, send)
                if (right != null) {
                    Spacer(Modifier.width(unit * BLOCK_GAP))
                    KeyBlock(right, unit, keyH, rowGap, mods, press, send)
                }
                if (kb.numpad) {
                    Spacer(Modifier.width(unit * BLOCK_GAP))
                    // The keypad sits under the function row.
                    KeyBlock(layout.numpad, unit, keyH, rowGap, mods, press, send)
                }
            }
        }
    }
        if (floating) {
            // The corner: drag to make it wider or narrower, taller or shorter.
            val cornerDesc = stringResource(R.string.remote_kb_resize)
            val c = T.text3
            Box(
                Modifier.align(Alignment.BottomEnd).size(28.dp)
                    .semantics { contentDescription = cornerDesc }
                    .pointerInput(Unit) {
                        detectDragGestures(onDragEnd = { kb.save() }) { change, d ->
                            change.consume()
                            with(density) { resize?.invoke(d.x.toDp().value, d.y.toDp().value) }
                        }
                    },
                contentAlignment = Alignment.BottomEnd,
            ) {
                androidx.compose.foundation.Canvas(Modifier.size(16.dp).padding(3.dp)) {
                    val w = size.width
                    drawLine(c, androidx.compose.ui.geometry.Offset(w, 0f), androidx.compose.ui.geometry.Offset(0f, w), strokeWidth = 3f)
                    drawLine(c, androidx.compose.ui.geometry.Offset(w, w / 2), androidx.compose.ui.geometry.Offset(w / 2, w), strokeWidth = 3f)
                }
            }
        }
    }
}

/**
 * The keys a laptop's Fn row has: the screen's brightness, the volume, and
 * previous / play-pause / next for whatever plays. They run [node]'s own
 * actions (`brightness`, `mute`, `volume`, `media`), so each group shows
 * only when the computer listed it.
 */
@Composable
private fun FnRow(node: String) {
    val actions = Core.deviceStatus[node]?.actions ?: return
    val toast = LocalToast.current
    val scope = rememberCoroutineScope()
    val haptic = LocalHapticFeedback.current
    val run = { name: String, args: JSONObject ->
        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        scope.launch { try { Core.runAction(node, name, args) } catch (e: Exception) { toast(friendlyError(e)) } }
        Unit
    }
    val groups = buildList {
        if ("brightness" in actions) add(listOf(
            Triple(R.drawable.ic_lucide_sun_dim, R.string.ctl_brightness_down) { run("brightness", JSONObject().put("step", -1)) },
            Triple(R.drawable.ic_lucide_sun, R.string.ctl_brightness_up) { run("brightness", JSONObject().put("step", 1)) },
        ))
        val sound = buildList {
            if ("mute" in actions) add(Triple(R.drawable.ic_lucide_volume_x, R.string.ctl_mute) { run("mute", JSONObject()) })
            if ("volume" in actions) {
                add(Triple(R.drawable.ic_lucide_volume_1, R.string.ctl_volume_down) { run("volume", JSONObject().put("step", -1)) })
                add(Triple(R.drawable.ic_lucide_volume_2, R.string.ctl_volume_up) { run("volume", JSONObject().put("step", 1)) })
            }
        }
        if (sound.isNotEmpty()) add(sound)
        if ("media" in actions) add(listOf(
            Triple(R.drawable.ic_lucide_skip_back, R.string.ctl_previous) { run("media", JSONObject().put("key", "previous")) },
            Triple(R.drawable.ic_lucide_play, R.string.ctl_play_pause) { run("media", JSONObject().put("key", "play_pause")) },
            Triple(R.drawable.ic_lucide_skip_forward, R.string.ctl_next) { run("media", JSONObject().put("key", "next")) },
        ))
    }
    if (groups.isEmpty()) return
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        groups.forEach { keys ->
            Row(
                Modifier.background(T.surface2, RoundedCornerShape(10.dp)).padding(horizontal = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                keys.forEach { (icon, label, onTap) ->
                    IconButton(onTap, Modifier.size(width = 44.dp, height = 36.dp)) {
                        LIcon(icon, tint = T.text, size = 19.dp, description = stringResource(label))
                    }
                }
            }
        }
    }
}

@Composable
private fun Chip(text: String, on: Boolean, onClick: () -> Unit) {
    val stateText = stringResource(if (on) R.string.state_on else R.string.state_off)
    Box(
        Modifier
            .background(if (on) T.accent else T.surface2, RoundedCornerShape(50))
            .semantics { role = Role.Switch; stateDescription = stateText }
            .pointerInput(Unit) { awaitEachGesture { awaitFirstDown(); val up = waitForUpOrCancellation(); if (up != null) onClick() } }
            .heightIn(min = 36.dp).padding(horizontal = 12.dp, vertical = 5.dp),
    ) {
        Text(text, color = if (on) T.onAccent else T.text2, fontSize = 13.sp)
    }
}

/** Rows of keys, each key [unit] per key width across and [keyH] tall;
 *  the keypad's + and Enter span two rows. */
@Composable
private fun KeyBlock(
    rows: List<List<RemoteKeys.Key>>,
    unit: Dp,
    keyH: Dp,
    gap: Dp,
    mods: RemoteKeys.Mods,
    press: (RemoteKeys.Key) -> Unit,
    send: (List<Int>, Int) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(gap)) {
        rows.forEach { row ->
            Row {
                row.forEach { key ->
                    val w = unit * key.width
                    if (key.gap) {
                        Spacer(Modifier.width(w).height(keyH))
                    } else {
                        val h = if (RemoteKeys.tall(key)) keyH * 2 + gap else keyH
                        // A tall key hangs down over the gap in the row below.
                        Box(Modifier.width(w).height(keyH), contentAlignment = Alignment.TopStart) {
                            KeyCap(key, Modifier.width(w).height(h), mods, keyH, press, send)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun KeyCap(
    key: RemoteKeys.Key,
    modifier: Modifier,
    mods: RemoteKeys.Mods,
    keyH: Dp,
    press: (RemoteKeys.Key) -> Unit,
    send: (List<Int>, Int) -> Unit,
) {
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    var down by remember { mutableStateOf(false) }
    val on = key.mod && mods.on(key.code)
    val locked = key.mod && mods.isLocked(key.code)
    val latestMods by rememberUpdatedState(mods)
    val latestPress by rememberUpdatedState(press)
    val label = key.shown(mods.shift).ifEmpty { if (key.code == 0x2C) "space" else "" }
    val modState = stringResource(if (locked) R.string.state_locked else if (on) R.string.state_on else R.string.state_off)
    val fill = when {
        on -> T.accent
        down -> T.borderStrong
        else -> T.surface2
    }
    Box(
        modifier
            .padding(2.dp)
            .background(fill, RoundedCornerShape(7.dp))
            .border(if (locked) 2.dp else 0.dp, if (locked) T.onAccent else Color.Transparent, RoundedCornerShape(7.dp))
            .semantics {
                contentDescription = label
                role = Role.Button
                if (key.mod) stateDescription = modState
            }
            .pointerInput(key) {
                awaitEachGesture {
                    awaitFirstDown()
                    down = true
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    var repeat: Job? = null
                    var alone: Job? = null
                    var pressedAlone = false
                    if (key.mod) {
                        // Held: just this modifier (and those on), once.
                        alone = scope.launch {
                            delay(MOD_ALONE_MS)
                            pressedAlone = true
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            send((latestMods.held + key.code).distinct().sorted(), 0)
                        }
                    } else {
                        // A key goes as it's touched; held, it repeats.
                        val heldMods = latestMods.held
                        latestPress(key)
                        if (key.repeats) repeat = scope.launch {
                            delay(REPEAT_AFTER_MS)
                            while (true) {
                                send(heldMods, key.code)
                                delay(REPEAT_MS)
                            }
                        }
                    }
                    val up = waitForUpOrCancellation()
                    down = false
                    repeat?.cancel()
                    alone?.cancel()
                    if (key.mod && up != null && !pressedAlone) latestPress(key)
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        val size = (keyH.value * 0.36f).coerceIn(10f, 18f)
        Text(
            label,
            color = if (on) T.onAccent else T.text,
            fontSize = (if (label.length > 3) size * 0.8f else size).sp,
            fontWeight = if (key.mod) FontWeight.SemiBold else FontWeight.Normal,
            textAlign = TextAlign.Center,
            maxLines = 1,
        )
    }
}
