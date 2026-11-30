package com.photonp.ot.ui.screens.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.photonp.ot.data.model.TransferMode
import com.photonp.ot.data.preferences.PhotonpPreferences
import com.photonp.ot.ml.MlBridge
import com.photonp.ot.ml.model.MlModelId
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Settings ViewModel. Every preference is written through
 * [PhotonpPreferences] and read back through its flows, so the UI never
 * holds a divergent copy of the truth.
 */
@HiltViewModel
class SettingsViewModel @Inject constructor(
    private val preferences: PhotonpPreferences,
    private val mlBridge: MlBridge,
) : ViewModel() {

    private val showClearDataConfirmation = MutableStateFlow(false)

    // kotlinx.coroutines `combine` is typed up to five flows, so the state is
    // built in three stages, each copying its fields into the previous one.
    private val behaviourState = combine(
        preferences.preferredTransferMode,
        preferences.autoDetectMode,
        preferences.keepScreenOn,
        preferences.hapticFeedbackEnabled,
        preferences.soundFeedbackEnabled,
    ) { mode, auto, keep, haptic, sound ->
        SettingsUiState(
            preferredMode = mode,
            autoDetectMode = auto,
            keepScreenOn = keep,
            hapticEnabled = haptic,
            soundEnabled = sound,
        )
    }

    private val tuningState = combine(
        behaviourState,
        preferences.debugOverlayEnabled,
        preferences.preferredFaceBytes,
        preferences.preferredFacesPerMass,
        preferences.preferredStaticDpi,
    ) { state, debug, faceBytes, faces, dpi ->
        state.copy(
            debugOverlay = debug,
            faceBytes = faceBytes,
            facesPerMass = faces,
            staticDpi = dpi,
        )
    }

    val uiState: StateFlow<SettingsUiState> = combine(
        tuningState,
        preferences.preferredRotationHz,
        preferences.totalBytesTransferred,
        preferences.totalSessionsCompleted,
        showClearDataConfirmation,
    ) { state, hz, bytes, sessions, confirm ->
        state.copy(
            rotationHz = hz,
            totalBytesTransferred = bytes,
            totalSessionsCompleted = sessions,
            showClearDataConfirmation = confirm,
            modelStatuses = MlModelId.entries.associateWith { mlBridge.modelStatus(it) },
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = SettingsUiState(),
    )

    fun setPreferredMode(mode: TransferMode) = viewModelScope.launch {
        preferences.setPreferredTransferMode(mode)
    }

    fun setAutoDetectMode(enabled: Boolean) = viewModelScope.launch {
        preferences.setAutoDetectMode(enabled)
    }

    fun setHapticEnabled(enabled: Boolean) = viewModelScope.launch {
        preferences.setHapticFeedbackEnabled(enabled)
    }

    fun setSoundEnabled(enabled: Boolean) = viewModelScope.launch {
        preferences.setSoundFeedbackEnabled(enabled)
    }

    fun setKeepScreenOn(enabled: Boolean) = viewModelScope.launch {
        preferences.setKeepScreenOn(enabled)
    }

    fun setDebugOverlay(enabled: Boolean) = viewModelScope.launch {
        preferences.setDebugOverlayEnabled(enabled)
    }

    fun setFaceBytes(bytes: Int) = viewModelScope.launch {
        preferences.setPreferredFaceBytes(bytes)
    }

    fun setFacesPerMass(faces: Int) = viewModelScope.launch {
        preferences.setPreferredFacesPerMass(faces)
    }

    fun setStaticDpi(dpi: Int) = viewModelScope.launch {
        preferences.setPreferredStaticDpi(dpi)
    }

    fun setRotationHz(hz: Float) = viewModelScope.launch {
        preferences.setPreferredRotationHz(hz)
    }

    fun requestClearData() {
        showClearDataConfirmation.value = true
    }

    fun confirmClearData() {
        showClearDataConfirmation.value = false
        viewModelScope.launch { preferences.clearAll() }
    }

    fun dismissClearData() {
        showClearDataConfirmation.value = false
    }
}
