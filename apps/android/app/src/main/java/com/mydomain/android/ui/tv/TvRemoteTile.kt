package com.mydomain.android.ui.tv

import android.content.Context
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.mydomain.android.R
import com.mydomain.android.core.Core
import com.mydomain.android.core.friendlyError
import com.mydomain.android.ui.LIcon
import com.mydomain.android.ui.LocalToast
import com.mydomain.android.ui.Muted
import com.mydomain.android.ui.T
import com.mydomain.android.ui.Tile
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject
import kotlin.math.abs
import android.view.ViewConfiguration
import androidx.compose.foundation.focusable
import androidx.compose.ui.composed
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.onKeyEvent
import kotlinx.coroutines.withTimeoutOrNull

/**
 * This phone as a TV's remote, on the TV's page, laid out like a hand
 * remote: Power, a Buttons/Touchpad switch and the keyboard on top; a big
 * round D-pad with OK in the middle (or a touchpad: swipe to move, tap for
 * OK); Back, Home and Menu; the volume and channel rockers with Mute and
 * Settings between them; and the media keys. Arrows and the rockers repeat
 * while held. Each press is the TV's `key` action
 * ([com.mydomain.android.core.TvRemotePlan] names) and the keyboard its
 * `text` action, played there by [com.mydomain.android.TvRemote]. Presses
 * go one after another in order, and only over a live link: a key that
 * waited for a link and arrived minutes later would press something you no
 * longer mean.
 */
@Composable
fun TvRemoteTile(node: String, name: String, live: Boolean) {
    val toast = LocalToast.current
    val haptic = LocalHapticFeedback.current
    val ctx = LocalContext.current
    val queue = remember(node) { Channel<Pair<String, String>>(Channel.UNLIMITED) }
    // Presses sent but not yet played: a held arrow's repeats are dropped
    // while the TV is behind, so letting go stops it at once instead of
    // the queued repeats carrying on.
    val pending = remember(node) { java.util.concurrent.atomic.AtomicInteger(0) }
    LaunchedEffect(node) {
        for ((action, value) in queue) {
            try {
                val args = when {
                    action == "text" -> JSONObject().put("text", value)
                    value.endsWith(LONG) -> JSONObject().put("key", value.removeSuffix(LONG)).put("long", true)
                    else -> JSONObject().put("key", value)
                }
                Core.call { it.runAction(node, action, args.toString()) }
            } catch (e: Exception) {
                toast(friendlyError(e))
            } finally {
                pending.decrementAndGet()
            }
        }
    }
    val press = press@{ raw: String ->
        val again = raw.endsWith(AGAIN)
        val key = raw.removeSuffix(AGAIN)
        if (again && pending.get() >= 2) return@press
        haptic.performHapticFeedback(if (key.endsWith(LONG)) HapticFeedbackType.LongPress else HapticFeedbackType.TextHandleMove)
        pending.incrementAndGet()
        queue.trySend("key" to key)
        Unit
    }
    // A TV (as the remote of another) has no touch screen to swipe on.
    val tv = LocalIsTv.current
    var touchpad by remember { mutableStateOf(RemoteLayout.touchpad(ctx)) }
    var keyboard by remember { mutableStateOf(false) }
    val enabled = live

    var help by remember { mutableStateOf(false) }
    Tile(title = stringResource(R.string.tvr_title)) {
        // Only what needs saying: offline. What each key needs is one tap away.
        if (!live) Muted(stringResource(R.string.tvr_offline, name))
        Column(
            Modifier.fillMaxWidth().alpha(if (enabled) 1f else 0.45f),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // Top: Power · Buttons | Touchpad · Keyboard.
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                RoundKey(R.drawable.ic_lucide_power, R.string.tvr_power, "power", enabled, press, tint = T.danger, bg = T.dangerSoft, size = 52.dp)
                if (!tv) ModeSwitch(touchpad, enabled) { touchpad = it; RemoteLayout.setTouchpad(ctx, it) }
                ToggleKey(R.drawable.ic_lucide_keyboard, R.string.tvr_keyboard, keyboard, enabled) { keyboard = !keyboard }
            }
            if (keyboard) {
                RemoteKeyboard(enabled, onSend = { pending.incrementAndGet(); queue.trySend("text" to it) }, press = press)
            }
            if (touchpad && !tv) Touchpad(enabled, press) else DPad(enabled, press)
            // The rockers, with Back, Home, Menu and Mute, Settings between them.
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Rocker(R.string.tvr_vol, "volume_up", "volume_down", R.string.tvr_vol_up, R.string.tvr_vol_down, enabled, press)
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        RoundKey(R.drawable.ic_lucide_chevron_left, R.string.tvr_back, "back", enabled, press, caption = true, size = 50.dp)
                        RoundKey(R.drawable.ic_lucide_house, R.string.tvr_home, "home", enabled, press, caption = true, size = 50.dp)
                        RoundKey(R.drawable.ic_lucide_menu, R.string.tvr_menu, "menu", enabled, press, caption = true, size = 50.dp)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        RoundKey(R.drawable.ic_lucide_volume_x, R.string.tvr_mute, "mute", enabled, press, caption = true, size = 50.dp)
                        RoundKey(R.drawable.ic_lucide_settings, R.string.tvr_settings, "settings", enabled, press, caption = true, size = 50.dp)
                    }
                }
                Rocker(R.string.tvr_ch, "channel_up", "channel_down", R.string.tvr_ch_up, R.string.tvr_ch_down, enabled, press)
            }
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(28.dp)).background(T.surface2).padding(vertical = 4.dp),
                horizontalArrangement = Arrangement.SpaceEvenly,
            ) {
                FlatKey(R.drawable.ic_lucide_rewind, R.string.tvr_rewind, "rewind", enabled, press)
                FlatKey(R.drawable.ic_lucide_skip_back, R.string.tvr_previous, "previous", enabled, press)
                FlatKey(R.drawable.ic_lucide_play, R.string.tvr_play_pause, "play_pause", enabled, press)
                FlatKey(R.drawable.ic_lucide_skip_forward, R.string.tvr_next, "next", enabled, press)
                FlatKey(R.drawable.ic_lucide_fast_forward, R.string.tvr_fast_forward, "fast_forward", enabled, press)
            }
        }
        val helpText = stringResource(R.string.tvr_help)
        Row(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
                .repeatPress(true, helpText, repeat = false) { help = !help }
                .padding(vertical = 6.dp),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            LIcon(R.drawable.ic_lucide_info, T.text3, 16.dp)
            Spacer(Modifier.width(6.dp))
            Text(helpText, style = MaterialTheme.typography.labelMedium, color = T.text3)
        }
        if (help) Muted(stringResource(R.string.tvr_needs, name))
    }
}

