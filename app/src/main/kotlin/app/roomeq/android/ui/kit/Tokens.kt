package app.roomeq.android.ui.kit

import android.content.Context
import android.content.res.Configuration
import android.graphics.Typeface

/**
 * The design tokens of the 2026-12 redesign: every colour, type size, radius and touch size of the app, defined here and nowhere else.
 *
 * Colours come from the approved mockup (`:root` is [light], `[data-theme=dark]` is [dark]); [of] follows the phone's dark mode. Screens
 * read the [Scheme] of their context; the older screens read the same colours through [app.roomeq.android.ui.Pal], which only maps its
 * names onto this object and writes no colour of its own. The per-item chart palettes the mockup does not have (one colour per spot,
 * per curve slot and per side, and H4-H5) are here too, unchanged from the app before the redesign; TokensTest checks the mockup's
 * colours against a copy of its CSS variables (src/test/resources/redesign/mockup-tokens.css).
 *
 * Deviations from the mockup, each forced by a contrast rule the app already tests (ChartColorsTest, WidgetsTest):
 *  - [Scheme.seriesSpot] (light) and [Scheme.seriesNoise] (both themes) are darker or lighter than the mockup's greys, so every chart
 *    line has at least 3:1 against the page and the card (WCAG 1.4.11). The noise line is dashed, so it never reads as a spot.
 *  - [Scheme.hatchFill] is darker (light) or lighter (dark) than the mockup's hatch, so the zone outside the fit range differs from the
 *    plot by at least 1.5:1. The stripes keep the mockup's look: [Scheme.hatchLine] is the mockup's lighter stripe colour.
 */
object Tokens {
    /** One theme's colours. Every value is an opaque ARGB colour unless its comment says it is translucent. */
    class Scheme(
        val dark: Boolean,
        // ---- surfaces and text
        /** The page behind everything. */
        val bg: Int,
        /** Cards, lists, sheets and dialogs. */
        val surface: Int,
        /** Quiet fills: the navigation bar, the "Measured with" strip, a neutral row icon, the tree root. */
        val surface2: Int,
        /** Tracks and empty bars: progress, meters, the disabled button. */
        val surface3: Int,
        /** Main text and the measured line. */
        val ink: Int,
        /** Supporting text: row values, captions, labels. */
        val muted: Int,
        /** The quietest text: chevrons, axis labels. */
        val faint: Int,
        /** Card outlines, dividers, gridlines. */
        val border: Int,
        // ---- roles
        /** The next step, the selection and "on the speaker": the one filled button, a selected option, the predicted line. */
        val accent: Int,
        val onAccent: Int,
        /** State cards ("On the speaker now"), selected chips and segments, the navigation pill. */
        val accentContainer: Int,
        val onAccentContainer: Int,
        /** Amber, "look at this": usable, but check it. */
        val warn: Int,
        val warnContainer: Int,
        /** Red: destructive actions only, as an outline and text, never a fill. */
        val danger: Int,
        val dangerContainer: Int,
        val onDanger: Int,
        /** Green: a check passed (icons only). */
        val ok: Int,
        // ---- chart series: one meaning per colour, on every chart
        /** Measured or average response: ink, 2 dp. */
        val seriesMeasured: Int,
        /** A single spot: grey, 1 dp. */
        val seriesSpot: Int,
        /** The target: grey, dashed. */
        val seriesTarget: Int,
        /** Predicted with EQ: teal (the accent). */
        val seriesPredicted: Int,
        /** Noise floor: grey, dashed. */
        val seriesNoise: Int,
        /** Second harmonic; its limit is dashed in the same colour. */
        val seriesH2: Int,
        /** Third harmonic; its limit is dashed in the same colour. */
        val seriesH3: Int,
        /** The goal band (target +- flatness): translucent teal. */
        val goalBand: Int,
        /** Outside the fit range: the hatch's fill and its stripes. */
        val hatchFill: Int,
        val hatchLine: Int,
        /** Behind a bottom sheet (translucent black). */
        val scrim: Int,
        /** The press highlight of everything tappable (a translucent mid grey that reads in both themes). */
        val ripple: Int,
        // ---- per-item chart palettes (not in the mockup; kept from the app before the redesign, see ChartColorsTest)
        /** One colour per spot (Spot 1 first); past the last they repeat. */
        val spotPalette: IntArray,
        /** One colour per curve slot; never teal (the predicted line and the goal band), grey or ink. */
        val curvePalette: IntArray,
        /** The two sides on a chart that shows both at once. */
        val sideLeft: Int,
        val sideRight: Int,
        /** H4 and H5 (one line) on the older distortion chart. */
        val seriesH45: Int,
        /** A low-SNR zone the fit leaves out (translucent grey) and its hatch lines (opaque, so they show on both fills). */
        val excludedFill: Int,
        val excludedHatch: Int,
    )

