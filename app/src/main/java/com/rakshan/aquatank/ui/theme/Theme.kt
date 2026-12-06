package com.rakshan.aquatank.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val LightColors = lightColorScheme(
    primary = Color(0xFF0A6CFF),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFD9E6FF),
    onPrimaryContainer = Color(0xFF001B44),
    secondary = Color(0xFF0094A8),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFD4F1F6),
    onSecondaryContainer = Color(0xFF00363F),
    tertiary = Color(0xFF16A34A),
    onTertiary = Color.White,
    background = Color(0xFFF2F6FB),
    onBackground = Color(0xFF0E1726),
    surface = Color(0xFFF2F6FB),
    onSurface = Color(0xFF0E1726),
    surfaceVariant = Color(0xFFE3EAF4),
    onSurfaceVariant = Color(0xFF55627A),
    surfaceTint = Color(0xFF0A6CFF),
    surfaceContainerLowest = Color.White,
    surfaceContainerLow = Color(0xFFF7F9FD),
    surfaceContainer = Color(0xFFFFFFFF),
    surfaceContainerHigh = Color(0xFFFFFFFF),
    surfaceContainerHighest = Color(0xFFFFFFFF),
    outline = Color(0xFFC3CCDA),
    outlineVariant = Color(0xFFDDE3EC),
    error = Color(0xFFE5484D),
    onError = Color.White,
)

private val DarkColors = darkColorScheme(
    primary = Color(0xFF5AA2FF),
    onPrimary = Color(0xFF001B44),
    primaryContainer = Color(0xFF12305E),
    onPrimaryContainer = Color(0xFFD9E6FF),
    secondary = Color(0xFF3FD5E4),
    onSecondary = Color(0xFF00363F),
    secondaryContainer = Color(0xFF173A52),
    onSecondaryContainer = Color(0xFFCDEFFF),
    tertiary = Color(0xFF4ADE80),
    onTertiary = Color(0xFF00391A),
    background = Color(0xFF070C16),
    onBackground = Color(0xFFE6ECF7),
    surface = Color(0xFF070C16),
    onSurface = Color(0xFFE6ECF7),
    surfaceVariant = Color(0xFF1A2540),
    onSurfaceVariant = Color(0xFF93A1BC),
    surfaceTint = Color(0xFF5AA2FF),
    surfaceContainerLowest = Color(0xFF050911),
    surfaceContainerLow = Color(0xFF0B1220),
    surfaceContainer = Color(0xFF0C1322),
    surfaceContainerHigh = Color(0xFF141E33),
    surfaceContainerHighest = Color(0xFF111A2D),
    outline = Color(0xFF2A3654),
    outlineVariant = Color(0xFF1F2A44),
    error = Color(0xFFFF6369),
    onError = Color(0xFF3A0006),
)

@Composable
fun AquaTheme(dark: Boolean, content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = if (dark) DarkColors else LightColors,
        content = content
    )
}
