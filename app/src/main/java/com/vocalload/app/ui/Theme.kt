package com.vocalload.app.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val VocalloadColors = darkColorScheme(
    primary = Color(0xFFE9A23B),
    onPrimary = Color(0xFF0E1420),
    background = Color(0xFF0E1420),
    onBackground = Color(0xFFF2F1EE),
    surface = Color(0xFF16202F),
    onSurface = Color(0xFFF2F1EE),
    error = Color(0xFFFF8B80),
)

@Composable
fun VocalloadTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = VocalloadColors,
        content = content,
    )
}
