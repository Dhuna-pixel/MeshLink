package com.meshlink.app.ui.theme

import android.app.Activity
import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat

internal val DarkColorScheme = darkColorScheme(
    primary = Color(0xFF4BE3D4), onPrimary = Color(0xFF00201D),
    primaryContainer = Color(0xFF10383B), onPrimaryContainer = Color(0xFFC8FAF3),
    secondary = Color(0xFF5CE6A8), onSecondary = Color(0xFF002112),
    secondaryContainer = Color(0xFF133B2B), onSecondaryContainer = Color(0xFFC4F7DC),
    tertiary = Color(0xFFBBA8FF), onTertiary = Color(0xFF1D0E52),
    tertiaryContainer = Color(0xFF2B224D), onTertiaryContainer = Color(0xFFECE6FF),
    background = Color(0xFF070B12), onBackground = Color(0xFFEEF4FA),
    surface = Color(0xFF0E1520), onSurface = Color(0xFFEEF4FA),
    outlineVariant = Color(0xFF243449), surfaceTint = Color(0xFF4BE3D4),
    surfaceVariant = Color(0xFF162131), onSurfaceVariant = Color(0xFFB2C3D8),
    outline = Color(0xFF6E849E), error = Color(0xFFFFB4AB), onError = Color(0xFF690005)
)
internal val LightColorScheme = lightColorScheme(
    primary = Color(0xFF006866), onPrimary = Color.White,
    primaryContainer = Color(0xFFB6F1EA), onPrimaryContainer = Color(0xFF00201F),
    secondary = Color(0xFF146A46), onSecondary = Color.White,
    secondaryContainer = Color(0xFFB9F2D3), onSecondaryContainer = Color(0xFF002111),
    tertiary = Color(0xFF53428A), onTertiary = Color.White,
    tertiaryContainer = Color(0xFFE7DEFF), onTertiaryContainer = Color(0xFF19034E),
    background = Color(0xFFF2F6FC), onBackground = Color(0xFF101A26),
    surface = Color(0xFFFFFFFF), onSurface = Color(0xFF101A26),
    outlineVariant = Color(0xFFC9D6E5), surfaceTint = Color(0xFF006866),
    surfaceVariant = Color(0xFFE3ECF6), onSurfaceVariant = Color(0xFF3E4E61),
    outline = Color(0xFF6D7E92), error = Color(0xFFB3261E), onError = Color.White
)

@Composable
fun MeshLinkTheme(darkTheme: Boolean = isSystemInDarkTheme(), content: @Composable () -> Unit) {
    val colors = if (darkTheme) DarkColorScheme else LightColorScheme
    val view = LocalView.current
    if (!view.isInEditMode) SideEffect {
        (view.context as? Activity)?.window?.let { window ->
            window.statusBarColor = colors.background.toArgb()
            window.navigationBarColor = colors.background.toArgb()
            WindowCompat.getInsetsController(window,view).apply {
                isAppearanceLightStatusBars = !darkTheme
                // Dark navigation icons are supported starting at API 26.
                isAppearanceLightNavigationBars = !darkTheme
            }
            if (Build.VERSION.SDK_INT < 26 && !darkTheme) window.navigationBarColor = DarkColorScheme.background.toArgb()
        }
    }
    MaterialTheme(colorScheme = colors, typography = Typography, shapes = MeshShapes, content = content)
}
