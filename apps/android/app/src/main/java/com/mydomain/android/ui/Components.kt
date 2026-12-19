package com.mydomain.android.ui

import androidx.compose.ui.composed
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.selected
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.annotation.StringRes
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mydomain.android.R
import com.mydomain.android.core.Core
import com.mydomain.android.core.LinkState
import com.mydomain.android.core.initial
import com.mydomain.android.core.linkLabel
import com.mydomain.android.core.linkStateOf
import com.mydomain.android.core.qualityLabel
import android.provider.Settings
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import com.mydomain.android.ffi.PeerInfo

/** A card with an optional title: the one container style, [SoftCard]
 *  (kept as the name the older screens use). */
@Composable
fun Tile(
    modifier: Modifier = Modifier,
    title: String? = null,
    onClick: (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    if (LocalFlatTiles.current && onClick == null) {
        // A feature's own screen with one tile: no card around it and no
        // title (the top bar has it).
        Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp), content = content)
    } else {
        SoftCard(modifier, onClick = onClick, title = title, content = content)
    }
}

/** True on a device feature's screen that has just one tile: [Tile] then
 *  draws its content without the card and title. */
val LocalFlatTiles = androidx.compose.runtime.staticCompositionLocalOf { false }

/** Android's "Remove animations" (Settings.Global ANIMATOR_DURATION_SCALE
 *  at 0): skip decorative motion such as the connecting pulse. */
