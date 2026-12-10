package dev.afina.core.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

private val Light = lightColorScheme(
    primary = Color(0xFF2F6B57),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFD5EFE2),
    onPrimaryContainer = Color(0xFF0B2B20),
    secondary = Color(0xFF5D5FEF),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFE2E1FF),
    background = Color(0xFFF7F6F1),
    onBackground = Color(0xFF1B1C19),
    surface = Color(0xFFFFFDF7),
    onSurface = Color(0xFF1B1C19),
    surfaceVariant = Color(0xFFE7E5DC),
    onSurfaceVariant = Color(0xFF47483F),
    error = Color(0xFFBA1A1A),
)

private val Dark = darkColorScheme(
    primary = Color(0xFF9CD5BC),
    onPrimary = Color(0xFF003829),
    primaryContainer = Color(0xFF16513E),
    onPrimaryContainer = Color(0xFFD5EFE2),
    secondary = Color(0xFFC1C0FF),
    onSecondary = Color(0xFF2B2A6B),
    background = Color(0xFF111411),
    onBackground = Color(0xFFE4E3DC),
    surface = Color(0xFF191C19),
    onSurface = Color(0xFFE4E3DC),
    surfaceVariant = Color(0xFF44483F),
    onSurfaceVariant = Color(0xFFC5C8BC),
    error = Color(0xFFFFB4AB),
)

private val AppTypography = Typography(
    headlineLarge = TextStyle(fontSize = 32.sp, fontWeight = FontWeight.SemiBold),
    headlineMedium = TextStyle(fontSize = 26.sp, fontWeight = FontWeight.SemiBold),
    titleLarge = TextStyle(fontSize = 22.sp, fontWeight = FontWeight.SemiBold),
    titleMedium = TextStyle(fontSize = 18.sp, fontWeight = FontWeight.SemiBold),
    bodyLarge = TextStyle(fontSize = 16.sp),
    bodyMedium = TextStyle(fontSize = 14.sp),
    labelLarge = TextStyle(fontSize = 14.sp, fontWeight = FontWeight.Medium),
)

@Composable
fun CompanionTheme(darkTheme: Boolean = isSystemInDarkTheme(), content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = if (darkTheme) Dark else Light,
        typography = AppTypography,
        content = content,
    )
}
