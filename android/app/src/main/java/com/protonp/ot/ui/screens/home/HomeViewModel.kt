package com.protonp.ot.ui.screens.home

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.protonp.ot.core.ProtonpLogger
import com.protonp.ot.data.model.TransferMode
import com.protonp.ot.data.preferences.ProtonpPreferences
import com.protonp.ot.ml.MlBridge
import com.protonp.ot.ml.model.MlModelId
import com.protonp.ot.ml.model.ModelStatus
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Home screen ViewModel.
 *
 * Owns two responsibilities:
 *  1. Report startup readiness to `MainActivity` so the splash screen can
 *     be released at the right moment.
 *  2. Assemble the home content state from preferences and the ML bridge.
 *
 * The UI state is a single `StateFlow` built with
 * `stateIn(WhileSubscribed(5_000))`, which keeps upstream flows alive for
 * five seconds across configuration changes and then stops them.
 */
@HiltViewModel
class HomeViewModel @Inject constructor(
    private val preferences: ProtonpPreferences,
    private val mlBridge: MlBridge,
    private val logger: ProtonpLogger,
) : ViewModel() {

    private val startup = MutableStateFlow<StartupState>(StartupState.Initialising)

    val startupState: StateFlow<StartupState> = startup

    val uiState: StateFlow<HomeUiState> = combine(
        startup,
        preferences.totalSessionsCompleted,
        preferences.totalBytesTransferred,
        preferences.preferredTransferMode,
    ) { startupState, sessions, bytes, mode ->
        val missing = mlBridge.listMissingModelAssets()
        HomeUiState(
            startupState = startupState,
            contentState = HomeContentState(
                totalSessionsCompleted = sessions,
                totalBytesTransferred = bytes,
                preferredMode = mode,
                recentResults = emptyList(), // populated from a result cache in a later batch
                mlModelsReady = missing.isEmpty(),
                missingModels = missing,
            ),
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = HomeUiState(),
    )

    init {
        initialiseMl()
    }

    private fun initialiseMl() {
        viewModelScope.launch {
            val result = mlBridge.initialize()
            result.fold(
                onSuccess = {
                    val missing = mlBridge.listMissingModelAssets()
                    if (missing.isEmpty()) {
                        startup.value = StartupState.Ready
                    } else {
                        logger.w(TAG, "Missing ML assets: $missing")
                        startup.value = StartupState.Ready
                    }
                },
                onFailure = { error, cause ->
                    logger.e(TAG, "ML initialisation failed: ${error.code}", cause)
                    startup.value = StartupState.Failed(error.userMessage)
                },
            )
        }
    }

    fun setPreferredMode(mode: TransferMode) {
        viewModelScope.launch { preferences.setPreferredTransferMode(mode) }
    }

    fun modelStatus(id: MlModelId): ModelStatus = mlBridge.modelStatus(id)

    private companion object {
        const val TAG = "HomeViewModel"
    }
}
