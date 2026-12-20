package com.mydomain.android.ui

import android.app.Activity
import android.content.Context
import android.content.SharedPreferences
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import com.mydomain.android.R

// The same design tokens as the desktop (apps/desktop/ui/src/styles/tokens.css):
// the Graphite design guide. Two themes, Dark (Graphite, the default) and Light.

/** Dark and Light. `key` is what's stored in SharedPreferences and
 *  matches the desktop's data-theme value. */
enum class ThemeId(val key: String, @StringRes val label: Int, @StringRes val desc: Int) {
    // The key stays "cosmic-blue" so a saved choice (and any retired theme) opens as Graphite.
    Graphite("cosmic-blue", R.string.theme_cosmic_blue, R.string.theme_cosmic_blue_desc),
    Light("light", R.string.theme_light, R.string.theme_light_desc);

    val tokens: Tokens
        get() = when (this) {
            Graphite -> GraphiteTokens
            Light -> LightTokens
        }

    companion object {
        /** Old name, still used by MainActivity's debug preview. */
        val CosmicBlue: ThemeId get() = Graphite

        /** A retired dark theme (aurora, ocean, midnight) opens as Dark. */
        fun fromKey(key: String?): ThemeId = entries.firstOrNull { it.key == key } ?: Graphite
    }
}

@Immutable
data class Tokens(
    /** Graphite "canvas": the solid screen background. */
    val bg: Color,
    /** Cards and panels (solid). */
    val surface: Color,
    /** Raised: secondary buttons, inputs' neighbours, incoming bubbles,
     *  lighter than the card they sit on (guide "surface-raised"). */
    val surface2: Color,
    /** Pressed / hovered row or button (guide "surface-hover"). */
    val surfaceHover: Color,
    /** Selected nav row or tab (guide "surface-selected"). */
    val surfaceSelected: Color,
    /** Text-field fill (guide "input"). */
    val input: Color,
    /** Opaque header / bottom bar (guide "header"). */
    val bar: Color,
    val border: Color,
    val borderStrong: Color,
    /** Edges of text fields and an off switch: 3:1 on every surface
     *  (WCAG 1.4.11). Decorative card borders keep [border]. */
    val controlBorder: Color,
    val divider: Color,
    val text: Color,
    val text2: Color,
    val text3: Color,
    /** Primary action colour; buttons draw [gradient] over it. */
    val primary: Color,
    val onPrimary: Color,
    /** Kept for the primary button; one flat blue in Graphite. */
    val gradient: List<Pair<Float, Color>>,
    val primaryScrim: Color,
    val secondaryButton: Color,
    val secondaryButtonBorder: Color,
    /** Interaction: focus, selection, active navigation. */
    val accent: Color,
    val onAccent: Color,
    val accentFg: Color,
    val accentBg: Color,
    val accentSoft: Color,
    val highlight: Color,
    val highlightFg: Color,
    val blue: Color, val blueBg: Color,
    val purple: Color, val purpleBg: Color,
    val success: Color,
    val successSoft: Color,
    /** Amber: Locked / permission chips (text on [warningSoft]). */
    val warning: Color,
    val warningSoft: Color,
    val danger: Color,
    val dangerSoft: Color,
    val ringTrack: Color,
    val toastBg: Color,
    val toastFg: Color,
    /** Status dots glow (off: Graphite is flat). */
    val dotGlow: Boolean,
    val isLight: Boolean,
) {
    /** The primary gradient as a brush (flat in Graphite). */
    val brush: Brush
        get() = Brush.linearGradient(*gradient.toTypedArray(), start = Offset.Zero, end = Offset.Infinite)
}

/** Graphite (dark): the design guide's palette, as on the desktop
 *  (apps/desktop/ui/src/styles/tokens.css). Solid canvas, solid cards. */
