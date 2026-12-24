package com.paranoik.minimal_wi_fi_over_radio.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color

private val DarkColorScheme = darkColorScheme(
    primary = OrangePrimaryDark,
    onPrimary = Color(0xFF2B1200),
    primaryContainer = OrangeContainerDark,
    onPrimaryContainer = OrangeTertiaryDark,
    secondary = OrangeSecondaryDark,
    tertiary = OrangeTertiaryDark,
    background = BackgroundDark,
    surface = SurfaceDark
)

private val LightColorScheme = lightColorScheme(
    primary = OrangePrimary,
    onPrimary = Color.White,
    primaryContainer = OrangeContainerLight,
    onPrimaryContainer = Color(0xFF3E1500),
    secondary = OrangeSecondary,
    tertiary = OrangeTertiary,
    background = BackgroundLight,
    surface = SurfaceLight
)

@Composable
fun MinimalWiFiOverRadioTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit
) {
    val colorScheme = if (darkTheme) DarkColorScheme else LightColorScheme

    MaterialTheme(
        colorScheme = colorScheme,
        typography = Typography
    ) {
        // Закрашиваем фон на уровне темы: иначе экраны без Scaffold
        // (например, онбординг QR) показывают белый window background из themes.xml
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = colorScheme.background
        ) {
            content()
        }
    }
}
