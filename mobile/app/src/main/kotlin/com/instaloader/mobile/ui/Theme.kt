package com.instaloader.mobile.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val IgPurple = Color(0xFF8134AF)
private val IgPink = Color(0xFFE1306C)
private val IgOrange = Color(0xFFFD1D1D)
private val SurfaceDark = Color(0xFF0F0F10)
private val OnSurfaceDark = Color(0xFFE7E7EA)

private val LightColors = lightColorScheme(
    primary = IgPurple,
    secondary = IgPink,
    tertiary = IgOrange,
)
private val DarkColors = darkColorScheme(
    primary = IgPurple,
    secondary = IgPink,
    tertiary = IgOrange,
    background = SurfaceDark,
    surface = SurfaceDark,
    onBackground = OnSurfaceDark,
    onSurface = OnSurfaceDark,
)

@Composable
fun InstaScrapeTheme(content: @Composable () -> Unit) {
    val scheme = if (isSystemInDarkTheme()) DarkColors else LightColors
    MaterialTheme(colorScheme = scheme, content = content)
}

sealed class AppRoute(val path: String) {
    data object Home : AppRoute("home")
    data object Setup : AppRoute("setup")
    data object Login : AppRoute("login")
    data object Progress : AppRoute("progress")
    data object Gallery : AppRoute("gallery")
}
