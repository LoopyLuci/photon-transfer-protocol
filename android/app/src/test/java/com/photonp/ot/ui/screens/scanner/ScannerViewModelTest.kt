package com.photonp.ot.ui.screens.scanner

import androidx.camera.view.PreviewView
import androidx.lifecycle.LifecycleOwner
import app.cash.turbine.test
import com.photonp.ot.capture.CameraController
import com.photonp.ot.core.PhotonpError
import com.photonp.ot.core.PhotonpLogger
import com.photonp.ot.core.PhotonpResult
import com.photonp.ot.data.model.TransferProgress
import com.photonp.ot.data.preferences.PhotonpPreferences
import com.photonp.ot.motor.DiscoveredMotor
import com.photonp.ot.motor.MotorConnectionState
import com.photonp.ot.motor.MotorController
import com.photonp.ot.session.ScanSession
import com.photonp.ot.session.SessionFactory
import com.photonp.ot.session.SessionResult
import com.photonp.ot.session.SessionState
import com.photonp.ot.transfer.CompletedTransfers
import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain

/**
 * Scanner ViewModel tests.
 *
 * The session, camera, motor and preferences are MockK collaborators. The
 * state is read through `uiState`: `first { }` waits for a settled value, and
 * Turbine checks the order of emissions where the order is the behaviour
 * under test.
 *
 * Dispatchers.setMain is mandatory: the ViewModel launches in viewModelScope.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ScannerViewModelTest : FreeSpec({

    val testDispatcher = StandardTestDispatcher()

    beforeEach { Dispatchers.setMain(testDispatcher) }
    afterEach { Dispatchers.resetMain() }

    "the motor panel follows the controller's connection state" {
        runTest(testDispatcher) {
            val fixture = ScannerFixture()
            val vm = fixture.viewModel()

            vm.uiState.test {
                awaitItem().motorState shouldBe MotorConnectionState.Idle
                fixture.connection.value = MotorConnectionState.Scanning
                var state = awaitItem()
                while (state.motorState != MotorConnectionState.Scanning) state = awaitItem()
                cancelAndIgnoreRemainingEvents()
            }
        }
    }

    "the torch toggles on the camera and in the UI" {
        runTest(testDispatcher) {
            val fixture = ScannerFixture()
            val vm = fixture.viewModel()

            vm.toggleTorch()
            vm.uiState.first { it.torchEnabled }
            verify { fixture.cameraController.setTorch(true) }

            vm.toggleTorch()
            verify { fixture.cameraController.setTorch(false) }
        }
    }

    "zoom is clamped to the range the camera supports" {
        runTest(testDispatcher) {
            val fixture = ScannerFixture()
            val vm = fixture.viewModel()

            vm.setZoom(9f)
            vm.uiState.first { it.zoomRatio == 5f }
            verify { fixture.cameraController.setZoom(5f) }

            vm.setZoom(0.2f)
            vm.uiState.first { it.zoomRatio == 1f }
            verify { fixture.cameraController.setZoom(1f) }
        }
    }

    "cancelling asks first, then stops the session" {
        runTest(testDispatcher) {
            val fixture = ScannerFixture()
            val session = fixture.withSession()
            val vm = fixture.viewModel()
            vm.bindCamera(fixture.lifecycleOwner, fixture.previewView)
            vm.uiState.first { it.cameraReady }

            vm.requestCancel()
            vm.uiState.first { it.showCancelConfirmation }
            vm.dismissCancel()
            advanceUntilIdle()
            coVerify(exactly = 0) { session.cancel(any()) }

            vm.requestCancel()
            vm.confirmCancel()
            advanceUntilIdle()
            coVerify(exactly = 1) { session.cancel("user") }
        }
    }

    "a camera that fails to start reports the error, and dismissing clears it" {
        runTest(testDispatcher) {
            val fixture = ScannerFixture()
            val error = PhotonpError.CameraInitializationFailed("no back camera")
            fixture.withSession(startResult = PhotonpResult.Failure(error))
            val vm = fixture.viewModel()
            vm.bindCamera(fixture.lifecycleOwner, fixture.previewView)

            vm.uiState.first { it.errorMessage != null }.errorMessage shouldBe error.userMessage

            vm.dismissError()
            advanceUntilIdle()
            vm.uiState.first { it.errorMessage == null }.cameraReady shouldBe false
        }
    }

    "binding the preview twice creates one session" {
        runTest(testDispatcher) {
            val fixture = ScannerFixture()
            fixture.withSession()
            val vm = fixture.viewModel()

            vm.bindCamera(fixture.lifecycleOwner, fixture.previewView)
            vm.bindCamera(fixture.lifecycleOwner, fixture.previewView)
            vm.uiState.first { it.cameraReady }

            coVerify(exactly = 1) { fixture.sessionFactory.createScanner() }
        }
    }

    "a terminal result stays until the screen consumes it" {
        runTest(testDispatcher) {
            val fixture = ScannerFixture()
            val result = MutableStateFlow<SessionResult?>(null)
            fixture.withSession(result = result)
            val vm = fixture.viewModel()
            vm.bindCamera(fixture.lifecycleOwner, fixture.previewView)

            val cancelled = SessionResult.Cancelled(bytesReceived = 0L, bytesTotal = 0L)
            result.value = cancelled

            vm.uiState.test {
                var state = awaitItem()
                while (state.terminalResult != cancelled) state = awaitItem()

                vm.onResultConsumed()
                state = awaitItem()
                while (state.terminalResult != null) state = awaitItem()
                cancelAndIgnoreRemainingEvents()
            }
        }
    }

    "a connected motor's address is remembered for next time" {
        runTest(testDispatcher) {
            val fixture = ScannerFixture()
            val mac = "AA:BB:CC:DD:EE:FF"
            coEvery { fixture.motorController.connect(mac) } returns PhotonpResult.Success(Unit)
            val vm = fixture.viewModel()

            vm.connectMotor(mac)
            advanceUntilIdle()

            coVerify { fixture.preferences.setLastUsedMotorMac(mac) }
        }
    }

    "a failed motor connection shows its message and remembers nothing" {
        runTest(testDispatcher) {
            val fixture = ScannerFixture()
            val error = PhotonpError.MotorConnectionFailed("timeout")
            coEvery { fixture.motorController.connect(any()) } returns PhotonpResult.Failure(error)
            val vm = fixture.viewModel()

            vm.connectMotor("AA:BB:CC:DD:EE:FF")
            advanceUntilIdle()

            vm.uiState.first { it.errorMessage != null }.errorMessage shouldBe error.userMessage
            coVerify(exactly = 0) { fixture.preferences.setLastUsedMotorMac(any()) }
        }
    }

    "motor discovery lists what it found and opens the picker" {
        runTest(testDispatcher) {
            val fixture = ScannerFixture()
            val motors = listOf(DiscoveredMotor("AA:BB:CC:DD:EE:FF", "PTP motor", -58))
            coEvery { fixture.motorController.scanForMotors() } returns PhotonpResult.Success(motors)
            val vm = fixture.viewModel()

            vm.startMotorDiscovery()
            advanceUntilIdle()

            val state = vm.uiState.first { it.showMotorPicker }
            state.availableMotors shouldBe motors
            state.isScanningForMotors shouldBe false
        }
    }
})

/** Shared MockK collaborators and helpers for [ScannerViewModelTest]. */
private class ScannerFixture {