private val GraphiteTokens = Tokens(
    bg = Color(0xFF101114), surface = Color(0xFF1A1C20), surface2 = Color(0xFF22252A),
    surfaceHover = Color(0xFF292D33), surfaceSelected = Color(0xFF24333C), input = Color(0xFF15171B),
    bar = Color(0xFF141518),
    border = Color(0xFF30343B), borderStrong = Color(0xFF3E434C), controlBorder = Color(0xFF6F7886), divider = Color(0xFF292D33),
    text = Color(0xFFE9EBEF), text2 = Color(0xFFAFB5BF), text3 = Color(0xFF89929F),
    primary = Color(0xFF2563EB), onPrimary = Color.White,
    gradient = listOf(0f to Color(0xFF2563EB), 1f to Color(0xFF2563EB)),
    primaryScrim = Color.Transparent,
    secondaryButton = Color(0xFF22252A), secondaryButtonBorder = Color.Transparent,
    accent = Color(0xFF65C7EC), onAccent = Color(0xFF041321), accentFg = Color(0xFF65C7EC),
    accentBg = Color(0xFF203643), accentSoft = Color(0xFF86ADFF),
    highlight = Color(0xFFF2BF79), highlightFg = Color(0xFFF2BF79),
    blue = Color(0xFF86ADFF), blueBg = Color(0xFF25334B), purple = Color(0xFFB8A5F5), purpleBg = Color(0xFF342C46),
    success = Color(0xFF61D4AD), successSoft = Color(0xFF1E3732),
    warning = Color(0xFFF2BF79), warningSoft = Color(0xFF3D3227),
    danger = Color(0xFFF18C98), dangerSoft = Color(0xFF412A31),
    ringTrack = Color(0xFF2D3138),
    toastBg = Color(0xFFE9EBEF), toastFg = Color(0xFF101114),
    dotGlow = false, isLight = false,
)

/** Light (the guide's light refinements): white cards on a faint blue-grey canvas. */
private val LightTokens = Tokens(
    bg = Color(0xFFEDF3FA), surface = Color(0xFFFFFFFF), surface2 = Color(0xFFE8EFF9),
    surfaceHover = Color(0xFFDFE9F7), surfaceSelected = Color(0xFFE3ECFA), input = Color(0xFFFFFFFF),
    bar = Color(0xFFF5F8FC),
    border = Color(0xFFDCE4EE), borderStrong = Color(0xFFC3CFDD), controlBorder = Color(0xFF73859E), divider = Color(0xFFE6EAF0),
    text = Color(0xFF18263A), text2 = Color(0xFF43556B), text3 = Color(0xFF687B90),
    primary = Color(0xFF1769E8), onPrimary = Color.White,
    gradient = listOf(0f to Color(0xFF1769E8), 1f to Color(0xFF1769E8)),
    primaryScrim = Color.Transparent,
    secondaryButton = Color(0xFFE8EFF9), secondaryButtonBorder = Color.Transparent,
    accent = Color(0xFF087EA4), onAccent = Color.White, accentFg = Color(0xFF087EA4),
    accentBg = Color(0xFFE1F1F7), accentSoft = Color(0xFF2658D5),
    highlight = Color(0xFF9B5C20), highlightFg = Color(0xFF9B5C20),
    blue = Color(0xFF2658D5), blueBg = Color(0xFFE6EDFD), purple = Color(0xFF713AD5), purpleBg = Color(0xFFEFE8FB),
    success = Color(0xFF078363), successSoft = Color(0xFFDDF4EB),
    warning = Color(0xFF9B5C20), warningSoft = Color(0xFFF7EBDF),
    danger = Color(0xFFBF3451), dangerSoft = Color(0xFFFBE7EA),
    ringTrack = Color(0xFFE5ECF5),
    toastBg = Color(0xFF18263A), toastFg = Color(0xFFF5F8FC),
    dotGlow = false, isLight = true,
)

/** The chosen theme, persisted in the app's "md" SharedPreferences under
 *  "theme". Compose re-themes the whole app when [current] changes. */
object ThemeStore {
    const val PREF_KEY = "theme"
    var current by mutableStateOf(ThemeId.Graphite)
        private set
    private var loaded = false

    fun load(prefs: SharedPreferences) {
        if (loaded) return
        loaded = true
        current = ThemeId.fromKey(prefs.getString(PREF_KEY, null))
    }

    /** Debug builds' screenshots (`--es md_theme light|dark`): this theme
     *  for now, not saved. */
    fun preview(id: ThemeId) {
        loaded = true
        current = id
    }

    /** The theme actually drawn: a TV is always dark (a light screen glares
     *  across a dark room), so a light choice shows as Graphite there. */
    fun shown(ctx: Context): ThemeId =
        if (current.tokens.isLight && com.mydomain.android.ui.tv.FormFactor.isTv(ctx)) ThemeId.Graphite else current

    /** Switch now and remember it for the next launch. */
    fun set(prefs: SharedPreferences, id: ThemeId) {
        current = id
        prefs.edit().putString(PREF_KEY, id.key).apply()
    }
}

val LocalTokens = staticCompositionLocalOf { GraphiteTokens }

/** The current design tokens: `T.text`, `T.border`, ... */
val T: Tokens
    @Composable get() = LocalTokens.current

/** Inter, bundled in res/font (OFL; licence in assets/licenses/Inter-OFL.txt,
 *  from the npm package inter-font 3.19.0). Works offline. */
val Inter = FontFamily(
    Font(R.font.inter_regular, FontWeight.Normal),
    Font(R.font.inter_medium, FontWeight.Medium),
    Font(R.font.inter_semibold, FontWeight.SemiBold),
    Font(R.font.inter_bold, FontWeight.Bold),
    Font(R.font.inter_extrabold, FontWeight.ExtraBold),
)