/** Remembers Buttons or Touchpad between visits. */
private object RemoteLayout {
    private const val PREFS = "tv_remote"
    fun touchpad(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("touchpad", false)
    fun setTouchpad(ctx: Context, on: Boolean) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("touchpad", on).apply()
    }
}

/** A key held down: `press("ok" + LONG)` sends it to the TV as a long press. */
private const val LONG = "#long"

/** A held key's repeat (`press(key + AGAIN)`): skipped while the TV is behind. */
private const val AGAIN = "#again"

/** Presses [onPress] once on touch and, with [repeat], again and again
 *  while held past a moment (an arrow held down keeps moving, a volume key
 *  keeps turning). With [onLong] instead, a tap is [onPress] and a hold is
 *  [onLong] once (a long press on the TV: OK's item menu, Power's menu).
 *  TalkBack gets a plain button, with the long press as its long click; a
 *  TV's D-pad focuses it and OK does the same ([dpadKey]). */
private fun Modifier.repeatPress(
    enabled: Boolean,
    label: String,
    repeat: Boolean,
    onLong: (() -> Unit)? = null,
    onRepeat: (() -> Unit)? = null,
    onPress: () -> Unit,
): Modifier =
    this
        .semantics(mergeDescendants = true) {
            contentDescription = label
            role = Role.Button
            if (enabled) {
                onClick { onPress(); true }
                if (onLong != null) onLongClick { onLong(); true }
            }
        }
        .dpadKey(enabled, repeat, onLong, onRepeat ?: onPress, onPress)
        .pointerInput(enabled, repeat, onLong != null) {
            if (!enabled) return@pointerInput
            if (onLong != null) {
                detectTapGestures(onTap = { onPress() }, onLongPress = { onLong() })
            } else {
                coroutineScopeTap(repeat, onPress, onRepeat ?: onPress)
            }
        }

