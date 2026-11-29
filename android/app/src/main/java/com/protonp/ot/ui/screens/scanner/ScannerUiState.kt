package com.protonp.ot.ui.screens.scanner

import com.protonp.ot.data.model.TransferProgress
import com.protonp.ot.motor.DiscoveredMotor
import com.protonp.ot.motor.MotorConnectionState
import com.protonp.ot.session.SessionResult
import com.protonp.ot.session.SessionState

/**
 * Scanner screen state: the camera and session, plus the optional motor
 * panel. The scan's own counts and signal come from [SessionState.Running].
 */
data class ScannerUiState(
    val cameraReady: Boolean = false,
    val sessionState: SessionState = SessionState.Idle,
    val progress: TransferProgress? = null,
    val terminalResult: SessionResult? = null,
    val errorMessage: String? = null,
    val showCancelConfirmation: Boolean = false,
    val torchEnabled: Boolean = false,
    val zoomRatio: Float = 1f,
    val motorState: MotorConnectionState = MotorConnectionState.Idle,
    val availableMotors: List<DiscoveredMotor> = emptyList(),
    val isScanningForMotors: Boolean = false,
    val showMotorPicker: Boolean = false,
)