/** Kit type: Inter, 15 sp body at 1.55 line height; Apple-like weights,
 *  as on the desktop: headlines bold, titles and buttons semibold. */
private val type = Typography().let { base ->
    Typography(
        displayLarge = base.displayLarge.copy(fontFamily = Inter),
        displayMedium = base.displayMedium.copy(fontFamily = Inter),
        displaySmall = base.displaySmall.copy(fontFamily = Inter),
        headlineLarge = base.headlineLarge.copy(fontFamily = Inter),
        headlineMedium = base.headlineMedium.copy(fontFamily = Inter),
        headlineSmall = TextStyle(fontFamily = Inter, fontSize = 24.sp, lineHeight = 29.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.02).em),
        titleLarge = TextStyle(fontFamily = Inter, fontSize = 18.sp, lineHeight = 24.sp, fontWeight = FontWeight.SemiBold, letterSpacing = (-0.01).em),
        titleMedium = TextStyle(fontFamily = Inter, fontSize = 15.sp, lineHeight = 21.sp, fontWeight = FontWeight.SemiBold),
        titleSmall = base.titleSmall.copy(fontFamily = Inter),
        bodyLarge = TextStyle(fontFamily = Inter, fontSize = 15.sp, lineHeight = 23.sp),
        bodyMedium = TextStyle(fontFamily = Inter, fontSize = 14.sp, lineHeight = 21.sp),
        bodySmall = TextStyle(fontFamily = Inter, fontSize = 13.sp, lineHeight = 19.sp),
        labelLarge = TextStyle(fontFamily = Inter, fontSize = 14.sp, fontWeight = FontWeight.SemiBold),
        labelMedium = TextStyle(fontFamily = Inter, fontSize = 12.sp, fontWeight = FontWeight.Medium),
        // The kit's "eyebrow": small spaced capitals. Nothing in the app
        // is smaller than 12 sp.
        labelSmall = TextStyle(fontFamily = Inter, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 0.06.em),
    )
}

/** Graphite radii: buttons and inputs 8-10, cards 14, hero surfaces 28. */
private val shapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(14.dp),
    large = RoundedCornerShape(22.dp),
    extraLarge = RoundedCornerShape(28.dp),
)

@Composable
fun MdTheme(content: @Composable () -> Unit) {
    val ctx = LocalContext.current
    remember { ThemeStore.load(ctx.getSharedPreferences("md", Context.MODE_PRIVATE)) }
    val t = ThemeStore.shown(ctx).tokens
    val base = if (t.isLight) lightColorScheme() else darkColorScheme()
    val scheme = base.copy(
        primary = t.primary, onPrimary = t.onPrimary,
        primaryContainer = t.accentBg, onPrimaryContainer = t.accentFg,
        secondary = t.accent, onSecondary = t.onAccent,
        secondaryContainer = t.accentBg, onSecondaryContainer = t.text,
        tertiary = t.highlight,
        background = t.bg, onBackground = t.text,
        surface = t.surface, onSurface = t.text,
        surfaceVariant = t.surface2, onSurfaceVariant = t.text2,
        surfaceContainerLowest = t.bg, surfaceContainerLow = t.surface, surfaceContainer = t.bar,
        surfaceContainerHigh = t.surface2, surfaceContainerHighest = t.surfaceHover,
        inverseSurface = t.toastBg, inverseOnSurface = t.toastFg, inversePrimary = t.accent,
        // Material draws component edges in `outline`: the 3:1 control edge.
        outline = t.controlBorder, outlineVariant = t.border,
        error = t.danger, onError = if (t.isLight) Color.White else Color(0xFF101114), errorContainer = t.dangerSoft, onErrorContainer = t.danger,
        scrim = Color(0x99000000),
    )

    // Status and navigation bar icons: dark on the light theme, light otherwise.
    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val window = (view.context as? Activity)?.window ?: return@SideEffect
            WindowCompat.getInsetsController(window, view).apply {
                isAppearanceLightStatusBars = t.isLight
                isAppearanceLightNavigationBars = t.isLight
            }
        }
    }

    CompositionLocalProvider(LocalTokens provides t) {
        MaterialTheme(colorScheme = scheme, typography = type, shapes = shapes) {
            // On a TV: the focus look and larger text (ui/tv/TvFocus.kt); no-op on phones.
            com.mydomain.android.ui.tv.TvAdapt {
                // Solid canvas: no star field, glow or glass behind normal screens.
                Box(Modifier.fillMaxSize().background(t.bg)) { content() }
            }
        }
    }
}
