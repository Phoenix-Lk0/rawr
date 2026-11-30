package com.rawr.camera.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp

// Leica palette (matches Tele Zoom) by default: pure black, neutral greys, Leica red as the only accent.
// Accent and the main neutrals come from the user theme (CapturePalette, Settings › Control Style).
internal object CaptureColors {
    // Rawr 17U fork, matte look (CaptureFlat): charcoal instead of black behind the controls, unless the user
    // picked a background colour of their own.
    val Background: Color
        get() = CapturePalette.color(ThemeColor.Background).let { if (CaptureFlat.on && it == Color.Black) CaptureFlat.Ground else it }
    val Surface: Color get() = if (CaptureFlat.on) CaptureFlat.Ground else Color(0xFF080808)
    val Panel: Color get() = CapturePalette.color(ThemeColor.Panel)
    val Accent: Color get() = CapturePalette.color(ThemeColor.Accent)
    // Values changed from default / selected: a lighter Leica red that stays readable as small text on black.
    val AccentSoft: Color get() = CapturePalette.color(ThemeColor.AccentSoft)
    val Chip: Color get() = CapturePalette.color(ThemeColor.Chip)
    val Outline = Color(0xFF2A2A2A)
    val TextSecondary: Color get() = CapturePalette.color(ThemeColor.TextSecondary)
    val Danger = Color(0xFFFF6961)
    val Success = Color(0xFF65D17A)

    val GlassTop = Color(0xFF181818).copy(alpha = .42f)
    val GlassMiddle = Color(0xFF0A0A0A).copy(alpha = .76f)
    val GlassBottom = Color(0xFF030303).copy(alpha = .88f)
    val GlassBorderActive: Color get() = Accent.copy(alpha = .30f)
    /** Text/icons on a filled accent: black on light accents (MONO, SAGE), white on dark ones (LEICA red). */
    val OnAccent: Color get() = if (Accent.luminance() > .5f) Color.Black else Color.White
    // Rawr 17U fork: neutral on a dark accent (was a fixed pink, also on the Steel and Sage accents).
    val OnAccentSoft: Color get() = if (Accent.luminance() > .5f) Color.Black.copy(alpha = .65f) else Color.White.copy(alpha = .78f)
    val ViewfinderPanel = Color(0xFF080808).copy(alpha = .66f)

    val Line = Color.White.copy(alpha = .085f)
    val StrongLine = Color.White.copy(alpha = .14f)
    val Muted = Color.White.copy(alpha = .46f)
}

/**
 * Rawr 17U fork, regrouped capture screen (ValuesBelowPicture): flat controls - one dark fill and no outline on the
 * value tiles, lens buttons, the buttons beside the shutter and the mode strip; the theme colour fills what is on.
 */
internal object CaptureFlat {
    val on: Boolean get() = ValuesBelowPicture.enabled

    // Rawr 17U fork, matte look, second pass: dull matte, not glossy. One flat neutral grey per level (no fall from
    // top to bottom, no lit hairline at the edge, no blue cast), the panels one clear step lighter than the ground.
    // debug.rawr.ui_matte gloss brings back the first pass (gradient + hairline) for comparison;
    // debug.rawr.ui_matte_grey "ground,panel" (hex, e.g. 1e1e1e,2b2b2b) tries other greys. Read when the app starts.
    private fun prop(name: String): String = try {
        com.rawr.camera.integration.SystemPropertiesUtil.get(name) ?: ""
    } catch (e: Throwable) {
        ""
    }
    private val gloss: Boolean by lazy { prop("debug.rawr.ui_matte") == "gloss" }
    private val greys: Pair<Color, Color>? by lazy {
        val parts = prop("debug.rawr.ui_matte_grey").split(',').map { it.trim().removePrefix("#") }
        if (parts.size != 2) null else runCatching {
            Color(0xFF000000 or parts[0].toLong(16)) to Color(0xFF000000 or parts[1].toLong(16))
        }.getOrNull()
    }

    val Ground: Color by lazy { greys?.first ?: if (gloss) Color(0xFF0E0F11) else Color(0xFF1C1C1C) }
    val Fill: Color by lazy { greys?.second ?: if (gloss) Color(0xFF1A1B1F) else Color(0xFF2A2A2A) }
    private val FillTop = Color(0xFF1F2024)
    private val FillBottom = Color(0xFF16171A)
    private val TextColour: Color by lazy { if (gloss) Color(0xFFECE9E2) else Color(0xFFEDEDED) }
    val text: Color get() = if (on) TextColour else Color.White
    fun fill(before: Color): Color = if (on) Fill else before
    fun outline(before: Color): Color = if (on) Color.Transparent else before
    private val solid: Brush by lazy {
        if (gloss) Brush.verticalGradient(listOf(FillTop, FillBottom)) else SolidColor(Fill)
    }
    private val overPicture: Brush by lazy {
        if (gloss) Brush.verticalGradient(listOf(FillTop.copy(alpha = .86f), FillBottom.copy(alpha = .86f)))
        else SolidColor(Fill.copy(alpha = .88f))
    }
    fun brush(overPicture: Boolean = false): Brush = if (overPicture) this.overPicture else solid
    /** The first pass's hairline (the edge of frosted glass); the dull matte has none. */
    val edge: Brush? by lazy {
        if (gloss) Brush.verticalGradient(listOf(Color.White.copy(alpha = .11f), Color.White.copy(alpha = .03f))) else null
    }
    /** Backing of what opens over the picture (film and look sheets, value tape): the ground, not black. */
    val sheet: Color get() = if (on) Ground.copy(alpha = if (gloss) .70f else .82f) else Color.Black.copy(alpha = .62f)
}