    val connection = MutableStateFlow<MotorConnectionState>(MotorConnectionState.Idle)
    val sessionFactory = mockk<SessionFactory>(relaxed = true)
    val cameraController = mockk<CameraController>(relaxed = true) {
        // A relaxed mock would return a mock flow whose collect() throws, so the
        // torch state is given a real flow.
        every { torchEnabled } returns MutableStateFlow(false)
    }
    val motorController = mockk<MotorController>(relaxed = true)
    val preferences = mockk<PhotonpPreferences>(relaxed = true)
    val logger = mockk<PhotonpLogger>(relaxed = true)
    val lifecycleOwner = mockk<LifecycleOwner>(relaxed = true)
    val previewView = mockk<PreviewView>(relaxed = true)

    init {
        every { motorController.connectionState } returns connection
    }

    fun viewModel() = ScannerViewModel(
        sessionFactory = sessionFactory,
        cameraController = cameraController,
        motorController = motorController,
        preferences = preferences,
        logger = logger,
        completedTransfers = CompletedTransfers(),
    )

    /** Makes the factory hand out a session that starts with [startResult] and reports [result]. */
    fun withSession(
        startResult: PhotonpResult<Unit> = PhotonpResult.Success(Unit),
        result: StateFlow<SessionResult?> = MutableStateFlow<SessionResult?>(null),
    ): ScanSession {
        val session = mockk<ScanSession>(relaxed = true)
        every { session.state } returns MutableStateFlow<SessionState>(SessionState.Idle)
        every { session.progress } returns MutableStateFlow<TransferProgress?>(null)
        every { session.result } returns result
        coEvery { session.start(any(), any()) } returns startResult
        coEvery { sessionFactory.createScanner() } returns session
        return session
    }
}
