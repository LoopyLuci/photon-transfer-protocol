package com.photonp.ot.ui.screens.scanner

import androidx.camera.view.PreviewView
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.photonp.ot.capture.CameraController
import com.photonp.ot.core.PhotonpLogger
import com.photonp.ot.data.preferences.PhotonpPreferences
import com.photonp.ot.motor.MotorController
import com.photonp.ot.session.ScanSession
import com.photonp.ot.session.SessionFactory
import com.photonp.ot.session.SessionResult
import com.photonp.ot.transfer.CompletedTransfers
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Scanner ViewModel.
 *
 * Owns the scanner session for the lifetime of the screen, plus the optional
 * motor. The session is created in [bindCamera] because it needs a
 * `LifecycleOwner` and a `PreviewView`, which exist only once the UI is attached.
 *
 * The motor connection is read live from [MotorController], so the panel
 * follows a connect or drop at any point in the scan.
 */
@HiltViewModel
class ScannerViewModel @Inject constructor(
    private val sessionFactory: SessionFactory,
    private val cameraController: CameraController,
    private val motorController: MotorController,
    private val preferences: PhotonpPreferences,
    private val logger: PhotonpLogger,
    private val completedTransfers: CompletedTransfers,
) : ViewModel() {

    private val _uiState = MutableStateFlow(ScannerUiState())

    val uiState: StateFlow<ScannerUiState> = combine(
        _uiState,
        motorController.connectionState,
    ) { state, connection ->
        state.copy(motorState = connection)
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = ScannerUiState(),
    )

    private var session: ScanSession? = null
    private var bound = false

    fun bindCamera(
        lifecycleOwner: LifecycleOwner,
        previewView: PreviewView,
    ) {
        // Set synchronously: the UI calls this on every recomposition, and the
        // session is only assigned once it has been created.
        if (bound) return
        bound = true
        viewModelScope.launch {
            val created = sessionFactory.createScanner()
            session = created

            viewModelScope.launch {
                created.state.collect { state -> _uiState.update { it.copy(sessionState = state) } }
            }
            viewModelScope.launch {
                created.progress.collect { progress -> _uiState.update { it.copy(progress = progress) } }
            }
            viewModelScope.launch {
                cameraController.torchEnabled.collect { enabled -> _uiState.update { it.copy(torchEnabled = enabled) } }
            }
            viewModelScope.launch {
                created.result.collect { result ->
                    // Stored before the screen is told, so the result screen can find it.
                    if (result is SessionResult.Completed) completedTransfers.put(result.transfer)
                    if (result != null) _uiState.update { it.copy(terminalResult = result) }
                }
            }

            created.start(lifecycleOwner, previewView).fold(
                onSuccess = { _uiState.update { it.copy(cameraReady = true) } },
                onFailure = { error, cause ->
                    logger.e(TAG, "Scanner session start failed", cause)
                    _uiState.update { it.copy(errorMessage = error.userMessage) }
                },
            )
        }
    }

    fun onResultConsumed() {
        _uiState.update { it.copy(terminalResult = null) }
    }

    fun dismissError() {
        _uiState.update { it.copy(errorMessage = null) }
    }

    fun requestCancel() {
        _uiState.update { it.copy(showCancelConfirmation = true) }
    }

    fun confirmCancel() {
        _uiState.update { it.copy(showCancelConfirmation = false) }
        viewModelScope.launch { session?.cancel("user") }
    }

    fun dismissCancel() {
        _uiState.update { it.copy(showCancelConfirmation = false) }
    }

    fun toggleTorch() {
        val enabled = !_uiState.value.torchEnabled
        cameraController.setTorch(enabled)
        _uiState.update { it.copy(torchEnabled = enabled) }
    }

    fun setZoom(ratio: Float) {
        val clamped = ratio.coerceIn(MIN_ZOOM, MAX_ZOOM)
        cameraController.setZoom(clamped)
        _uiState.update { it.copy(zoomRatio = clamped) }
    }

    /** Tap-to-focus. Coordinates are normalised to the preview, 0..1. */
    fun focusAt(normalizedX: Float, normalizedY: Float) {
        viewModelScope.launch { cameraController.focusAt(normalizedX, normalizedY) }
    }

    fun startMotorDiscovery() {
        if (_uiState.value.isScanningForMotors) return
        _uiState.update { it.copy(isScanningForMotors = true) }
        viewModelScope.launch {
            motorController.scanForMotors().fold(
                onSuccess = { motors ->
                    _uiState.update { it.copy(availableMotors = motors, showMotorPicker = motors.isNotEmpty()) }
                },
                onFailure = { error, _ ->
                    _uiState.update { it.copy(errorMessage = error.userMessage) }
                },
            )
            _uiState.update { it.copy(isScanningForMotors = false) }
        }
    }

    fun connectMotor(macAddress: String) {
        _uiState.update { it.copy(showMotorPicker = false) }
        viewModelScope.launch {
            motorController.connect(macAddress).fold(
                onSuccess = {
                    preferences.setLastUsedMotorMac(macAddress)
                },
                onFailure = { error, _ ->
                    _uiState.update { it.copy(errorMessage = error.userMessage) }
                },
            )
        }
    }

    fun disconnectMotor() {
        viewModelScope.launch { motorController.disconnect() }
    }

    fun dismissMotorPicker() {
        _uiState.update { it.copy(showMotorPicker = false) }
    }

    override fun onCleared() {
        super.onCleared()
        viewModelScope.launch { session?.stop() }
        session = null
    }

    private companion object {
        const val TAG = "ScannerViewModel"
        const val MIN_ZOOM = 1f
        const val MAX_ZOOM = 5f
    }
}
