package com.protonp.ot.ui.theme

import android.app.Activity
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat

private val ProtonpDarkColorScheme = darkColorScheme(
    primary = ProtonpColors.Cyan,
    onPrimary = ProtonpColors.Background,
    primaryContainer = ProtonpColors.SurfaceElevated,
    onPrimaryContainer = ProtonpColors.TextPrimary,
    secondary = ProtonpColors.Violet,
    onSecondary = ProtonpColors.Background,
    tertiary = ProtonpColors.Amber,
    onTertiary = ProtonpColors.Background,
    background = ProtonpColors.Background,
    onBackground = ProtonpColors.TextPrimary,
    surface = ProtonpColors.Surface,
    onSurface = ProtonpColors.TextPrimary,
    surfaceVariant = ProtonpColors.SurfaceElevated,
    onSurfaceVariant = ProtonpColors.TextSecondary,
    outline = ProtonpColors.Outline,
    error = ProtonpColors.Error,
    onError = ProtonpColors.Background,
)

/**
 * PROTONP theme.
 *
 * The app is dark-only by design. A light variant would invert the
 * contrast relationship between the camera preview and the overlay, making
 * the scan-line and detection boxes hard to read. [isSystemInDarkTheme]
 * is therefore deliberately ignored.
 */
@Composable
fun ProtonpTheme(
    content: @Composable () -> Unit,
) {
    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val window = (view.context as Activity).window
            window.statusBarColor = ProtonpColors.Background.toArgb()
            window.navigationBarColor = ProtonpColors.Background.toArgb()
            WindowCompat.getInsetsController(window, view).apply {
                isAppearanceLightStatusBars = false
                isAppearanceLightNavigationBars = false
            }
        }
    }

    MaterialTheme(
        colorScheme = ProtonpDarkColorScheme,
        typography = ProtonpTypography,
        content = content,
    )
}
