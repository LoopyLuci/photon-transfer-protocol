package com.protonp.ot.ui.components

import androidx.compose.foundation.layout.RowScope
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.protonp.ot.ui.theme.ProtonpColors

/**
 * PROTONP top app bar.
 *
 * App bars are passed to `Scaffold`, which has specific parameters to
 * receive them. The bar is transparent so the camera preview on
 * the scanning screens extends underneath it, and it handles its own
 * status-bar inset via [TopAppBarDefaults.topAppBarColors].
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ProtonpTopBar(
    title: String,
    onBack: (() -> Unit)? = null,
    actions: @Composable RowScope.() -> Unit = {},
    modifier: Modifier = Modifier,
) {
    TopAppBar(
        modifier = modifier,
        title = {
            Text(
                text = title,
                style = MaterialTheme.typography.titleLarge,
                color = ProtonpColors.TextPrimary,
            )
        },
        navigationIcon = {
            if (onBack != null) {
                IconButton(onClick = onBack) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = "Back",
                        tint = ProtonpColors.TextPrimary,
                    )
                }
            }
        },
        actions = actions,
        colors = TopAppBarDefaults.topAppBarColors(
            containerColor = ProtonpColors.Background.copy(alpha = 0.72f),
            scrolledContainerColor = ProtonpColors.Background.copy(alpha = 0.92f),
            navigationIconContentColor = ProtonpColors.TextPrimary,
            actionIconContentColor = ProtonpColors.TextPrimary,
        ),
    )
}
