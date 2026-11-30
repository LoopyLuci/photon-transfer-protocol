package com.photonp.ot.ui.screens.home

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.ViewInAr
import androidx.compose.material.icons.outlined.ViewQuilt
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.photonp.ot.data.model.TransferMode
import com.photonp.ot.ui.components.PhotonpPrimaryButton
import com.photonp.ot.ui.components.PhotonpSecondaryButton
import com.photonp.ot.ui.components.PhotonpTopBar
import com.photonp.ot.ui.components.formatBytes
import com.photonp.ot.ui.theme.PhotonpColors

/**
 * Home screen.
 *
 * The screen is a single vertically scrolling column: header, the primary
 * scan action, a statistics card, and a recent‑transfers list. It
 * collects [HomeViewModel.uiState] with `collectAsStateWithLifecycle()`
 * so that a backgrounded home screen does not keep the preference flows
 * hot.
 */
@Composable
fun HomeScreen(
    onScan: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenResult: (String) -> Unit,
    viewModel: HomeViewModel = hiltViewModel(),
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()

    Scaffold(
        containerColor = PhotonpColors.Background,
        topBar = {
            PhotonpTopBar(
                title = "PHOTONP",
                actions = {
                    IconButton(onClick = onOpenSettings) {
                        Icon(
                            imageVector = Icons.Default.Settings,
                            contentDescription = "Settings",
                            tint = PhotonpColors.TextPrimary,
                        )
                    }
                },
            )
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 20.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            item {
                Spacer(Modifier.height(4.dp))
                Text(
                    text = "Optical data transport",
                    style = MaterialTheme.typography.bodyLarge,
                    color = PhotonpColors.TextSecondary,
                )
            }

            item {
                ModelStatusCard(
                    ready = uiState.contentState.mlModelsReady,
                    missingModels = uiState.contentState.missingModels,
                )
            }

            item {
                PhotonpPrimaryButton(
                    title = "Scan",
                    subtitle = "Printed, still, live or rotating codes · read automatically · optional motor",
                    icon = Icons.Outlined.Description,
                    onClick = onScan,
                )
            }

            item {
                StatsCard(
                    sessions = uiState.contentState.totalSessionsCompleted,
                    bytes = uiState.contentState.totalBytesTransferred,
                    lastReadEpochMs = uiState.contentState.lastReadEpochMs,
                )
            }

            if (uiState.contentState.recentResults.isNotEmpty()) {
                item {
                    Text(
                        text = "Recent transfers",
                        style = MaterialTheme.typography.titleLarge,
                        color = PhotonpColors.TextPrimary,
                    )
                }
                items(
                    items = uiState.contentState.recentResults,
                    key = { it.sessionId },
                ) { recent ->
                    RecentTransferRow(recent = recent, onClick = { onOpenResult(recent.sessionId) })
                }
            }

            item {
                Spacer(Modifier.height(24.dp))
                Text(
                    text = "PHOTONP format v1 · native core · all processing on device",
                    style = MaterialTheme.typography.labelSmall,
                    color = PhotonpColors.TextDisabled,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(16.dp))
            }
        }
    }
}

@Composable
private fun ModelStatusCard(
    ready: Boolean,
    missingModels: List<String>,
) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = if (ready) PhotonpColors.Surface else PhotonpColors.SurfaceElevated,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (ready) {
                Box(
                    modifier = Modifier
                        .size(10.dp)
                        .clip(CircleShape)
                        .background(PhotonpColors.Success),
                )
                Text(
                    text = "AI models loaded",
                    style = MaterialTheme.typography.bodyMedium,
                    color = PhotonpColors.TextPrimary,
                )
            } else {
                Icon(
                    imageVector = Icons.Default.Warning,
                    contentDescription = null,
                    tint = PhotonpColors.Warning,
                )
                Column {
                    Text(
                        text = "Some AI models are missing",
                        style = MaterialTheme.typography.bodyMedium,
                        color = PhotonpColors.TextPrimary,
                    )
                    Text(
                        text = missingModels.joinToString(", ").ifBlank { "unknown" },
                        style = MaterialTheme.typography.labelSmall,
                        color = PhotonpColors.TextSecondary,
                    )
                }
            }
        }
    }
}

@Composable
private fun StatsCard(
    sessions: Int,
    bytes: Long,
    lastReadEpochMs: Long?,
) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = PhotonpColors.Surface,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(20.dp),
            horizontalArrangement = Arrangement.spacedBy(28.dp),
        ) {
            StatColumn(label = "Sessions", value = sessions.toString())
            StatColumn(label = "Transferred", value = formatBytes(bytes))
            StatColumn(label = "Last read", value = lastReadLabel(lastReadEpochMs))
        }
    }
}

@Composable
private fun StatColumn(label: String, value: String) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = PhotonpColors.TextSecondary,
        )
        Text(
            text = value,
            style = MaterialTheme.typography.titleLarge,
            color = PhotonpColors.Cyan,
        )
    }
}

@Composable
private fun RecentTransferRow(
    recent: RecentTransfer,
    onClick: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = PhotonpColors.Surface,
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Icon(
                imageVector = when (recent.mode) {
                    TransferMode.KINETIC -> Icons.Outlined.ViewInAr
                    TransferMode.STATIC, TransferMode.FALLBACK -> Icons.Outlined.ViewQuilt
                },
                contentDescription = null,
                tint = PhotonpColors.Violet,
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = recent.fileName,
                    style = MaterialTheme.typography.bodyMedium,
                    color = PhotonpColors.TextPrimary,
                )
                Text(
                    text = "${formatBytes(recent.sizeBytes)} · ${recent.mode.displayName}",
                    style = MaterialTheme.typography.labelSmall,
                    color = PhotonpColors.TextSecondary,
                )
            }
            Icon(
                imageVector = Icons.Default.Info,
                contentDescription = null,
                tint = PhotonpColors.TextDisabled,
            )
        }
    }
}
