package com.mydomain.android.ui

import dev.chrisbanes.haze.hazeSource
import android.app.Activity
import android.content.Context
import android.content.SharedPreferences
import androidx.annotation.StringRes
import androidx.compose.foundation.Image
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
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import com.mydomain.android.R

// The same design tokens as the desktop (apps/desktop/ui/src/styles/tokens.css),
// from the owner's brand kit (docs/design/my-domain-brand-theme-kit.html; the
// rules are in docs/design/theme.md). Two themes, Dark (cosmic-blue, the
// default) and Light, as on the desktop.

/** Dark and Light. `key` is what's stored in SharedPreferences and
 *  matches the desktop's data-theme value. */
enum class ThemeId(val key: String, @StringRes val label: Int, @StringRes val desc: Int) {
    CosmicBlue("cosmic-blue", R.string.theme_cosmic_blue, R.string.theme_cosmic_blue_desc),
    Light("light", R.string.theme_light, R.string.theme_light_desc);

    val tokens: Tokens
        get() = when (this) {
            CosmicBlue -> CosmicBlueTokens
            Light -> LightTokens
        }

    companion object {
        /** A retired dark theme (aurora, ocean, midnight) opens as Dark. */
        fun fromKey(key: String?): ThemeId = entries.firstOrNull { it.key == key } ?: CosmicBlue
    }
}

@Immutable
data class Tokens(
    val bg: Color,
    /** Glass panel (translucent over the sky): opaque enough (78%) that
     *  [text2] and [text3] keep 4.5:1 on it over the star field's
     *  brightest point. */
    val surface: Color,
    /** Raised: inputs, incoming bubbles, selected backgrounds. */
    val surface2: Color,
    /** Opaque panel for bars, dialogs and sheets over moving content. */
    val bar: Color,
    val border: Color,
    val borderStrong: Color,
    /** Edges of text fields and an off switch: 3:1 on every surface
     *  (WCAG 1.4.11). Decorative card borders keep [border]. */
    val controlBorder: Color,
    val text: Color,
    val text2: Color,
    val text3: Color,
    /** Primary action colour; buttons draw [gradient] over it. */
    val primary: Color,
    val onPrimary: Color,
    /** Brand gradient stops (fraction to colour), drawn at about 120 degrees. */
    val gradient: List<Pair<Float, Color>>,
    /** Laid over [gradient] on primary buttons only, so the white label
     *  keeps 4.5:1 at the gradient's lightest stop. */
    val primaryScrim: Color,
    val secondaryButton: Color,
    val secondaryButtonBorder: Color,
    /** Interaction: focus, selection, active navigation. */
    val accent: Color,
    val onAccent: Color,
    /** The accent when used as text or an icon on [surface]. */
    val accentFg: Color,
    /** A faint accent wash behind selected items. */
    val accentBg: Color,
    val accentSoft: Color,
    /** Reserved for rare, important moments. */
    val highlight: Color,
    /** The highlight used as text (the brand tagline). */
    val highlightFg: Color,
    val success: Color,
    val successSoft: Color,
    val warning: Color,
    val danger: Color,
    val dangerSoft: Color,
    val toastBg: Color,
    val toastFg: Color,
    /** Draw the star field behind everything. */
    val starField: Boolean,
    /** Tints the star field towards [bg]. */
    val veil: Color,
    /** The soft radial glow at the top right; Transparent for none. */
    val glow: Color,
    /** Status dots glow (off in the quiet theme). */
    val dotGlow: Boolean,
    val isLight: Boolean,
    /** Liquid glass cards (see-through, a lit top edge), as on the desktop. */
    val glass: Boolean = false,
) {
    /** The brand gradient as a brush (diagonal, like the kit's 120deg). */
    val brush: Brush
        get() = Brush.linearGradient(*gradient.toTypedArray(), start = Offset.Zero, end = Offset.Infinite)
}

private val Gold = Color(0xFFF2C36B)
private val Success = Color(0xFF4ADE9C)
private val Danger = Color(0xFFF87185)

/** Cosmic Blue: the brand default. Deep navy, Royal Blue actions, Electric
 *  Cyan for interaction, Cosmic Gold for highlights. */
private val CosmicBlueTokens = Tokens(
    bg = Color(0xFF060C1A), surface = Color(0xE6060B16), surface2 = Color(0xEB0C1423), bar = Color(0xFF0B1322),
    border = Color(0x1AFFFFFF), borderStrong = Color(0x2EFFFFFF), controlBorder = Color(0xFF6B84A8),
    text = Color(0xFFEAF0F8), text2 = Color(0xFFB4C1D3), text3 = Color(0xFF8D9DB5),
    primary = Color(0xFF2563EB), onPrimary = Color.White,
    // One calm blue (white on it is 5.2:1), no gradient, no veil.
    gradient = listOf(0f to Color(0xFF2563EB), 1f to Color(0xFF2563EB)),
    primaryScrim = Color.Transparent,
    secondaryButton = Color(0x14FFFFFF), secondaryButtonBorder = Color(0x1FFFFFFF),
    accent = Color(0xFF4CC9F0), onAccent = Color(0xFF041321), accentFg = Color(0xFF4CC9F0),
    accentBg = Color(0x144CC9F0), accentSoft = Color(0xFF7FB0FF), highlight = Gold, highlightFg = Gold,
    success = Success, successSoft = Color(0x244ADE9C), warning = Gold,
    danger = Danger, dangerSoft = Color(0x21F87185),
    toastBg = Color(0xFFEAF0F8), toastFg = Color(0xFF071525),
    starField = true, veil = Color(0x94040812), glow = Color(0x38123464), dotGlow = true, isLight = false,
    glass = true,
)

