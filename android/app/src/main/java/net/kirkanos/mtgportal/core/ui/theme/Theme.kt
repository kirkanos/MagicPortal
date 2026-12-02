package net.kirkanos.mtgportal.core.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import net.kirkanos.mtgportal.R
import net.kirkanos.mtgportal.core.ui.components.FoilTilt
import net.kirkanos.mtgportal.core.ui.components.LocalFoilTilt

// The palette of the web UI (:root in app/css/style.css), so app and browser
// look like the same product. The web UI is dark only; so is the app.
object PortalColors {
    val Bg = Color(0xFF12131A)
    val BgElevated = Color(0xFF1B1D29)
    val BgCard = Color(0xFF21232F)
    val Text = Color(0xFFE8E8F0)
    val TextDim = Color(0xFF9A9CAE)
    val Accent = Color(0xFFC9A24D)
    val Accent2 = Color(0xFF7B5CFF)
    val Border = Color(0xFF2F3140)
    val Red = Color(0xFFE05656)
    val Green = Color(0xFF4DBB6A)
}

/**
 * The web's fonts (app/fonts): Alegreya, a book serif, for card names,
 * headings and values; Alegreya Sans for everything else. Both SIL OFL 1.1.
 */
object PortalFonts {
    @OptIn(ExperimentalTextApi::class)
    private fun serif(weight: FontWeight) =
        Font(R.font.alegreya, weight, variationSettings = FontVariation.Settings(FontVariation.weight(weight.weight)))

    val Serif = FontFamily(serif(FontWeight.Normal), serif(FontWeight.Medium), serif(FontWeight.SemiBold), serif(FontWeight.Bold))
    val Sans = FontFamily(
        Font(R.font.alegreya_sans_regular, FontWeight.Normal),
        Font(R.font.alegreya_sans_medium, FontWeight.Medium),
        Font(R.font.alegreya_sans_bold, FontWeight.SemiBold),
        Font(R.font.alegreya_sans_bold, FontWeight.Bold),
    )
}

// Material's type scale with our fonts: headlines and titles serif, the rest sans.
private val PortalTypography = Typography().run {
    copy(
        displayLarge = displayLarge.copy(fontFamily = PortalFonts.Serif),
        displayMedium = displayMedium.copy(fontFamily = PortalFonts.Serif),
        displaySmall = displaySmall.copy(fontFamily = PortalFonts.Serif),
        headlineLarge = headlineLarge.copy(fontFamily = PortalFonts.Serif),
        headlineMedium = headlineMedium.copy(fontFamily = PortalFonts.Serif),
        headlineSmall = headlineSmall.copy(fontFamily = PortalFonts.Serif),
        titleLarge = titleLarge.copy(fontFamily = PortalFonts.Serif, fontWeight = FontWeight.Bold),
        titleMedium = titleMedium.copy(fontFamily = PortalFonts.Sans),
        titleSmall = titleSmall.copy(fontFamily = PortalFonts.Sans),
        bodyLarge = bodyLarge.copy(fontFamily = PortalFonts.Sans),
        bodyMedium = bodyMedium.copy(fontFamily = PortalFonts.Sans),
        bodySmall = bodySmall.copy(fontFamily = PortalFonts.Sans),
        labelLarge = labelLarge.copy(fontFamily = PortalFonts.Sans),
        labelMedium = labelMedium.copy(fontFamily = PortalFonts.Sans),
        labelSmall = labelSmall.copy(fontFamily = PortalFonts.Sans),
    )
}

private val Scheme = darkColorScheme(
    primary = PortalColors.Accent,
    onPrimary = PortalColors.Bg,
    secondary = PortalColors.Accent2,
    background = PortalColors.Bg,
    onBackground = PortalColors.Text,
    surface = PortalColors.BgElevated,
    onSurface = PortalColors.Text,
    surfaceVariant = PortalColors.BgCard,
    onSurfaceVariant = PortalColors.TextDim,
    outline = PortalColors.Border,
    error = PortalColors.Red,
)

@Composable
fun MtgPortalTheme(content: @Composable () -> Unit) {
    val context = LocalContext.current
    // One tilt source for every foil tile; the sensor only runs while one is shown.
    val tilt = remember { FoilTilt(context.applicationContext) }
    CompositionLocalProvider(LocalFoilTilt provides tilt) {
        MaterialTheme(colorScheme = Scheme, typography = PortalTypography, content = content)
    }
}