private suspend fun androidx.compose.ui.input.pointer.PointerInputScope.coroutineScopeTap(
    repeat: Boolean,
    onPress: () -> Unit,
    onRepeat: () -> Unit,
) {
    kotlinx.coroutines.coroutineScope {
        detectTapGestures(onPress = {
            // A touch that turns into a scroll of the page must not press the
            // TV's key: wait a moment to see which it is.
            val released = withTimeoutOrNull(SCROLL_WAIT_MS) { tryAwaitRelease() }
            if (released == false) return@detectTapGestures
            onPress()
            if (released == true) return@detectTapGestures
            var job: Job? = null
            if (repeat) {
                job = launch {
                    delay(400 - SCROLL_WAIT_MS)
                    while (true) {
                        onRepeat()
                        delay(110)
                    }
                }
            }
            tryAwaitRelease()
            job?.cancel()
        })
    }
}

/** How long a touch waits before it counts as a press, not a scroll. */
private const val SCROLL_WAIT_MS = 100L

/** On a TV (as another TV's remote): the key takes focus and OK presses it,
 *  held OK repeating or long-pressing as a finger would. */
private fun Modifier.dpadKey(
    enabled: Boolean,
    repeat: Boolean,
    onLong: (() -> Unit)?,
    onRepeat: () -> Unit,
    onPress: () -> Unit,
): Modifier = composed {
    if (!LocalIsTv.current || !enabled) return@composed Modifier
    var focused by remember { mutableStateOf(false) }
    val wash = T.accent.copy(alpha = 0.35f)
    Modifier
        // A wash, clipped to whatever shape the key is.
        .drawWithContent {
            drawContent()
            if (focused) drawRect(wash)
        }
        .onFocusChanged { focused = it.isFocused }
        .onKeyEvent { e ->
            if (e.key != Key.DirectionCenter && e.key != Key.Enter && e.key != Key.NumPadEnter) return@onKeyEvent false
            val event = e.nativeKeyEvent
            if (e.type == KeyEventType.KeyDown) {
                when {
                    // A key with a long press waits for the release or the hold.
                    onLong != null -> if (event.repeatCount == 1) onLong()
                    event.repeatCount == 0 -> onPress()
                    repeat -> onRepeat()
                }
            } else if (e.type == KeyEventType.KeyUp && onLong != null) {
                if (event.eventTime - event.downTime < ViewConfiguration.getKeyRepeatTimeout()) onPress()
            }
            true
        }
        .focusable()
}

