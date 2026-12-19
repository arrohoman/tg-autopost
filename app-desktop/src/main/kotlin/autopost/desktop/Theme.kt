package autopost.desktop

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * The app's look (the 2026-12-20 redesign): calm neutral surfaces, one blue accent for selection and the main action,
 * and status colours that always mean the same thing (green done, amber waiting or dry run, red needs you, blue info).
 * Follows the Windows light or dark setting.
 */
@Immutable
data class StatusColors(
    val successBg: Color,
    val successFg: Color,
    val warningBg: Color,
    val warningFg: Color,
    val dangerBg: Color,
    val dangerFg: Color,
    val infoBg: Color,
    val infoFg: Color,
    val neutralBg: Color,
    val neutralFg: Color,
    val sidebar: Color,
    val canvas: Color,
)

private val LightStatus = StatusColors(
    successBg = Color(0xFFE3F4EA), successFg = Color(0xFF16643A),
    warningBg = Color(0xFFFCF0D6), warningFg = Color(0xFF7A4F05),
    dangerBg = Color(0xFFFCE6E6), dangerFg = Color(0xFF9B2323),
    infoBg = Color(0xFFE5EEFB), infoFg = Color(0xFF1D4F91),
    neutralBg = Color(0xFFEEEFF1), neutralFg = Color(0xFF41454C),
    sidebar = Color(0xFFF4F5F7), canvas = Color(0xFFFAFAFB),
)

private val DarkStatus = StatusColors(
    successBg = Color(0xFF173A27), successFg = Color(0xFF8FD9AE),
    warningBg = Color(0xFF3D2E0F), warningFg = Color(0xFFF3C978),
    dangerBg = Color(0xFF431D1D), dangerFg = Color(0xFFF2A3A3),
    infoBg = Color(0xFF172B47), infoFg = Color(0xFF9CC1F2),
    neutralBg = Color(0xFF2A2C31), neutralFg = Color(0xFFC9CCD2),
    sidebar = Color(0xFF17181B), canvas = Color(0xFF1C1D21),
)

val LocalStatusColors = staticCompositionLocalOf { LightStatus }

private val Accent = Color(0xFF2F6FDB)

private val LightScheme: ColorScheme = lightColorScheme(
    primary = Color(0xFF1F2126),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFE5EEFB),
    onPrimaryContainer = Color(0xFF1D4F91),
    secondary = Accent,
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFE5EEFB),
    onSecondaryContainer = Color(0xFF1D4F91),
    tertiary = Color(0xFF7A4F05),
    background = Color(0xFFFAFAFB),
    onBackground = Color(0xFF1F2126),
    surface = Color.White,
    onSurface = Color(0xFF1F2126),
    surfaceVariant = Color(0xFFF1F2F4),
    onSurfaceVariant = Color(0xFF5B606A),
    outline = Color(0xFFD5D8DD),
    outlineVariant = Color(0xFFE6E8EB),
    error = Color(0xFFB42318),
    errorContainer = Color(0xFFFCE6E6),
    onErrorContainer = Color(0xFF9B2323),
)

private val DarkScheme: ColorScheme = darkColorScheme(
    primary = Color(0xFFECEDEF),
    onPrimary = Color(0xFF1A1B1E),
    primaryContainer = Color(0xFF172B47),
    onPrimaryContainer = Color(0xFF9CC1F2),
    secondary = Color(0xFF7DA9EE),
    onSecondary = Color(0xFF0E1A2D),
    secondaryContainer = Color(0xFF172B47),
    onSecondaryContainer = Color(0xFF9CC1F2),
    tertiary = Color(0xFFF3C978),
    background = Color(0xFF1C1D21),
    onBackground = Color(0xFFECEDEF),
    surface = Color(0xFF232429),
    onSurface = Color(0xFFECEDEF),
    surfaceVariant = Color(0xFF2A2C31),
    onSurfaceVariant = Color(0xFFA9AEB7),
    outline = Color(0xFF3A3D44),
    outlineVariant = Color(0xFF2F3137),
    error = Color(0xFFF2A3A3),
    errorContainer = Color(0xFF431D1D),
    onErrorContainer = Color(0xFFF2A3A3),
)

private val AppTypography = Typography(
    headlineSmall = TextStyle(fontSize = 22.sp, fontWeight = FontWeight.SemiBold, lineHeight = 28.sp),
    titleLarge = TextStyle(fontSize = 18.sp, fontWeight = FontWeight.SemiBold, lineHeight = 24.sp),
    titleMedium = TextStyle(fontSize = 15.sp, fontWeight = FontWeight.SemiBold, lineHeight = 22.sp),
    titleSmall = TextStyle(fontSize = 13.sp, fontWeight = FontWeight.SemiBold, lineHeight = 18.sp),
    bodyLarge = TextStyle(fontSize = 14.sp, lineHeight = 21.sp),
    bodyMedium = TextStyle(fontSize = 13.sp, lineHeight = 19.sp),
    bodySmall = TextStyle(fontSize = 12.sp, lineHeight = 17.sp),
    labelLarge = TextStyle(fontSize = 13.sp, fontWeight = FontWeight.Medium, lineHeight = 18.sp),
    labelMedium = TextStyle(fontSize = 12.sp, fontWeight = FontWeight.Medium, lineHeight = 16.sp),
    labelSmall = TextStyle(fontSize = 11.sp, fontWeight = FontWeight.Medium, lineHeight = 14.sp),
)

private val AppShapes = Shapes(
    extraSmall = RoundedCornerShape(4.dp),
    small = RoundedCornerShape(6.dp),
    medium = RoundedCornerShape(8.dp),
    large = RoundedCornerShape(12.dp),
    extraLarge = RoundedCornerShape(16.dp),
)

@Composable
fun AppTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    androidx.compose.runtime.CompositionLocalProvider(LocalStatusColors provides if (dark) DarkStatus else LightStatus) {
        MaterialTheme(
            colorScheme = if (dark) DarkScheme else LightScheme,
            typography = AppTypography,
            shapes = AppShapes,
        ) {
            // Every page draws on the theme's background, so text takes the matching colour in light and dark mode.
            androidx.compose.material3.Surface(color = MaterialTheme.colorScheme.background, content = content)
        }
    }
}

/** What a badge or banner means; each always has the same colour. */
enum class Tone { NEUTRAL, INFO, SUCCESS, WARNING, DANGER }
