package dev.oryxisandroid

import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.graphics.drawable.toDrawable
import androidx.core.view.WindowCompat

// The mint green of the app's mark on layers of a dark slate. The tertiary
// colour, an amber, is for what asks for attention without being an error.
private val dark = darkColorScheme(
    primary = Color(0xFF7FD1AE),
    onPrimary = Color(0xFF06281B),
    primaryContainer = Color(0xFF1D4A3A),
    onPrimaryContainer = Color(0xFFBDF2DA),
    inversePrimary = Color(0xFF1B6B4F),
    secondary = Color(0xFFB0CCBF),
    onSecondary = Color(0xFF1C352B),
    secondaryContainer = Color(0xFF243B33),
    onSecondaryContainer = Color(0xFFCBE9DB),
    tertiary = Color(0xFFF0C274),
    onTertiary = Color(0xFF412D00),
    tertiaryContainer = Color(0xFF362D1B),
    onTertiaryContainer = Color(0xFFF9DFAE),
    error = Color(0xFFFFB4A9),
    onError = Color(0xFF5F150F),
    errorContainer = Color(0xFF4C1F1B),
    onErrorContainer = Color(0xFFFFDAD4),
    background = Color(0xFF0F1416),
    onBackground = Color(0xFFE2E8E6),
    surface = Color(0xFF0F1416),
    onSurface = Color(0xFFE2E8E6),
    surfaceVariant = Color(0xFF2A3338),
    onSurfaceVariant = Color(0xFFB3BFC1),
    surfaceTint = Color(0xFF7FD1AE),
    inverseSurface = Color(0xFFE2E8E6),
    inverseOnSurface = Color(0xFF232B2E),
    outline = Color(0xFF7D8A8D),
    outlineVariant = Color(0xFF333E42),
    surfaceBright = Color(0xFF343E42),
    surfaceDim = Color(0xFF0F1416),
    surfaceContainerLowest = Color(0xFF0A0E10),
    surfaceContainerLow = Color(0xFF171E21),
    surfaceContainer = Color(0xFF1B2326),
    surfaceContainerHigh = Color(0xFF232C30),
    surfaceContainerHighest = Color(0xFF2D373B),
)

private val light = lightColorScheme(
    primary = Color(0xFF1B6B4F),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFB4F0D5),
    onPrimaryContainer = Color(0xFF002C1D),
    inversePrimary = Color(0xFF7FD1AE),
    secondary = Color(0xFF4B635A),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFD5EADF),
    onSecondaryContainer = Color(0xFF0D241B),
    tertiary = Color(0xFF7A5900),
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFFFEDC8),
    onTertiaryContainer = Color(0xFF3A2900),
    error = Color(0xFFB3261E),
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFFBE1DE),
    onErrorContainer = Color(0xFF410E0B),
    background = Color(0xFFF4F8F6),
    onBackground = Color(0xFF161D1A),
    surface = Color(0xFFF4F8F6),
    onSurface = Color(0xFF161D1A),
    surfaceVariant = Color(0xFFDCE5E0),
    onSurfaceVariant = Color(0xFF424D48),
    surfaceTint = Color(0xFF1B6B4F),
    inverseSurface = Color(0xFF2B322F),
    inverseOnSurface = Color(0xFFECF2EE),
    outline = Color(0xFF6D7873),
    outlineVariant = Color(0xFFC5CFCA),
    surfaceBright = Color(0xFFF4F8F6),
    surfaceDim = Color(0xFFD5DCD8),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFFFFFFF),
    surfaceContainer = Color(0xFFEAF1ED),
    surfaceContainerHigh = Color(0xFFE5ECE8),
    surfaceContainerHighest = Color(0xFFDDE5E1),
)

private val typography = Typography().run {
    copy(
        headlineSmall = headlineSmall.copy(fontWeight = FontWeight.SemiBold),
        titleLarge = titleLarge.copy(fontWeight = FontWeight.SemiBold),
        titleMedium = titleMedium.copy(letterSpacing = 0.sp),
        bodyLarge = bodyLarge.copy(letterSpacing = 0.1.sp),
        bodyMedium = bodyMedium.copy(letterSpacing = 0.1.sp),
        bodySmall = bodySmall.copy(letterSpacing = 0.2.sp),
    )
}

private val shapes = Shapes(
    extraSmall = RoundedCornerShape(6.dp),
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(14.dp),
    large = RoundedCornerShape(20.dp),
    extraLarge = RoundedCornerShape(28.dp),
)

object Space {
    /** Between the parts of one thing. */
    val small = 8.dp

    /** Between things. */
    val gap = 12.dp

    /** To the edges of the screen, and inside a card. */
    val page = 16.dp

    /** What a form's lines are kept to on a wide screen. */
    val widest = 640.dp

    /** Below the last row, for the add button. */
    val button = 88.dp
}

@Composable
fun isDark(appearance: Appearance) = when (appearance) {
    Appearance.System -> isSystemInDarkTheme()
    Appearance.Dark -> true
    Appearance.Light -> false
}

@Composable
fun AppTheme(isDark: Boolean, content: @Composable () -> Unit) =
    MaterialTheme(if (isDark) dark else light, shapes = shapes, typography = typography, content = content)

/** What the system draws over and behind the app. [dark]: what is under its bars. */
@Composable
fun SystemBars(dark: Boolean) {
    val window = LocalActivity.current?.window ?: return
    val background = MaterialTheme.colorScheme.background
    LaunchedEffect(window, dark, background) {
        WindowCompat.getInsetsController(window, window.decorView).run {
            isAppearanceLightStatusBars = !dark
            isAppearanceLightNavigationBars = !dark
        }
        // Seen for a moment beside a keyboard that comes or goes.
        window.setBackgroundDrawable(background.toArgb().toDrawable())
    }
}

/** Little height, as on a phone held sideways: no room for bars. */
@Composable
fun isLow() = LocalConfiguration.current.screenHeightDp < 480
