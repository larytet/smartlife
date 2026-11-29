package com.smartlife.relay.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color

/**
 * Colors from theme/tokens.json (Smart Life 7.13.3). A unit test parses that file and fails if any value here
 * drifts from it, so the JSON stays the single source of truth.
 *
 * tokens.json has no dark-mode text colors; [dark] derives them (white text, the light "hint" gray for secondary).
 */
data class Palette(
    val primary: Long,
    val primaryPressed: Long,
    val onPrimary: Long,
    val background: Long,
    val surface: Long,
    val textPrimary: Long,
    val textSecondary: Long,
    val textHint: Long,
    val disabled: Long,
    val danger: Long,
    val warning: Long,
)

object Tokens {
    val light = Palette(
        primary = 0xFF1F7EFF, primaryPressed = 0xFF368BFF, onPrimary = 0xFFFFFFFF,
        background = 0xFFF6F7FB, surface = 0xFFFFFFFF,
        textPrimary = 0xFF22242C, textSecondary = 0xFF81828B, textHint = 0xFFA2A3AA,
        disabled = 0xFFDDDDDD, danger = 0xFFFF3311, warning = 0xFFFF5800,
    )
    val dark = Palette(
        primary = 0xFF1F7EFF, primaryPressed = 0xFF368BFF, onPrimary = 0xFFFFFFFF,
        background = 0xFF000000, surface = 0xFF1A1A1A,
        textPrimary = 0xFFFFFFFF, textSecondary = 0xFFA2A3AA, textHint = 0xFF81828B,
        disabled = 0xFF3A3A3A, danger = 0xFFFF3311, warning = 0xFFFF5800,
    )
}

private fun c(v: Long) = Color(v)

fun Palette.toLightScheme(): ColorScheme = lightColorScheme(
    primary = c(primary), onPrimary = c(onPrimary), primaryContainer = c(primaryPressed),
    background = c(background), onBackground = c(textPrimary),
    surface = c(surface), onSurface = c(textPrimary), onSurfaceVariant = c(textSecondary),
    surfaceVariant = c(background), outline = c(disabled), outlineVariant = c(disabled),
    error = c(danger), tertiary = c(warning),
)

fun Palette.toDarkScheme(): ColorScheme = darkColorScheme(
    primary = c(primary), onPrimary = c(onPrimary), primaryContainer = c(primaryPressed),
    background = c(background), onBackground = c(textPrimary),
    surface = c(surface), onSurface = c(textPrimary), onSurfaceVariant = c(textSecondary),
    surfaceVariant = c(surface), outline = c(disabled), outlineVariant = c(disabled),
    error = c(danger), tertiary = c(warning),
)
