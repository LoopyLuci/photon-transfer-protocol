package com.photonp.ot.ui.screens.settings

import com.photonp.ot.data.model.TransferMode
import com.photonp.ot.data.preferences.PhotonpPreferences
import com.photonp.ot.ml.MlBridge
import com.photonp.ot.ml.model.MlModelId
import com.photonp.ot.ml.model.ModelStatus
import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.shouldBe
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain

/**
 * Settings ViewModel tests.
 *
 * Every preference is read back through its flow, so the state tests stub the
 * flows with distinct values and assert on the combined [SettingsUiState].
 * The setter tests check that each change is written through to
 * [PhotonpPreferences].
 *
 * Dispatchers.setMain is mandatory: the ViewModel launches in viewModelScope.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SettingsViewModelTest : FreeSpec({

    val testDispatcher = StandardTestDispatcher()

    beforeEach { Dispatchers.setMain(testDispatcher) }
    afterEach { Dispatchers.resetMain() }

    "the UI state combines every preference and the running totals" {
        runTest(testDispatcher) {
            val fixture = SettingsFixture()
            every { fixture.preferences.preferredTransferMode } returns flowOf(TransferMode.STATIC)
            every { fixture.preferences.autoDetectMode } returns flowOf(false)
            every { fixture.preferences.keepScreenOn } returns flowOf(false)
            every { fixture.preferences.hapticFeedbackEnabled } returns flowOf(false)
            every { fixture.preferences.soundFeedbackEnabled } returns flowOf(false)
            every { fixture.preferences.debugOverlayEnabled } returns flowOf(true)
            every { fixture.preferences.preferredFaceBytes } returns flowOf(8_000)
            every { fixture.preferences.preferredFacesPerMass } returns flowOf(12)
            every { fixture.preferences.preferredStaticDpi } returns flowOf(300)
            every { fixture.preferences.preferredRotationHz } returns flowOf(0.5f)
            every { fixture.preferences.totalBytesTransferred } returns flowOf(42L)
            every { fixture.preferences.totalSessionsCompleted } returns flowOf(3)
            val vm = fixture.viewModel()

            // The combined state is emitted in stages; wait for the last field to arrive.
            val state = vm.uiState.first { it.totalSessionsCompleted == 3 }

            state.preferredMode shouldBe TransferMode.STATIC
            state.autoDetectMode shouldBe false
            state.keepScreenOn shouldBe false
            state.hapticEnabled shouldBe false
            state.soundEnabled shouldBe false
            state.debugOverlay shouldBe true
            state.faceBytes shouldBe 8_000
            state.facesPerMass shouldBe 12
            state.staticDpi shouldBe 300
            state.rotationHz shouldBe 0.5f
            state.totalBytesTransferred shouldBe 42L
            state.modelStatuses.keys shouldBe MlModelId.entries.toSet()
        }
    }

    "every setting is written through to preferences" {
        runTest(testDispatcher) {
            val fixture = SettingsFixture()
            val vm = fixture.viewModel()

            vm.setPreferredMode(TransferMode.STATIC)
            vm.setAutoDetectMode(false)
            vm.setHapticEnabled(false)
            vm.setSoundEnabled(false)
            vm.setKeepScreenOn(false)
            vm.setDebugOverlay(true)
            vm.setFaceBytes(9_000)
            vm.setFacesPerMass(20)
            vm.setStaticDpi(1_200)
            vm.setRotationHz(0.75f)
            advanceUntilIdle()

            coVerify {
                fixture.preferences.setPreferredTransferMode(TransferMode.STATIC)
                fixture.preferences.setAutoDetectMode(false)
                fixture.preferences.setHapticFeedbackEnabled(false)
                fixture.preferences.setSoundFeedbackEnabled(false)
                fixture.preferences.setKeepScreenOn(false)
                fixture.preferences.setDebugOverlayEnabled(true)
                fixture.preferences.setPreferredFaceBytes(9_000)
                fixture.preferences.setPreferredFacesPerMass(20)
                fixture.preferences.setPreferredStaticDpi(1_200)
                fixture.preferences.setPreferredRotationHz(0.75f)
            }
        }
    }

    "clearing data asks for confirmation, then clears on confirm" {
        runTest(testDispatcher) {
            val fixture = SettingsFixture()
            val vm = fixture.viewModel()

            vm.requestClearData()
            vm.uiState.first { it.showClearDataConfirmation }

            vm.confirmClearData()
            advanceUntilIdle()
            coVerify(exactly = 1) { fixture.preferences.clearAll() }
        }
    }

    "dismissing the clear-data prompt clears nothing" {
        runTest(testDispatcher) {
            val fixture = SettingsFixture()
            val vm = fixture.viewModel()

            vm.requestClearData()
            vm.uiState.first { it.showClearDataConfirmation }

            vm.dismissClearData()
            advanceUntilIdle()
            coVerify(exactly = 0) { fixture.preferences.clearAll() }
        }
    }
})

/** Relaxed MockK collaborators with sensible defaults; tests override what they need. */
private class SettingsFixture {

    val preferences = mockk<PhotonpPreferences>(relaxed = true)
    val mlBridge = mockk<MlBridge>(relaxed = true)

    init {
        every { preferences.preferredTransferMode } returns flowOf(TransferMode.KINETIC)
        every { preferences.autoDetectMode } returns flowOf(true)
        every { preferences.keepScreenOn } returns flowOf(true)
        every { preferences.hapticFeedbackEnabled } returns flowOf(true)
        every { preferences.soundFeedbackEnabled } returns flowOf(true)
        every { preferences.debugOverlayEnabled } returns flowOf(false)
        every { preferences.preferredFaceBytes } returns flowOf(7_500)
        every { preferences.preferredFacesPerMass } returns flowOf(16)
        every { preferences.preferredStaticDpi } returns flowOf(600)
        every { preferences.preferredRotationHz } returns flowOf(0.25f)
        every { preferences.totalBytesTransferred } returns flowOf(0L)
        every { preferences.totalSessionsCompleted } returns flowOf(0)
        every { mlBridge.modelStatus(any()) } returns ModelStatus.NotLoaded
    }

    fun viewModel() = SettingsViewModel(preferences, mlBridge)
}
