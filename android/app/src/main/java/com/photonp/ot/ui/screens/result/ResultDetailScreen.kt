package com.photonp.ot.ui.screens.result

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.photonp.ot.data.model.TransferMode
import com.photonp.ot.data.model.TransferResult
import com.photonp.ot.transfer.CompletedTransfers
import com.photonp.ot.ui.components.PhotonpTopBar
import com.photonp.ot.ui.components.formatBytes
import com.photonp.ot.ui.components.formatEta
import com.photonp.ot.ui.theme.PhotonpColors
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject

/**
 * Result detail screen, for a transfer completed in this app run.
 *
 * The result comes from [CompletedTransfers], by the id the scanner passes on. Results are not
 * kept across app launches yet, so an id from an earlier launch shows a note instead.
 * The screen is read-only: the delivering Intent handles "open", and "back" leaves.
 */
@Composable
fun ResultDetailScreen(
    sessionResultId: String,
    onBack: () -> Unit,
    viewModel: ResultDetailViewModel = hiltViewModel(),
) {
    LaunchedEffect(sessionResultId) { viewModel.load(sessionResultId) }
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()

    Scaffold(
        containerColor = PhotonpColors.Background,
        topBar = { PhotonpTopBar(title = "Transfer result", onBack = onBack) },
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 20.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            val result = uiState
            if (result == null) {
                item {
                    Text(
                        text = "This result is no longer available. Results are kept only " +
                            "until the app is closed.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = PhotonpColors.TextSecondary,
                    )
                }
                return@LazyColumn
            }

            item {
                Surface(
                    shape = RoundedCornerShape(20.dp),
                    color = PhotonpColors.Surface,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(20.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text(
                            text = result.fileName,
                            style = MaterialTheme.typography.headlineMedium,
                            color = PhotonpColors.TextPrimary,
                        )
                        Text(
                            text = result.mimeType,
                            style = MaterialTheme.typography.labelSmall,
                            color = PhotonpColors.TextSecondary,
                        )
                        HorizontalDivider(color = PhotonpColors.Outline)
                        DetailRow("Size", formatBytes(result.sizeBytes))
                        DetailRow("Mode", result.mode.displayName)
                        DetailRow("Duration", formatEta(result.elapsedMillis))
                        DetailRow("Frames consumed", result.framesConsumed.toString())
                        DetailRow("SHA-256", result.sha256Short)
                    }
                }
            }

            item {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = if (result.verified) {
                        PhotonpColors.Success.copy(alpha = 0.12f)
                    } else {
                        PhotonpColors.Error.copy(alpha = 0.12f)
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = if (result.verified) {
                            "✓ SHA-256 verified — the file is intact."
                        } else {
                            "Integrity check did not match. The file was discarded."
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (result.verified) PhotonpColors.Success else PhotonpColors.Error,
                        modifier = Modifier.padding(16.dp),
                    )
                }
            }

            item {
                Text(
                    text = "The file is available through the system share sheet. " +
                        "For APK payloads, the installer was opened automatically.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = PhotonpColors.TextSecondary,
                )
            }
        }
    }
}

@Composable
private fun DetailRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(text = label, style = MaterialTheme.typography.bodyMedium, color = PhotonpColors.TextSecondary)
        Text(text = value, style = MaterialTheme.typography.bodySmall, color = PhotonpColors.TextPrimary)
    }
}

@HiltViewModel
class ResultDetailViewModel @Inject constructor(
    private val completedTransfers: CompletedTransfers,
) : ViewModel() {

    private val _uiState = MutableStateFlow<ResultDetailUiState?>(null)

    /** Null when no completed transfer has the id the screen was opened with. */
    val uiState: StateFlow<ResultDetailUiState?> = _uiState.asStateFlow()

    fun load(id: String) {
        _uiState.value = completedTransfers.get(id)?.toUiState()
    }

    /** A success exists only once the decoder's packet digests and the stored file agree. */
    private fun TransferResult.Success.toUiState() = ResultDetailUiState(
        fileName = metadata.fileName,
        mimeType = metadata.mimeType,
        sizeBytes = totalBytesReceived,
        mode = mode,
        elapsedMillis = elapsedMillis,
        framesConsumed = framesConsumed,
        sha256Short = metadata.sha256Hex.take(16) + "…",
        verified = true,
    )
}

data class ResultDetailUiState(
    val fileName: String,
    val mimeType: String,
    val sizeBytes: Long,
    val mode: TransferMode,
    val elapsedMillis: Long,
    val framesConsumed: Long,
    val sha256Short: String,
    val verified: Boolean,
)
