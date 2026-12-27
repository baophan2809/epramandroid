package com.baophan.epram.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

object Palette {
    val Bg = Color(0xFF0C0F14)
    val Card = Color(0xFF151A22)
    val CardHi = Color(0xFF1C232E)
    val Line = Color(0xFF242C39)
    val Text = Color(0xFFE9EEF5)
    val Muted = Color(0xFF8C98AA)
    val Accent = Color(0xFFFF8A3D)
    val OnAccent = Color(0xFF1B0E04)
    val Danger = Color(0xFFFF5D62)
    val Good = Color(0xFF3DDC97)
    val Other = Color(0xFF4A566A)
    val Track = Color(0xFF222A36)
}

private val Scheme = darkColorScheme(
    primary = Palette.Accent,
    onPrimary = Palette.OnAccent,
    secondary = Palette.Good,
    background = Palette.Bg,
    onBackground = Palette.Text,
    surface = Palette.Card,
    onSurface = Palette.Text,
    surfaceVariant = Palette.CardHi,
    onSurfaceVariant = Palette.Muted,
    outline = Palette.Line,
    error = Palette.Danger,
)

@Composable
fun EpRamTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = Scheme, content = content)
}