/** Background of a control: the matte panel when [color] is the flat fill, the plain colour otherwise (accent, old look). */
internal fun Modifier.flatPanel(color: Color, shape: Shape = RectangleShape, overPicture: Boolean = false): Modifier =
    if (CaptureFlat.on && color == CaptureFlat.Fill) {
        background(CaptureFlat.brush(overPicture), shape).let { m -> CaptureFlat.edge?.let { m.border(.75.dp, it, shape) } ?: m }
    } else {
        background(color, shape)
    }

/** Backing of a sheet over the picture, with the same hairline as the panels in the matte look. */
internal fun Modifier.flatSheet(shape: Shape, before: Color = Color.Black.copy(alpha = .62f)): Modifier =
    if (CaptureFlat.on) {
        background(CaptureFlat.sheet, shape).let { m -> CaptureFlat.edge?.let { m.border(.75.dp, it, shape) } ?: m }
    } else {
        background(before, shape)
    }


internal object CaptureDimens {
    val TopBarHeight = 48.dp
    val MonitorHeight = 22.dp
    val VideoControlsClassicHeight = 174.dp
    // Lens 30 + compact shutter row 78 + video record row 62.
    val CompactVideoControlsMinimumHeight = 170.dp
    val VideoRecordRowHeight = 62.dp
    val VideoMonitorBottomInset = 6.dp
    val QuickRowHeight = 38.dp
    val ExposureControlHeight = QuickRowHeight
    val ViewfinderHorizontalPadding = 12.dp
    val ViewfinderBottomPadding = 10.dp
    val ControlGap = 6.dp
    val ShutterOuter = 70.dp
    val ShutterInner = 60.dp
    /** White STOP square inside the record ring while recording. */
    val VideoStopInner = 30.dp
    val Thumbnail = 48.dp
    val ScopeCompactWidth = 112.dp
    val ScopeCompactHeight = 84.dp

    // Shared compact top-bar palette geometry. COLOR RENDER and MONITORING use
    // the same shell so tuning one does not silently diverge from the other.
    val TopBarPalettePortraitWidth = 300.dp
    val TopBarPaletteLandscapeWidth = 250.dp
    val TopBarPaletteBodyHeight = 128.dp
    val TopBarPaletteProfileViewportHeight = 108.dp
    val TopBarPaletteTabHeight = 20.dp
    val TopBarPaletteMajorChoiceHeight = 32.dp
    val TopBarPaletteMinorChoiceHeight = 27.dp
    val TopBarPaletteSplitGap = 8.dp
    val TopBarPaletteInnerGap = 4.dp

    // Placement belongs to the viewfinder composition because it is relative to
    // scopes and exposure controls, not to the palette content itself.
    val TopBarPalettePortraitBottomPadding = 88.dp
    // A plain margin from the start edge: the panel's landscape box is now the box it draws in,
    // so this no longer has to pull back the unturned box's overhang.
    val TopBarPaletteLandscapeStartOffset = 12.dp
    val TopBarPaletteLandscapeCrossOffset = 12.dp

    val ExposureMinorTickHeight = 6.dp
    val ExposureMajorTickHeight = 10.dp
    val ExposureHorizontalInset = 12.dp
    val ExposureCornerRadius = 11.dp
    val ExposureCenterGap = 62.dp
    val ExposureRailCenterY = 19.dp
    val ExposureIndexTop = 2.dp
    val ExposureIndexTopEnd = 6.dp
    val ExposureIndexBottomStart = 32.dp
    val ExposureIndexBottom = 36.dp
    val ExposureDetentSpacing = 24.dp
    val GlassControlRadius = 11.dp

    // V2 compact button strip between ExposureMonitor and the shutter row.
    // Two-line stacked height: value above, icon + label below.
    val CompactParamRowHeight = 30.dp
    val CompactParamTwoLineHeight = 46.dp
    val CompactParamRowEdgeInset = 8.dp
    val CompactParamColumnWeights = listOf(1f, 1f, 1f, 1.15f, 1f)
    val CompactParamRadius = 12.dp
    val CompactPillHeight = 48.dp
    val CompactPillMinWidth = 56.dp
}

// Rawr 17U fork: with the regrouped capture screen (ValuesBelowPicture) the capture texts are set in the system
// sans-serif, whose figures are of one width too; the monospace face otherwise, as before.
internal val CaptureMono: FontFamily
    get() = if (ValuesBelowPicture.enabled) FontFamily.SansSerif else FontFamily.Monospace