/** The big round D-pad: four arrows round a ring and OK in the middle. */
@Composable
private fun DPad(enabled: Boolean, press: (String) -> Unit) {
    val size = 224.dp
    Box(
        Modifier.size(size).clip(CircleShape).background(T.surface2).border(1.dp, T.border, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        val arm = 70.dp
        ArrowZone(R.drawable.ic_lucide_chevron_up, R.string.tvr_up, "dpad_up", enabled, press, Modifier.align(Alignment.TopCenter).size(arm))
        ArrowZone(R.drawable.ic_lucide_chevron_down, R.string.tvr_down, "dpad_down", enabled, press, Modifier.align(Alignment.BottomCenter).size(arm))
        ArrowZone(R.drawable.ic_lucide_chevron_left, R.string.tvr_left, "dpad_left", enabled, press, Modifier.align(Alignment.CenterStart).size(arm))
        ArrowZone(R.drawable.ic_lucide_chevron_right, R.string.tvr_right, "dpad_right", enabled, press, Modifier.align(Alignment.CenterEnd).size(arm))
        val ok = stringResource(R.string.tvr_ok)
        Box(
            Modifier.size(86.dp).clip(CircleShape).background(T.accentBg)
                .repeatPress(enabled, ok, repeat = false, onLong = { press("dpad_center$LONG") }) { press("dpad_center") },
            contentAlignment = Alignment.Center,
        ) {
            Text(ok, style = MaterialTheme.typography.titleLarge, color = T.accentFg, fontWeight = FontWeight.ExtraBold)
        }
    }
}

@Composable
private fun ArrowZone(@DrawableRes icon: Int, @StringRes words: Int, key: String, enabled: Boolean, press: (String) -> Unit, modifier: Modifier) {
    val text = stringResource(words)
    Box(modifier.clip(CircleShape).repeatPress(enabled, text, repeat = true, onRepeat = { press(key + AGAIN) }) { press(key) }, contentAlignment = Alignment.Center) {
        LIcon(icon, T.text, 34.dp)
    }
}

/** The touchpad: a swipe moves one step per stretch of finger travel (so
 *  a long swipe walks across a row), a tap is OK. */
@Composable
private fun Touchpad(enabled: Boolean, press: (String) -> Unit) {
    val step = with(LocalDensity.current) { 56.dp.toPx() }
    val pressNow by rememberUpdatedState(press)
    val label = stringResource(R.string.tvr_touchpad_hint)
    Box(
        Modifier.fillMaxWidth().height(224.dp).clip(RoundedCornerShape(28.dp)).background(T.surface2)
            .border(1.dp, T.border, RoundedCornerShape(28.dp))
            .semantics { contentDescription = label }
            .pointerInput(enabled) {
                if (!enabled) return@pointerInput
                detectTapGestures(onTap = { pressNow("dpad_center") }, onLongPress = { pressNow("dpad_center$LONG") })
            }
            .pointerInput(enabled) {
                if (!enabled) return@pointerInput
                var dx = 0f
                var dy = 0f
                detectDragGestures(onDragStart = { dx = 0f; dy = 0f }) { change, drag ->
                    change.consume()
                    dx += drag.x
                    dy += drag.y
                    // One axis at a time: the one the finger moved most on.
                    if (abs(dx) >= abs(dy)) {
                        while (abs(dx) >= step) {
                            pressNow(if (dx > 0) "dpad_right" else "dpad_left")
                            dx -= if (dx > 0) step else -step
                            dy = 0f
                        }
                    } else {
                        while (abs(dy) >= step) {
                            pressNow(if (dy > 0) "dpad_down" else "dpad_up")
                            dy -= if (dy > 0) step else -step
                            dx = 0f
                        }
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
            LIcon(R.drawable.ic_lucide_mouse_pointer_2, T.text3, 30.dp)
            Text(label, style = MaterialTheme.typography.bodyMedium, color = T.text3)
        }
    }
}

/** Buttons | Touchpad. */
@Composable
private fun ModeSwitch(touchpad: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.clip(RoundedCornerShape(24.dp)).background(T.surface2).padding(4.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Segment(R.drawable.ic_lucide_circle_dot, R.string.tvr_mode_buttons, !touchpad, enabled) { onChange(false) }
        Segment(R.drawable.ic_lucide_mouse_pointer_2, R.string.tvr_mode_touchpad, touchpad, enabled) { onChange(true) }
    }
}

@Composable
private fun Segment(@DrawableRes icon: Int, @StringRes words: Int, on: Boolean, enabled: Boolean, onClick: () -> Unit) {
    val text = stringResource(words)
    Row(
        Modifier.clip(RoundedCornerShape(20.dp)).background(if (on) T.accentBg else Color.Transparent)
            .repeatPress(enabled, text, repeat = false, onPress = onClick)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        LIcon(icon, if (on) T.accentFg else T.text2, 18.dp)
        Text(text, style = MaterialTheme.typography.labelLarge, color = if (on) T.accentFg else T.text2, maxLines = 1)
    }
}

/** A volume or channel rocker: a tall pill, + on top, − below, its name
 *  in the middle. */
@Composable
private fun Rocker(
    @StringRes title: Int,
    up: String,
    down: String,
    @StringRes upWords: Int,
    @StringRes downWords: Int,
    enabled: Boolean,
    press: (String) -> Unit,
) {
    val shape: Shape = RoundedCornerShape(36.dp)
    Column(
        Modifier.width(64.dp).clip(shape).background(T.surface2).border(1.dp, T.border, shape),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        val upText = stringResource(upWords)
        val downText = stringResource(downWords)
        Box(Modifier.size(64.dp).repeatPress(enabled, upText, repeat = true, onRepeat = { press(up + AGAIN) }) { press(up) }, contentAlignment = Alignment.Center) {
            LIcon(R.drawable.ic_lucide_plus, T.text, 28.dp)
        }
        Text(stringResource(title), style = MaterialTheme.typography.labelLarge, color = T.text2, fontWeight = FontWeight.Bold)
        Box(Modifier.size(64.dp).repeatPress(enabled, downText, repeat = true, onRepeat = { press(down + AGAIN) }) { press(down) }, contentAlignment = Alignment.Center) {
            LIcon(R.drawable.ic_lucide_minus, T.text, 28.dp)
        }
    }
}

/** One round key: an icon and, for [caption], its words under it. */
@Composable
private fun RoundKey(
    @DrawableRes icon: Int,
    @StringRes words: Int,
    key: String,
    enabled: Boolean,
    press: (String) -> Unit,
    caption: Boolean = false,
    tint: Color = T.text,
    bg: Color = T.surface2,
    size: Dp = 58.dp,
    repeat: Boolean = false,
) {
    val text = stringResource(words)
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Box(
            Modifier.size(size).clip(CircleShape).background(bg)
                .repeatPress(
                    enabled, text, repeat,
                    onLong = if (repeat) null else ({ press(key + LONG) }),
                    onRepeat = { press(key + AGAIN) },
                ) { press(key) },
            contentAlignment = Alignment.Center,
        ) {
            LIcon(icon, tint, 24.dp)
        }
        if (caption) {
            Spacer(Modifier.height(4.dp))
            Text(text, style = MaterialTheme.typography.labelMedium, color = T.text2, maxLines = 1)
        }
    }
}

/** A round on/off key (the keyboard). */
@Composable
private fun ToggleKey(@DrawableRes icon: Int, @StringRes words: Int, on: Boolean, enabled: Boolean, onClick: () -> Unit) {
    val text = stringResource(words)
    Box(
        Modifier.size(58.dp).clip(CircleShape).background(if (on) T.accentBg else T.surface2)
            .repeatPress(enabled, text, repeat = false, onPress = onClick),
        contentAlignment = Alignment.Center,
    ) {
        LIcon(icon, if (on) T.accentFg else T.text, 24.dp)
    }
}

/** A media key in the media bar: an icon only, its words for TalkBack. */
@Composable
private fun FlatKey(@DrawableRes icon: Int, @StringRes words: Int, key: String, enabled: Boolean, press: (String) -> Unit) {
    val text = stringResource(words)
    Box(
        Modifier.size(52.dp).clip(CircleShape).repeatPress(enabled, text, repeat = false, onLong = { press(key + LONG) }) { press(key) },
        contentAlignment = Alignment.Center,
    ) {
        LIcon(icon, T.text, 24.dp)
    }
}

/** The keyboard: type here and Send puts the words in the TV's focused
 *  box; Backspace and Enter are the TV's own keys. */
@Composable
private fun RemoteKeyboard(enabled: Boolean, onSend: (String) -> Unit, press: (String) -> Unit) {
    var text by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    // Opening the keyboard means typing: the box takes focus (and the
    // phone's keyboard comes up) at once.
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    val send = {
        if (text.isNotBlank()) {
            val t = text
            text = ""
            scope.launch { onSend(t) }
        }
        Unit
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(
            value = text,
            onValueChange = { text = it },
            enabled = enabled,
            singleLine = true,
            modifier = Modifier.fillMaxWidth().focusRequester(focus),
            placeholder = { Text(stringResource(R.string.tvr_keyboard_hint)) },
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
            keyboardActions = KeyboardActions(onSend = { send() }),
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
            RoundKey(R.drawable.ic_lucide_delete, R.string.tvr_backspace, "del", enabled, press, caption = true, repeat = true)
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                val sendText = stringResource(R.string.tvr_send_text)
                Box(
                    Modifier.size(58.dp).clip(CircleShape).background(T.accentBg)
                        .repeatPress(enabled, sendText, repeat = false) { send() },
                    contentAlignment = Alignment.Center,
                ) {
                    LIcon(R.drawable.ic_lucide_send, T.accentFg, 24.dp)
                }
                Spacer(Modifier.height(4.dp))
                Text(sendText, style = MaterialTheme.typography.labelMedium, color = T.text2, maxLines = 1)
            }
            RoundKey(R.drawable.ic_lucide_corner_down_left, R.string.tvr_enter, "enter", enabled, press, caption = true)
        }
        Muted(stringResource(R.string.tvr_keyboard_note))
    }
}
