package com.pocketnode.server.ui

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color

/** Brand colors from branding/README.md. The darker green on a light background so that text stays legible. */
private val Green = Color(0xFF2BD67B)
private val GreenOnLight = Color(0xFF0B8A4E)
private val Ink = Color(0xFF0F1F1A)
private val Amber = Color(0xFFFFB020)

fun pocketNodeColors(dark: Boolean): ColorScheme =
    if (dark) {
        darkColorScheme(primary = Green, onPrimary = Ink, secondary = Amber, onSecondary = Ink)
    } else {
        lightColorScheme(primary = GreenOnLight, onPrimary = Color.White, secondary = Amber, onSecondary = Ink)
    }
