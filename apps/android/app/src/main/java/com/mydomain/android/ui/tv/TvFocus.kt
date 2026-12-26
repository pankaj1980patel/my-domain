package com.mydomain.android.ui.tv

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.IndicationNodeFactory
import androidx.compose.foundation.interaction.FocusInteraction
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.LocalIndication
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LocalRippleConfiguration
import androidx.compose.material3.RippleConfiguration
import androidx.compose.material.ripple.RippleAlpha
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import kotlinx.coroutines.delay
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.node.DelegatableNode
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.invalidateDraw
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.mydomain.android.ui.T
import kotlinx.coroutines.launch
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.onPreviewKeyEvent

/** Text on a TV is read from a few metres: sp text is this much larger. */
const val TV_FONT_SCALE = 1.25f

/** Safe margins against overscan: 48 dp at the sides, 27 dp top and bottom. */
val TvSafeHorizontal = 48.dp
val TvSafeVertical = 27.dp

/** How much a focused control grows (drawn, not laid out, so nothing moves). */
private const val FOCUS_SCALE = 1.04f

/**
 * The TV focus look, for every clickable, toggleable and selectable control
 * that uses the default indication: a bright outline with a soft glow, and
 * a slight grow, while it has focus; a dim wash while pressed. Drawn over
 * the control, so Material's controls get it without being changed.
 */
private class TvFocusIndication(val ring: Color, val glow: Color) : IndicationNodeFactory {
    override fun create(interactionSource: InteractionSource): DelegatableNode = FocusNode(interactionSource, ring, glow)

    override fun equals(other: Any?) = other is TvFocusIndication && other.ring == ring && other.glow == glow
    override fun hashCode() = ring.hashCode() * 31 + glow.hashCode()
}

private class FocusNode(
    private val source: InteractionSource,
    private val ring: Color,
    private val glow: Color,
) : Modifier.Node(), DrawModifierNode {
    private var focused = false
    private var pressed = false
    private val grow = Animatable(1f)
    private val edge = Animatable(0f)

    override fun onAttach() {
        coroutineScope.launch {
            source.interactions.collect { i ->
                when (i) {
                    is FocusInteraction.Focus -> focused = true
                    is FocusInteraction.Unfocus -> focused = false
                    is PressInteraction.Press -> pressed = true
                    is PressInteraction.Release, is PressInteraction.Cancel -> pressed = false
                }
                launch { grow.animateTo(if (focused) FOCUS_SCALE else 1f, tween(120)) { invalidateDraw() } }
                launch { edge.animateTo(if (focused) 1f else 0f, tween(120)) { invalidateDraw() } }
                invalidateDraw()
            }
        }
    }

    override fun ContentDrawScope.draw() {
        val s = grow.value
        withTransform({ scale(s, s, pivot = center) }) {
            this@draw.drawContent()
            val a = edge.value
            if (a > 0f) {
                val r = 14.dp.toPx()
                val stroke = 3.dp.toPx()
                // The glow first (wider, faint), then the outline, inside the bounds.
                drawRoundRect(
                    glow.copy(alpha = glow.alpha * a), Offset(stroke / 2, stroke / 2),
                    Size(size.width - stroke, size.height - stroke), CornerRadius(r), Stroke(stroke * 3),
                )
                drawRoundRect(
                    ring.copy(alpha = a), Offset(stroke / 2, stroke / 2),
                    Size(size.width - stroke, size.height - stroke), CornerRadius(r), Stroke(stroke),
                )
            }
            if (pressed) drawRect(Color.White.copy(alpha = 0.14f))
        }
    }
}

/**
 * Where a screen's focus was. [last] survives leaving the screen and coming
 * back (saved state); [pending] is true once per visit, so a lazy item that
 * scrolls back into view doesn't pull the focus to itself again.
 */
class TvFocusMemory(var last: String?) {
    var pending = true
}

/** One per screen, for its [tvInitialFocus] controls. */
@Composable
fun rememberTvFocusMemory(): TvFocusMemory {
    val memory = rememberSaveable(saver = Saver<TvFocusMemory, String>({ it.last ?: "" }, { TvFocusMemory(it.ifEmpty { null }) })) {
        TvFocusMemory(null)
    }
    // The remembered control may be gone: stop waiting for it.
    LaunchedEffect(memory) {
        delay(FOCUS_WAIT_MS + 150)
        memory.pending = false
    }
    return memory
}

/** After the screen has laid out and the shell's own first-focus has run. */
private const val FOCUS_WAIT_MS = 450L

