// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

object Ink {
    val Good = Color(0xFF2E9E5B)
    val Warn = Color(0xFFD98E04)
    val Bad = Color(0xFFD64545)
    val Tx = Color(0xFFD64545)
}

private val Light = lightColorScheme(
    primary = Color(0xFF00626B), onPrimary = Color.White, primaryContainer = Color(0xFFB8EEF3), onPrimaryContainer = Color(0xFF001F23),
    secondary = Color(0xFF8A5100), onSecondary = Color.White, secondaryContainer = Color(0xFFFFDDB8), onSecondaryContainer = Color(0xFF2C1700),
    background = Color(0xFFF7FAFA), surface = Color(0xFFF7FAFA), surfaceVariant = Color(0xFFDAE4E5), onSurface = Color(0xFF171D1E), onSurfaceVariant = Color(0xFF3F4849),
    error = Color(0xFFBA1A1A), outline = Color(0xFF6F797A),
)
private val Dark = darkColorScheme(
    primary = Color(0xFF4FD8E4), onPrimary = Color(0xFF00363B), primaryContainer = Color(0xFF004F56), onPrimaryContainer = Color(0xFFB8EEF3),
    secondary = Color(0xFFFFB866), onSecondary = Color(0xFF492900), secondaryContainer = Color(0xFF693C00), onSecondaryContainer = Color(0xFFFFDDB8),
    background = Color(0xFF0F1415), surface = Color(0xFF0F1415), surfaceVariant = Color(0xFF3F4849), onSurface = Color(0xFFDEE3E4), onSurfaceVariant = Color(0xFFBEC8C9),
    error = Color(0xFFFFB4AB), outline = Color(0xFF899393),
)

@Composable
fun LodestoneTheme(dark: Boolean = isSystemInDarkTheme(), content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = if (dark) Dark else Light, content = content)
}
