package com.photonp.ot.ui.theme

import android.app.Activity
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat

private val PhotonpDarkColorScheme = darkColorScheme(
    primary = PhotonpColors.Cyan,
    onPrimary = PhotonpColors.Background,
    primaryContainer = PhotonpColors.SurfaceElevated,
    onPrimaryContainer = PhotonpColors.TextPrimary,
    secondary = PhotonpColors.Violet,
    onSecondary = PhotonpColors.Background,
    tertiary = PhotonpColors.Amber,
    onTertiary = PhotonpColors.Background,
    background = PhotonpColors.Background,
    onBackground = PhotonpColors.TextPrimary,
    surface = PhotonpColors.Surface,
    onSurface = PhotonpColors.TextPrimary,
    surfaceVariant = PhotonpColors.SurfaceElevated,
    onSurfaceVariant = PhotonpColors.TextSecondary,
    outline = PhotonpColors.Outline,
    error = PhotonpColors.Error,
    onError = PhotonpColors.Background,
)

/**
 * PHOTONP theme.
 *
 * The app is dark-only by design. A light variant would invert the
 * contrast relationship between the camera preview and the overlay, making
 * the scan-line and detection boxes hard to read. [isSystemInDarkTheme]
 * is therefore deliberately ignored.
 */
@Composable
fun PhotonpTheme(
    content: @Composable () -> Unit,
) {
    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val window = (view.context as Activity).window
            window.statusBarColor = PhotonpColors.Background.toArgb()
            window.navigationBarColor = PhotonpColors.Background.toArgb()
            WindowCompat.getInsetsController(window, view).apply {
                isAppearanceLightStatusBars = false
                isAppearanceLightNavigationBars = false
            }
        }
    }

    MaterialTheme(
        colorScheme = PhotonpDarkColorScheme,
        typography = PhotonpTypography,
        content = content,
    )
}