@Composable
fun reducedMotion(): Boolean {
    val ctx = LocalContext.current
    return remember(ctx) {
        runCatching { Settings.Global.getFloat(ctx.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f }
            .getOrDefault(false)
    }
}

/** A bar's name and value for TalkBack: "[label], 40 percent". */
fun Modifier.progressInfo(label: String, fraction: Float): Modifier = semantics {
    contentDescription = label
    progressBarRangeInfo = ProgressBarRangeInfo(fraction.coerceIn(0f, 1f), 0f..1f)
}

/** A line that changes while the screen is open (a status, a result):
 *  TalkBack reads it out when it changes. */
fun Modifier.announce(urgent: Boolean = false): Modifier = semantics {
    liveRegion = if (urgent) LiveRegionMode.Assertive else LiveRegionMode.Polite
}

@Composable
fun Muted(text: String, modifier: Modifier = Modifier, center: Boolean = false) {
    Text(
        text, modifier = modifier, style = MaterialTheme.typography.bodySmall, color = T.text2,
        textAlign = if (center) TextAlign.Center else null,
    )
}

/** "Selected" for TalkBack, on a button that shows the current choice. */
private fun Modifier.selectedState(selected: Boolean?): Modifier =
    if (selected == null) this else semantics { this.selected = selected }

/** Primary action: the brand gradient with a white label (kit .btn).
 *  [selected]: it is one of a row of choices (TalkBack says "selected"). */
@Composable
fun PrimaryButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    selected: Boolean? = null,
    /** An icon before the text (a drawable). */
    @androidx.annotation.DrawableRes icon: Int? = null,
) {
    val shape = MaterialTheme.shapes.small
    // The gradient is drawn on the button's own modifier, so Material's
    // 48 dp touch-target padding is put around the box instead (it would
    // stretch the gradient). Heights are minimums so large text still fits.
    Box(modifier.minimumInteractiveComponentSize(), contentAlignment = Alignment.Center, propagateMinConstraints = true) {
        CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides 0.dp) {
            Button(
                onClick,
                // The scrim keeps the white label at 4.5:1 over the gradient's light stop.
                modifier = Modifier.heightIn(min = 44.dp).selectedState(selected).alpha(if (enabled) 1f else 0.5f).clip(shape)
                    .background(T.brush, shape).background(T.primaryScrim, shape),
                enabled = enabled, shape = shape,
                colors = ButtonDefaults.buttonColors(
                    containerColor = Color.Transparent, contentColor = T.onPrimary,
                    disabledContainerColor = Color.Transparent, disabledContentColor = T.onPrimary,
                ),
                elevation = null, contentPadding = PaddingValues(horizontal = 18.dp),
            ) {
                if (icon != null) {
                    androidx.compose.material3.Icon(
                        androidx.compose.ui.res.painterResource(icon), contentDescription = null, Modifier.size(20.dp),
                    )
                    Spacer(Modifier.width(8.dp))
                }
                Text(text, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

/** Secondary action: a deep fill, no outline (kit .btn.secondary, quiet). */
@Composable
fun SoftButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    selected: Boolean? = null,
    /** A device icon before the text (a device to pick). */
    deviceIcon: String? = null,
    /** An icon before the text (a drawable). */
    @androidx.annotation.DrawableRes icon: Int? = null,
) {
    // Material keeps a 48 dp touch target around the 44 dp button.
    Button(
        onClick, modifier = modifier.heightIn(min = 44.dp).selectedState(selected), enabled = enabled, shape = MaterialTheme.shapes.small,
        colors = ButtonDefaults.buttonColors(containerColor = if (T.glass) controlFill else T.secondaryButton, contentColor = T.text),
        border = controlEdge,
        elevation = null, contentPadding = PaddingValues(horizontal = 16.dp),
    ) {
        if (deviceIcon != null) {
            DeviceIcon(deviceIcon, 20.dp)
            Spacer(Modifier.width(8.dp))
        }
        if (icon != null) {
            androidx.compose.material3.Icon(
                androidx.compose.ui.res.painterResource(icon), contentDescription = null, Modifier.size(20.dp),
            )
            Spacer(Modifier.width(8.dp))
        }
        Text(text, style = MaterialTheme.typography.labelLarge)
    }
}

@Composable
fun GhostButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    small: Boolean = false,
    /** An icon before the text (a drawable). */
    @androidx.annotation.DrawableRes icon: Int? = null,
) {
    OutlinedButton(
        // A minimum, so large text still fits; Material keeps a 48 dp touch
        // target around it.
        onClick, modifier = modifier.heightIn(min = if (small) 40.dp else 44.dp), shape = MaterialTheme.shapes.small,
        // Quiet: a soft fill, no outline (on glass: a frosted pane, a hairline).
        border = controlEdge,
        colors = ButtonDefaults.outlinedButtonColors(containerColor = if (T.glass) controlFill else T.surface2.copy(alpha = 0.55f), contentColor = T.text),
        contentPadding = PaddingValues(horizontal = if (small) 12.dp else 16.dp),
    ) {
        if (icon != null) {
            androidx.compose.material3.Icon(
                androidx.compose.ui.res.painterResource(icon), contentDescription = null, Modifier.size(if (small) 16.dp else 18.dp),
            )
            Spacer(Modifier.width(if (small) 6.dp else 8.dp))
        }
        Text(text, style = if (small) MaterialTheme.typography.labelMedium else MaterialTheme.typography.labelLarge)
    }
}

@Composable
fun Field(
    value: String,
    onChange: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    password: Boolean = false,
    singleLine: Boolean = true,
    onDone: (() -> Unit)? = null,
) {
    OutlinedTextField(
        value, onChange, modifier = modifier.fillMaxWidth().focusHalo(12.dp, labelTop = true), label = { Text(label) }, singleLine = singleLine,
        // Enter on the keyboard (or a TV remote's OK there) confirms.
        keyboardOptions = if (onDone != null) androidx.compose.foundation.text.KeyboardOptions(imeAction = androidx.compose.ui.text.input.ImeAction.Done) else androidx.compose.foundation.text.KeyboardOptions.Default,
        keyboardActions = if (onDone != null) androidx.compose.foundation.text.KeyboardActions(onDone = { onDone() }) else androidx.compose.foundation.text.KeyboardActions.Default,
        shape = MaterialTheme.shapes.small,
        visualTransformation = if (password) PasswordVisualTransformation() else VisualTransformation.None,
        colors = OutlinedTextFieldDefaults.colors(
            focusedBorderColor = focusEdge, unfocusedBorderColor = T.controlBorder,
            focusedLabelColor = T.accentFg, unfocusedLabelColor = T.text3, cursorColor = T.accent,
            focusedContainerColor = focusFill, unfocusedContainerColor = T.surface2,
            focusedTextColor = T.text, unfocusedTextColor = T.text,
        ),
    )
}

/** A label and its switch as one control: one TalkBack stop that reads
 *  "[label], switch, on", and the whole row (48 dp at least) toggles.
 *  [hint]: what it does, under the label in the same row (read after the
 *  label); [icon]: a drawable before the text. */
@Composable
fun SwitchRow(
    label: String,
    checked: Boolean,
    hint: String? = null,
    @androidx.annotation.DrawableRes icon: Int? = null,
    enabled: Boolean = true,
    onChange: (Boolean) -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .clip(MaterialTheme.shapes.small)
            .toggleable(value = checked, enabled = enabled, role = Role.Switch, onValueChange = onChange)
            .padding(vertical = if (hint != null) 10.dp else 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) {
            androidx.compose.material3.Icon(
                androidx.compose.ui.res.painterResource(icon), contentDescription = null,
                Modifier.padding(end = 12.dp).size(20.dp).align(if (hint != null) Alignment.Top else Alignment.CenterVertically),
                tint = T.text2,
            )
        }
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text(
                label, style = MaterialTheme.typography.bodyMedium,
                fontWeight = if (hint != null) FontWeight.SemiBold else null,
                color = if (enabled) T.text else T.text3,
            )
            if (hint != null) {
                Spacer(Modifier.height(2.dp))
                Text(hint, style = MaterialTheme.typography.bodySmall, color = T.text3)
            }
        }
        Switch(
            checked, onCheckedChange = null, enabled = enabled,
            colors = SwitchDefaults.colors(
                checkedTrackColor = T.accent, checkedThumbColor = T.onPrimary, checkedBorderColor = T.accent,
                uncheckedTrackColor = T.surface2, uncheckedBorderColor = T.controlBorder, uncheckedThumbColor = T.text2,
            ),
        )
    }
}