    val light = Scheme(
        dark = false,
        bg = c(0xFFF6F6F3), surface = c(0xFFFFFFFF), surface2 = c(0xFFEFEFEA), surface3 = c(0xFFE6E6E0),
        ink = c(0xFF1A1C1A), muted = c(0xFF5B5F5A), faint = c(0xFF8A8E88), border = c(0xFFD8D9D2),
        accent = c(0xFF0A6B66), onAccent = c(0xFFFFFFFF), accentContainer = c(0xFFCBE9E4), onAccentContainer = c(0xFF05302D),
        warn = c(0xFF9A5B00), warnContainer = c(0xFFFBE8CC), danger = c(0xFFB3261E), dangerContainer = c(0xFFF9DEDC), onDanger = c(0xFFFFFFFF),
        ok = c(0xFF2C7A35),
        seriesMeasured = c(0xFF1A1C1A), seriesSpot = c(0xFF898D86), seriesTarget = c(0xFF6B706A), seriesPredicted = c(0xFF0A6B66),
        seriesNoise = c(0xFF73776F), seriesH2 = c(0xFFC2560C), seriesH3 = c(0xFF2F64B5),
        goalBand = c(0x210A6B66), hatchFill = c(0xFFD0D1CA), hatchLine = c(0xFFEFEFEA),
        scrim = c(0x6B000000), ripple = c(0x38808080),
        spotPalette = intArrayOf(c(0xFF1F77B4), c(0xFFC85F00), c(0xFF2C8C2C), c(0xFF8C5FB9), c(0xFF8C564B), c(0xFFCD3C96)),
        curvePalette = intArrayOf(c(0xFF1F77B4), c(0xFFC85F00), c(0xFF8C5FB9), c(0xFFBE2864), c(0xFF2C8C2C), c(0xFF8C564B), c(0xFF966900)),
        sideLeft = c(0xFF007A7A), sideRight = c(0xFFBE2864), seriesH45 = c(0xFF8C5FB9),
        excludedFill = c(0x466E6E6E), excludedHatch = c(0xFF5B5F5A),
    )

    val dark = Scheme(
        dark = true,
        bg = c(0xFF111312), surface = c(0xFF1A1D1C), surface2 = c(0xFF222625), surface3 = c(0xFF2B302E),
        ink = c(0xFFE4E7E3), muted = c(0xFFA3A9A4), faint = c(0xFF747B76), border = c(0xFF343A38),
        accent = c(0xFF62CFC4), onAccent = c(0xFF00302C), accentContainer = c(0xFF124541), onAccentContainer = c(0xFFBFEDE7),
        warn = c(0xFFF0B460), warnContainer = c(0xFF3D2C10), danger = c(0xFFF2B8B5), dangerContainer = c(0xFF4A1A17), onDanger = c(0xFF601410),
        ok = c(0xFF86D38E),
        seriesMeasured = c(0xFFE4E7E3), seriesSpot = c(0xFF6A716C), seriesTarget = c(0xFF9AA19C), seriesPredicted = c(0xFF62CFC4),
        seriesNoise = c(0xFF7F8781), seriesH2 = c(0xFFF29A5A), seriesH3 = c(0xFF8DB4F2),
        goalBand = c(0x2462CFC4), hatchFill = c(0xFF383F3D), hatchLine = c(0xFF222625),
        scrim = c(0x6B000000), ripple = c(0x38808080),
        spotPalette = intArrayOf(c(0xFF5AA0E6), c(0xFFFF8C28), c(0xFF50C850), c(0xFFD0B2F8), c(0xFFC88C78), c(0xFFF082C8)),
        curvePalette = intArrayOf(c(0xFF5AA0E6), c(0xFFFF8C28), c(0xFFD0B2F8), c(0xFFF06E96), c(0xFF50C850), c(0xFFC88C78), c(0xFFEBBE3C)),
        sideLeft = c(0xFF3CC8BE), sideRight = c(0xFFF06E96), seriesH45 = c(0xFFD0B2F8),
        excludedFill = c(0x5A969696), excludedHatch = c(0xFFC9CEC9),
    )

    private fun c(argb: Long): Int = argb.toInt()

    /** True when the phone is in dark mode. */
    fun isDark(ctx: Context): Boolean = (ctx.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    /** The colours for [ctx]'s theme (follows the phone's dark mode). */
    fun of(ctx: Context): Scheme = if (isDark(ctx)) dark else light

    fun of(dark: Boolean): Scheme = if (dark) this.dark else light

    /**
     * Type scale (sp), system Roboto. Four sizes plus captions; nothing is smaller than [CAPTION].
     * Numbers use tabular figures ([TABULAR], set by [Kit.text] whenever a text holds a number).
     */
    object Type {
        /** The one instruction for the user's hands ("Hold the mic still"); one per screen. */
        const val INSTRUCTION = 26f
        /** Screen, sheet and dialog titles. */
        const val TITLE = 19f
        /** A card's lead line (an instruction or a state line inside a card). */
        const val LEAD = 16f
        /** A row's label ("Max filters"). */
        const val ROW_LABEL = 15f
        /** Body text and a trailing value in a row. */
        const val BODY = 14f
        /** A row's supporting value, chips, segments. */
        const val VALUE = 13f
        /** Captions, section labels, axis labels. The smallest size in the app. */
        const val CAPTION = 12f
        /** The A and B letters of the big A/B buttons. */
        const val DISPLAY = 44f
        /** OpenType feature for tabular (fixed-width) figures. */
        const val TABULAR = "tnum"

        /** Roboto Medium (weight 500), the weight of titles, labels and buttons. */
        val medium: Typeface get() = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        val regular: Typeface get() = Typeface.DEFAULT
    }

    /** Corner radii (dp). */
    object Radius {
        const val CARD = 18f
        const val BUTTON = 24f
        const val SHEET = 26f
        const val CHIP = 10f
        /** The fact grid and a tree node (inner cards). */
        const val INNER = 14f
        /** A leading row icon's tile. */
        const val ICON_TILE = 12f
        const val SNACKBAR = 12f
    }

    /** Sizes (dp). */
    object Size {
        /** The smallest touch target. */
        const val TOUCH = 48
        /** A row's height without a second line of text growing it. */
        const val ROW = 58
        const val ICON = 22
        const val ICON_SMALL = 18
        const val ICON_TILE = 36
        /** Small (secondary) button height; it still gets a 48 dp touch area. */
        const val BUTTON_SMALL = 36
        const val CHIP = 32
        const val SEGMENT = 40
    }
}