/**
 * Takes focus when the screen shows: the control that had it last time
 * ([memory]), else the one marked [first] (what a user most likely wants,
 * not the first in reading order, usually Back). Does nothing on a phone,
 * where nothing has focus to start with.
 */
@Composable
fun Modifier.tvInitialFocus(memory: TvFocusMemory, key: String, first: Boolean): Modifier {
    if (!LocalIsTv.current) return this
    val req = remember { FocusRequester() }
    if (memory.pending && (if (memory.last == null) first else memory.last == key)) {
        LaunchedEffect(Unit) {
            delay(FOCUS_WAIT_MS)
            if (memory.pending && runCatching { req.requestFocus() }.isSuccess) memory.pending = false
        }
    }
    return this.focusRequester(req).onFocusChanged { if (it.hasFocus && !memory.pending) memory.last = key }
}

/** How far one press of Up or Down moves a [tvScrollable]. */
private val SCROLL_STEP = 120.dp

/**
 * TV: a scroller with nothing focusable inside can't be moved by a D-pad.
 * It takes focus itself; Up and Down scroll it while it can, then move on.
 * Goes before the `verticalScroll` in the chain.
 */
@Composable
fun Modifier.tvScrollable(state: ScrollState): Modifier {
    if (!LocalIsTv.current) return this
    val scope = rememberCoroutineScope()
    val step = with(LocalDensity.current) { SCROLL_STEP.toPx() }
    var focused by remember { mutableStateOf(false) }
    val ring = T.accent
    return this
        .onFocusChanged { focused = it.isFocused }
        .then(if (focused) Modifier.border(2.dp, ring, RoundedCornerShape(8.dp)) else Modifier)
        .onPreviewKeyEvent { e ->
            val dir = when (e.key) {
                Key.DirectionUp -> -1
                Key.DirectionDown -> 1
                else -> return@onPreviewKeyEvent false
            }
            val can = if (dir > 0) state.canScrollForward else state.canScrollBackward
            if (can && e.type == KeyEventType.KeyDown) scope.launch { state.animateScrollBy(dir * step) }
            can
        }
        .focusable()
}

/** TV: a block of text the D-pad stops at, so a long page of text can be
 *  read down (the page scrolls to what has focus). */
@Composable
fun Modifier.tvReadStop(): Modifier {
    if (!LocalIsTv.current) return this
    val source = remember { MutableInteractionSource() }
    return this.indication(source, LocalIndication.current).focusable(interactionSource = source)
}

/** TV: Left and Right step a slider (a D-pad can't drag it), with an
 *  outline while it has focus. [onDone] on release, as a drag's end. */
@Composable
fun Modifier.tvSliderKeys(enabled: Boolean, onStep: (Int) -> Unit, onDone: () -> Unit): Modifier {
    if (!LocalIsTv.current || !enabled) return this
    var focused by remember { mutableStateOf(false) }
    val ring = T.accent
    return this
        .onFocusChanged { focused = it.hasFocus }
        .then(if (focused) Modifier.border(2.dp, ring, RoundedCornerShape(12.dp)) else Modifier)
        .onPreviewKeyEvent { e ->
            val dir = when (e.key) {
                Key.DirectionLeft -> -1
                Key.DirectionRight -> 1
                else -> return@onPreviewKeyEvent false
            }
            if (e.type == KeyEventType.KeyDown) onStep(dir) else if (e.type == KeyEventType.KeyUp) onDone()
            true
        }
}

/**
 * On a TV: [LocalIsTv], the focus look as the default indication, and
 * larger text. On a phone it adds nothing, so phones are unchanged.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TvAdapt(content: @Composable () -> Unit) {
    val tv = FormFactor.isTv(LocalContext.current)
    if (!tv) {
        content()
        return
    }
    val ring = T.accent
    val glow = T.accent.copy(alpha = 0.45f)
    val indication = remember(ring, glow) { TvFocusIndication(ring, glow) }
    val d = LocalDensity.current
    CompositionLocalProvider(
        LocalIsTv provides true,
        LocalIndication provides indication,
        // Material's own ripples (icon buttons) show focus as a strong wash.
        LocalRippleConfiguration provides RippleConfiguration(
            color = T.text,
            rippleAlpha = RippleAlpha(draggedAlpha = 0.16f, focusedAlpha = 0.40f, hoveredAlpha = 0.08f, pressedAlpha = 0.20f),
        ),
        LocalDensity provides Density(d.density, d.fontScale * TV_FONT_SCALE),
    ) { content() }
}