/** Coloured dot + plain-words status, with signal bars while linked.
 *  [compact]: one line, no bars (lists). */
@Composable
fun StatusPill(node: String, modifier: Modifier = Modifier, compact: Boolean = false) {
    val s = linkStateOf(node)
    val color = stateColor(s)
    val pulse = if (s == LinkState.Connecting && !reducedMotion()) {
        val tr = rememberInfiniteTransition(label = "pulse")
        val a by tr.animateFloat(0.3f, 1f, infiniteRepeatable(tween(700), RepeatMode.Reverse), label = "a")
        a
    } else 1f
    val q = if (!compact && (s == LinkState.Direct || s == LinkState.Relay)) Core.quality[node] else null
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        // Connected dots glow softly (kit .dot), except in the quiet theme.
        val glow = s == LinkState.Direct && T.dotGlow
        Box(
            Modifier.size(8.dp).alpha(pulse)
                .drawBehind { if (glow) drawCircle(color.copy(alpha = 0.3f), radius = size.minDimension) }
                .background(color, CircleShape),
        )
        Spacer(Modifier.width(6.dp))
        Text(
            linkLabel(s), style = MaterialTheme.typography.labelMedium,
            color = if (s == LinkState.Offline || s == LinkState.Connecting) T.text2 else color,
            maxLines = if (compact) 1 else Int.MAX_VALUE, overflow = TextOverflow.Ellipsis,
        )
        if (q != null && qualityLabel(q) != null) {
            Spacer(Modifier.width(6.dp))
            SignalBars(q, color)
        }
    }
}

/** Three bars, filled by link quality. */
@Composable
fun SignalBars(quality: String, color: androidx.compose.ui.graphics.Color) {
    val filled = when (quality) { "excellent" -> 3; "good" -> 2; "weak" -> 1; else -> 0 }
    val on = if (quality == "weak") T.warning else color
    Row(
        Modifier.semantics { contentDescription = qualityLabel(quality) ?: "" },
        verticalAlignment = Alignment.Bottom,
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        listOf(5, 8, 12).forEachIndexed { i, h ->
            Box(
                Modifier.width(3.dp).height(h.dp)
                    .background(if (i < filled) on else T.borderStrong, RoundedCornerShape(1.dp)),
            )
        }
    }
}