/** Cosmic Light: the light-mode companion. Cloud background, white cards,
 *  Ink text. */
private val LightTokens = Tokens(
    bg = Color(0xFFF4F8FF), surface = Color(0xDBFFFFFF), surface2 = Color(0xFFE7F0FF), bar = Color(0xF5FFFFFF),
    border = Color(0xFFDCE8F7), borderStrong = Color(0xFFC3D5EC), controlBorder = Color(0xFF73859E),
    // Muted Blue deepened to 4.5:1 on surface2 (was #61738D).
    text = Color(0xFF10213D), text2 = Color(0xFF33476A), text3 = Color(0xFF56677F),
    primary = Color(0xFF1769E8), onPrimary = Color.White,
    gradient = listOf(0f to Color(0xFF1769E8), 1f to Color(0xFF1769E8)),
    // #38BDF8 alone is 2.1:1 under white.
    primaryScrim = Color.Transparent,
    secondaryButton = Color.White, secondaryButtonBorder = Color(0xFFC3D5EC),
    // Accent was #38BDF8 (2.1:1 on white): switches, the battery line and
    // selection rings need 3:1. Status colours and the tagline darkened to
    // 4.5:1 on surface2 (were #059669, #B45309, #E11D48, #9A6400).
    accent = Color(0xFF0284C7), onAccent = Color(0xFF041321), accentFg = Color(0xFF0369A1),
    accentBg = Color(0x171769E8), accentSoft = Color(0xFF38BDF8), highlight = Color(0xFFF5B942), highlightFg = Color(0xFF8A5900),
    success = Color(0xFF047857), successSoft = Color(0x1F059669), warning = Color(0xFF9A4508),
    danger = Color(0xFFBE123C), dangerSoft = Color(0x1AE11D48),
    toastBg = Color(0xFF10213D), toastFg = Color(0xFFF4F8FF),
    starField = false, veil = Color.Transparent, glow = Color(0x3838BDF8), dotGlow = true, isLight = true,
)

/** The chosen theme, persisted in the app's "md" SharedPreferences under
 *  "theme". Compose re-themes the whole app when [current] changes. */
object ThemeStore {
    const val PREF_KEY = "theme"
    var current by mutableStateOf(ThemeId.CosmicBlue)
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
     *  across a dark room), so a light choice shows as Cosmic Blue there. */
    fun shown(ctx: Context): ThemeId =
        if (current.tokens.isLight && com.mydomain.android.ui.tv.FormFactor.isTv(ctx)) ThemeId.CosmicBlue else current

    /** Switch now and remember it for the next launch. */
    fun set(prefs: SharedPreferences, id: ThemeId) {
        current = id
        prefs.edit().putString(PREF_KEY, id.key).apply()
    }
}

val LocalTokens = staticCompositionLocalOf { CosmicBlueTokens }

/** The sky behind every screen, for glass cards to blur (null: no glass). */
val LocalHaze = staticCompositionLocalOf<dev.chrisbanes.haze.HazeState?> { null }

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

/** Kit radii: buttons and inputs 12, cards 18, hero surfaces 28. */
private val shapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(20.dp),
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
        background = Color.Transparent, onBackground = t.text,
        surface = t.surface, onSurface = t.text,
        surfaceVariant = t.surface2, onSurfaceVariant = t.text2,
        surfaceContainerLowest = t.bar, surfaceContainerLow = t.bar, surfaceContainer = t.bar,
        surfaceContainerHigh = t.bar, surfaceContainerHighest = t.surface2,
        inverseSurface = t.toastBg, inverseOnSurface = t.toastFg, inversePrimary = t.accent,
        // Material draws component edges in `outline`: the 3:1 control edge.
        outline = t.controlBorder, outlineVariant = t.border,
        error = t.danger, onError = Color.White, errorContainer = t.dangerSoft, onErrorContainer = t.danger,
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
            val haze = androidx.compose.runtime.remember { dev.chrisbanes.haze.HazeState() }
            Box(Modifier.fillMaxSize().background(t.bg)) {
              // The sky: the layer the glass cards blur (LocalHaze).
              Box(Modifier.fillMaxSize().then(if (t.glass) Modifier.hazeSource(haze) else Modifier)) {
                if (t.starField) {
                    Image(
                        painterResource(R.drawable.space_bg), contentDescription = null,
                        modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Crop,
                    )
                    Box(Modifier.fillMaxSize().background(t.veil))
                }
                if (t.glow != Color.Transparent) {
                    Box(
                        Modifier.fillMaxSize().drawBehind {
                            drawRect(
                                Brush.radialGradient(
                                    listOf(t.glow, Color.Transparent),
                                    center = Offset(size.width * 0.75f, -size.height * 0.15f),
                                    radius = size.maxDimension * 0.6f,
                                ),
                            )
                        },
                    )
                }
              }
                CompositionLocalProvider(LocalHaze provides (if (t.glass) haze else null)) { content() }
            }
            }
        }
    }
}
