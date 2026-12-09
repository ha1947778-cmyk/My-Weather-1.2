package com.example.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable

private val DarkColorScheme = darkColorScheme(
    primary = SkyCyan,
    onPrimary = ObsidianBg,
    secondary = AmberGlow,
    onSecondary = ObsidianBg,
    tertiary = EmeraldLive,
    background = ObsidianBg,
    onBackground = CrispWhite,
    surface = DeepGlassSurface,
    onSurface = CrispWhite,
    surfaceVariant = ElevatedSlate,
    onSurfaceVariant = SoftSlateText,
    outline = SubtleBorder
)

@Composable
fun MyApplicationTheme(
    content: @Composable () -> Unit
) {
    MaterialTheme(
        colorScheme = DarkColorScheme,
        typography = Typography,
        content = content
    )
}