@Composable
fun EmptyState(title: String, body: String, modifier: Modifier = Modifier) {
    Column(
        modifier.fillMaxWidth().padding(vertical = 48.dp, horizontal = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(title, style = MaterialTheme.typography.titleMedium, color = T.text)
        Muted(body, center = true)
    }
}

@Composable
fun ErrorText(text: String) {
    Text(
        text, Modifier.fillMaxWidth().announce(urgent = true).background(T.dangerSoft, MaterialTheme.shapes.extraSmall).padding(10.dp),
        color = T.danger, style = MaterialTheme.typography.bodySmall,
    )
}

/** Page header: big title, optional muted line, optional trailing action. */
@Composable
fun PageHead(title: String, subtitle: String? = null, action: (@Composable () -> Unit)? = null) {
    Row(Modifier.fillMaxWidth().padding(bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, Modifier.semantics { heading() }, style = MaterialTheme.typography.headlineSmall, color = T.text)
            if (subtitle != null) Muted(subtitle)
        }
        action?.invoke()
    }
}


/** A string resource with its one `%1$s` argument in bold (the words around
 *  it stay one translatable sentence). */
@Composable
fun boldArg(@StringRes id: Int, arg: String): AnnotatedString {
    val parts = stringResource(id).split("%1\$s", limit = 2)
    return buildAnnotatedString {
        append(parts[0])
        withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) { append(arg) }
        if (parts.size > 1) append(parts[1])
    }
}

/** A focused field's edge, as on the desktop: the accent muted towards the
 *  background (Cosmic Blue: about #15728F), not the bright accent. */
val focusEdge: Color
    @Composable get() = if (T.isLight) androidx.compose.ui.graphics.lerp(T.accent, T.controlBorder, 0.3f)
    else androidx.compose.ui.graphics.lerp(T.accent, T.bg, 0.45f)

/** A focused field's fill: a shade darker than at rest (Cosmic Blue ≈ #0A0F1C). */
val focusFill: Color
    @Composable get() = if (T.isLight) T.surface2
    else androidx.compose.ui.graphics.lerp(T.bg, T.surface2.copy(alpha = 1f), 0.5f)

/** The faint halo outside a focused field, as on the desktop: 3 dp of the
 *  accent at 10 %. [corner]: the field's corner radius. [labelTop]: an
 *  outlined field with a label keeps 8 dp above its border for the label,
 *  so the halo starts there. Put it last in the field's modifier. */
fun Modifier.focusHalo(corner: Dp, labelTop: Boolean = false): Modifier = composed {
    var focused by remember { mutableStateOf(false) }
    val halo = T.accent.copy(alpha = if (T.isLight) 0.14f else 0.10f)
    this
        .onFocusChanged { focused = it.hasFocus }
        .drawBehind {
            if (!focused) return@drawBehind
            val o = 3.dp.toPx()
            val top = if (labelTop) 8.dp.toPx() else 0f
            drawRoundRect(
                color = halo,
                topLeft = androidx.compose.ui.geometry.Offset(-o, top - o),
                size = androidx.compose.ui.geometry.Size(size.width + 2 * o, size.height - top + 2 * o),
                cornerRadius = androidx.compose.ui.geometry.CornerRadius(corner.toPx() + o),
            )
        }
}

/** A control's fill on a card (buttons, action tiles, chips). On glass: a
 *  frosted pane lighter than the card (white 9 %), so it never sinks into
 *  the card behind it; otherwise the raised surface. */
val controlFill: Color
    @Composable get() = if (T.glass) Color.White.copy(alpha = 0.09f) else T.surface2

/** A control's hairline edge on glass (none elsewhere: quiet borders). */
val controlEdge: androidx.compose.foundation.BorderStroke?
    @Composable get() = if (T.glass) androidx.compose.foundation.BorderStroke(1.dp, Color.White.copy(alpha = 0.10f)) else null
