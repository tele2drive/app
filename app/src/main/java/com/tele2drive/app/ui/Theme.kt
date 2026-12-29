package com.tele2drive.app.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

// Only these two brand colors (plus their own shades); no wallpaper-based dynamic color.
private val Blue = Color(0xFF229ED9)
private val Sky = Color(0xFF5EC8F8)

private val DarkScheme = darkColorScheme(
    primary = Sky,
    onPrimary = Color(0xFF00212F),
    primaryContainer = Blue,
    onPrimaryContainer = Color.White,
    secondary = Blue,
    onSecondary = Color.White,
    secondaryContainer = Color(0xFF0E3A4D),
    onSecondaryContainer = Sky,
    background = Color(0xFF071820),
    onBackground = Color(0xFFE8F7FD),
    surface = Color(0xFF0C2530),
    onSurface = Color(0xFFE8F7FD),
    surfaceVariant = Color(0xFF12333F),
    onSurfaceVariant = Sky,
    outline = Blue,
)

private val LightScheme = lightColorScheme(
    primary = Blue,
    onPrimary = Color.White,
    primaryContainer = Sky,
    onPrimaryContainer = Color(0xFF00212F),
    secondary = Sky,
    onSecondary = Color(0xFF00212F),
    secondaryContainer = Color(0xFFD6F1FD),
    onSecondaryContainer = Color(0xFF00344A),
    background = Color(0xFFF3FBFE),
    onBackground = Color(0xFF071820),
    surface = Color.White,
    onSurface = Color(0xFF071820),
    surfaceVariant = Color(0xFFE2F4FB),
    onSurfaceVariant = Blue,
    outline = Blue,
)

@Composable
fun T2DTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = if (isSystemInDarkTheme()) DarkScheme else LightScheme, content = content)
}
