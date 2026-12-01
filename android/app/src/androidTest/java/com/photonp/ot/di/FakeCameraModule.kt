package com.photonp.ot.di

import com.photonp.ot.capture.CameraController
import com.photonp.ot.capture.CameraSessionInfo
import com.photonp.ot.core.PhotonpResult
import com.photonp.ot.data.model.TransferMode
import dagger.Module
import dagger.Provides
import dagger.hilt.components.SingletonComponent
import dagger.hilt.testing.TestInstallIn
import kotlinx.coroutines.flow.MutableStateFlow
import javax.inject.Singleton

/**
 * Replaces the real CameraX controller with a fake in instrumented tests.
 *
 * `@TestInstallIn` is preferred over `@UninstallModules` because it is
 * declarative and applies to every test in the module, which removes the
 * per-test teardown burden. The replacement module is compiled
 * only into `androidTest`, so production builds are unaffected.
 */
@Module
@TestInstallIn(
    components = [SingletonComponent::class],
    replaces = [CameraModule::class],
)
object FakeCameraModule {

    @Provides @Singleton
    fun provideFakeCameraController(): CameraController = FakeCameraController()
}

class FakeCameraController : CameraController {
    private val _sessionInfo = MutableStateFlow<CameraSessionInfo?>(null)
    private val _fps = MutableStateFlow(30f)

    override val sessionInfo = _sessionInfo
    override val actualFps = _fps

    private val torch = MutableStateFlow(false)
    override val torchEnabled = torch

    override suspend fun bind(
        lifecycleOwner: androidx.lifecycle.LifecycleOwner,
        previewView: androidx.camera.view.PreviewView,
        analyzer: com.photonp.ot.capture.FrameAnalyzer,
        mode: TransferMode,
    ): PhotonpResult<CameraSessionInfo> {
        val info = CameraSessionInfo(
            selectedFpsRange = 30..30,
            supportedFpsRanges = listOf(30..30),
            sensorOrientationDegrees = 90,
            rollingShutterSkewNanos = 16_000_000L,
            isRgbaOutput = true,
        )
        _sessionInfo.value = info
        return PhotonpResult.Success(info)
    }

    override fun unbind() { _sessionInfo.value = null }
    override fun setTorch(enabled: Boolean) {
        torch.value = enabled
    }
    override fun setZoom(ratio: Float) {}
    override suspend fun focusAt(normalizedX: Float, normalizedY: Float) =
        PhotonpResult.Success(Unit)
}
