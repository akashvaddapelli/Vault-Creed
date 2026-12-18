package com.example.ui.theme

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext

private val LightColorScheme = lightColorScheme(
    primary = LightSaffron,
    onPrimary = CharcoalText,
    primaryContainer = SoftYellowHighlight,
    onPrimaryContainer = CharcoalText,
    secondary = GoldSecurity,
    onSecondary = CharcoalText,
    secondaryContainer = CreamSurface,
    onSecondaryContainer = CharcoalText,
    background = LuxuryWhite,
    onBackground = CharcoalText,
    surface = CreamSurface,
    onSurface = CharcoalText,
    surfaceVariant = CreamSurface,
    onSurfaceVariant = WarmGreyText,
    outline = SoftDivider,
    error = BrickRedError,
    onError = LuxuryWhite
)

private val DarkColorScheme = darkColorScheme(
    primary = LightSaffron,
    onPrimary = WarmCharcoalBg,
    primaryContainer = DarkCreamCard,
    onPrimaryContainer = SoftYellowHighlight,
    secondary = GoldSecurity,
    onSecondary = WarmCharcoalBg,
    secondaryContainer = DarkCreamCard,
    onSecondaryContainer = DarkText,
    background = WarmCharcoalBg,
    onBackground = DarkText,
    surface = DarkCreamCard,
    onSurface = DarkText,
    surfaceVariant = DarkCreamCard,
    onSurfaceVariant = DarkWarmGrey,
    outline = DarkDivider,
    error = BrickRedError,
    onError = WarmCharcoalBg
)

@Composable
fun AndroidHelperTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    dynamicColor: Boolean = false,
    content: @Composable () -> Unit
) {
    val colorScheme = when {
        dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
            val context = LocalContext.current
            if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        }
        darkTheme -> DarkColorScheme
        else -> LightColorScheme
    }

    MaterialTheme(
        colorScheme = colorScheme,
        typography = Typography,
        shapes = VaultShapes,
        content = content
    )
}
