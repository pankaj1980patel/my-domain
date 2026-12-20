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
 * Takes focus when the screen first shows (after it has laid out and the
 * shell's own first-focus has run): put it on the control a user most likely
 * wants, instead of the first one in reading order (usually Back). Does
 * nothing on a phone, where nothing has focus to start with.
 */
@Composable
fun Modifier.tvInitialFocus(enabled: Boolean = true): Modifier {
    val tv = LocalIsTv.current
    val req = remember { FocusRequester() }
    if (tv && enabled) {
        LaunchedEffect(Unit) {
            delay(450)
            runCatching { req.requestFocus() }
        }
    }
    return if (tv && enabled) this.focusRequester(req) else this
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
