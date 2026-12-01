package com.photonp.ot.ui.screens.home

import com.photonp.ot.data.model.TransferMode
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Home screen state.
 *
 * [startupState] is separate from [contentState] because the splash screen
 * is held on startup readiness while the rest of the screen can render
 * independently once the activity is visible.
 */
data class HomeUiState(
    val startupState: StartupState = StartupState.Initialising,
    val contentState: HomeContentState = HomeContentState(),
)

sealed class StartupState {
    data object Initialising : StartupState()
    data object Ready : StartupState()
    data class Failed(val message: String) : StartupState()
}

data class HomeContentState(
    val totalSessionsCompleted: Int = 0,
    val totalBytesTransferred: Long = 0L,
    val preferredMode: TransferMode = TransferMode.KINETIC,
    val recentResults: List<RecentTransfer> = emptyList(),
    val mlModelsReady: Boolean = false,
    val missingModels: List<String> = emptyList(),
    /** Epoch milliseconds of the latest tile read this run, or null if none yet. */
    val lastReadEpochMs: Long? = null,
)

data class RecentTransfer(
    val sessionId: String,
    val fileName: String,
    val sizeBytes: Long,
    val completedAtEpochMs: Long,
    val mode: TransferMode,
)

/**
 * Label for the "Last read" statistic: the local clock time (HH:mm) of the
 * latest tile read, or "Never" when no tile has been read this run.
 */
// java.text rather than java.time: java.time needs API 26, and the app supports API 22.
fun lastReadLabel(epochMs: Long?, zone: TimeZone = TimeZone.getDefault()): String =
    if (epochMs == null) {
        "Never"
    } else {
        SimpleDateFormat("HH:mm", Locale.ROOT).apply { timeZone = zone }.format(Date(epochMs))
    }
