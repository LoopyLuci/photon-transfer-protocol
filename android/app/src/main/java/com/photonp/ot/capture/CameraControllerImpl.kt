package com.photonp.ot.capture

import android.annotation.SuppressLint
import android.content.Context
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.os.Build
import android.os.SystemClock
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraInfo
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.lifecycle.LifecycleOwner
import com.google.common.util.concurrent.ListenableFuture
import com.photonp.ot.core.PhotonpError
import com.photonp.ot.core.PhotonpLogger
import com.photonp.ot.core.PhotonpResult
import com.photonp.ot.data.model.FrameData
import com.photonp.ot.data.model.TransferMode
import com.photonp.ot.di.CameraExecutor
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.ExecutorService
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * CameraX implementation of [CameraController].
 *
 * Frame-rate strategy: CameraX's Feature Group API does not yet support
 * ImageAnalysis with `FPS_60`; constructing such a session throws.
 * The only reliable way to request a fixed frame rate for ImageAnalysis is
 * through Camera2 interop's `CONTROL_AE_TARGET_FPS_RANGE`. The controller
 * therefore queries the device's supported ranges and selects the highest
 * fixed range, falling back to the highest variable range only when no
 * fixed range exists.
 *
 * Rolling-shutter telemetry: a Camera2 capture callback records
 * `SENSOR_ROLLING_SHUTTER_SKEW` from every completed capture. The value is
 * exposed in [CameraSessionInfo] and consumed by [RollingShutterEstimator].
 */
@OptIn(ExperimentalCamera2Interop::class)
@Singleton
class CameraControllerImpl @Inject constructor(
    private val cameraProviderFuture: ListenableFuture<ProcessCameraProvider>,
    @CameraExecutor private val cameraExecutor: ExecutorService,
    @ApplicationContext private val context: Context,
    private val logger: PhotonpLogger,
) : CameraController {

    private var cameraProvider: ProcessCameraProvider? = null
    @Volatile
    private var camera: Camera? = null
    private var imageAnalysis: ImageAnalysis? = null
    private var preview: Preview? = null
    private var previewView: PreviewView? = null

    private val _sessionInfo = MutableStateFlow<CameraSessionInfo?>(null)
    override val sessionInfo: StateFlow<CameraSessionInfo?> = _sessionInfo.asStateFlow()

    private val _actualFps = MutableStateFlow(0f)
    override val actualFps: StateFlow<Float> = _actualFps.asStateFlow()

    private val rollingShutterSkewNanos = AtomicLong(0L)

    private val _torchEnabled = MutableStateFlow(false)
    override val torchEnabled: StateFlow<Boolean> = _torchEnabled.asStateFlow()

    /** Set by [setTorch]. Null until the user first changes the torch, which leaves it automatic. */
    @Volatile
    private var torchRequestedByUser: Boolean? = null

    /** Exposure advisor for the bound camera; null when exposure compensation is unsupported. */
    @Volatile
    private var exposureAdvisor: ExposureAdvisor? = null

    private val bindingDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate

    override suspend fun bind(
        lifecycleOwner: LifecycleOwner,
        previewView: PreviewView,
        analyzer: FrameAnalyzer,
        mode: TransferMode,
    ): PhotonpResult<CameraSessionInfo> = runCatching {
        val provider = awaitProvider()
        provider.unbindAll()
        torchRequestedByUser = null

        this.previewView = previewView
        val selector = CameraSelector.DEFAULT_BACK_CAMERA
        // CameraX 1.3 has no ProcessCameraProvider.getCameraInfo(selector); the selector
        // filters the provider's cameras instead.
        val cameraInfo = selector.filter(provider.availableCameraInfos).first()
        val capabilities = queryCapabilities(cameraInfo)
        val fpsRange = chooseFpsRange(capabilities.supportedFpsRanges)

        val previewUseCase = Preview.Builder()
            .setResolutionSelector(CAPTURE_RESOLUTION_SELECTOR)
            .build()
            .also { it.setSurfaceProvider(previewView.surfaceProvider) }

        val analysisBuilder = ImageAnalysis.Builder()
            .setResolutionSelector(CAPTURE_RESOLUTION_SELECTOR)
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)

        // Rotation stays off. The setter needs API 23, so it is called only there.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            analysisBuilder.setOutputImageRotationEnabled(false)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            analysisBuilder.setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
        }

        applyCamera2Interop(analysisBuilder, fpsRange)

        val analysis = analysisBuilder.build()
        val fpsMonitor = CameraFpsMonitor()

        analysis.setAnalyzer(cameraExecutor) { proxy ->
            val frame = FrameData(
                imageProxy = proxy,
                timestampNanos = proxy.imageInfo.timestamp,
                rotationDegrees = proxy.imageInfo.rotationDegrees,
                width = proxy.width,
                height = proxy.height,
                estimatedFps = fpsMonitor.onFrame(proxy.imageInfo.timestamp),
            )
            try {
                adjustExposure(proxy)
                // The analyzer executor is a dedicated background thread.
                // runBlocking here is intentional: it keeps the ImageProxy
                // alive until analysis completes and preserves the
                // latest-only backpressure contract.
                runBlocking { analyzer.analyze(frame) }
            } catch (t: Throwable) {
                logger.e(TAG, "Analyzer threw: ${t.message}", t)
            } finally {
                _actualFps.value = fpsMonitor.currentFps()
                proxy.close()
            }
        }

        val boundCamera = provider.bindToLifecycle(
            lifecycleOwner,
            selector,
            previewUseCase,
            analysis,
        )

        this.cameraProvider = provider
        this.camera = boundCamera
        exposureAdvisor = createExposureAdvisor(boundCamera)
        this.preview = previewUseCase
        this.imageAnalysis = analysis

        val info = CameraSessionInfo(
            selectedFpsRange = fpsRange,
            supportedFpsRanges = capabilities.supportedFpsRanges,
            sensorOrientationDegrees = capabilities.sensorOrientationDegrees,
            rollingShutterSkewNanos = rollingShutterSkewNanos.get(),
            isRgbaOutput = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R,
        )
        _sessionInfo.value = info
        logger.i(
            TAG,
            "Camera bound: fps=${fpsRange.first}..${fpsRange.last}, " +
                "skew=${info.rollingShutterSkewNanos}ns, rgba=${info.isRgbaOutput}",
        )
        info
    }.fold(
        onSuccess = { PhotonpResult.Success(it) },
        onFailure = { t ->
            logger.e(TAG, "Camera bind failed", t)
            PhotonpResult.Failure(
                PhotonpError.CameraInitializationFailed(t.message ?: t.javaClass.simpleName),
                t,
            )
        },
    )

    override fun unbind() {
        runCatching { imageAnalysis?.clearAnalyzer() }
        runCatching { cameraProvider?.unbindAll() }
        imageAnalysis = null
        preview = null
        camera = null
        previewView = null
        exposureAdvisor = null
        _torchEnabled.value = false
        _sessionInfo.value = null
        _actualFps.value = 0f
    }

    override fun setTorch(enabled: Boolean) {
        torchRequestedByUser = enabled
        applyTorch(enabled)
    }

    override fun setZoom(ratio: Float) {
        val max = camera?.cameraInfo?.zoomState?.value?.maxZoomRatio ?: 1f
        camera?.cameraControl?.setZoomRatio(ratio.coerceIn(1f, max))
    }

    override suspend fun focusAt(normalizedX: Float, normalizedY: Float): PhotonpResult<Unit> =
        runCatching {
            val view = previewView ?: error("PreviewView not bound")
            val point = view.meteringPointFactory.createPoint(
                normalizedX.coerceIn(0f, 1f) * view.width,
                normalizedY.coerceIn(0f, 1f) * view.height,
            )
            val action = FocusMeteringAction.Builder(
                point,
                FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE,
            ).build()
            camera?.cameraControl?.startFocusAndMetering(action)
            Unit
        }.fold(
            onSuccess = { PhotonpResult.Success(it) },
            onFailure = { t ->
                logger.w(TAG, "focusAt failed", t)
                PhotonpResult.Failure(PhotonpError.CameraInitializationFailed(t.message ?: "focus"), t)
            },
        )

    // ---- Internals ----

    /**
     * Builds the advisor from the camera's exposure-compensation range. Returns null
     * when the device cannot change exposure compensation, which leaves automatic
     * exposure as it is.
     */
    private fun createExposureAdvisor(boundCamera: Camera): ExposureAdvisor? {
        val exposure = boundCamera.cameraInfo.exposureState
        val range = exposure.exposureCompensationRange
        if (!exposure.isExposureCompensationSupported || range.lower >= range.upper) return null
        return ExposureAdvisor(
            minIndex = range.lower,
            maxIndex = range.upper,
            initialIndex = exposure.exposureCompensationIndex,
            torchAvailable = boundCamera.cameraInfo.hasFlashUnit(),
        )
    }

    /**
     * Measures the frame's lighting and applies the advisor's choice. This runs on the
     * analyzer thread before the frame is analysed, so the exposure responds to the
     * frame the decoder reads next.
     */
    private fun adjustExposure(proxy: ImageProxy) {
        val advisor = exposureAdvisor ?: return
        val sample = LightingSampler.measure(proxy.width, proxy.height, lumaReader(proxy))
        val advice = advisor.onSample(sample, SystemClock.elapsedRealtime(), torchOn = _torchEnabled.value)
        advice.exposureIndex?.let { index ->
            camera?.cameraControl?.setExposureCompensationIndex(index)
            logger.d(TAG, "Exposure compensation -> $index (mean luma ${sample.meanLuma.toInt()})")
        }
        val torch = advice.torchEnabled
        if (torch != null && torchRequestedByUser == null) {
            applyTorch(torch)
            logger.i(TAG, "Torch switched $torch automatically (mean luma ${sample.meanLuma.toInt()})")
        }
    }

    private fun applyTorch(enabled: Boolean) {
        camera?.cameraControl?.enableTorch(enabled)
        _torchEnabled.value = enabled
    }

    /**
     * Returns a luma reader over the proxy's first plane. RGBA frames store R, G and B
     * in consecutive bytes, weighted here as Rec. 601 luma. YUV frames store luma
     * directly.
     */
    private fun lumaReader(proxy: ImageProxy): (Int, Int) -> Int {
        val plane = proxy.planes[0]
        val buffer = plane.buffer
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        return { x, y ->
            val offset = y * rowStride + x * pixelStride
            if (pixelStride >= 3) {
                val r = buffer.get(offset).toInt() and 0xFF
                val g = buffer.get(offset + 1).toInt() and 0xFF
                val b = buffer.get(offset + 2).toInt() and 0xFF
                (77 * r + 150 * g + 29 * b) shr 8
            } else {
                buffer.get(offset).toInt() and 0xFF
            }
        }
    }

    private suspend fun awaitProvider(): ProcessCameraProvider =
        if (cameraProviderFuture.isDone) {
            cameraProviderFuture.get()
        } else {
            suspendCancellableCoroutine { cont ->
                cameraProviderFuture.addListener(
                    {
                        runCatching { cameraProviderFuture.get() }
                            .onSuccess { cont.resume(it) }
                            .onFailure { cont.resumeWithException(it) }
                    },
                    cameraExecutor,
                )
                cont.invokeOnCancellation { /* future cannot be cancelled safely */ }
            }
        }

    // Camera2 interop is the only way to request the fps range and read the
    // rolling-shutter skew, which CameraX does not expose. Lint's opt-in check
    // does not honour @OptIn here, so it is suppressed for this use.
    @SuppressLint("UnsafeOptInUsageError")
    @Suppress("DEPRECATION")
    private fun applyCamera2Interop(
        builder: ImageAnalysis.Builder,
        fpsRange: IntRange,
    ) {
        val extender = Camera2Interop.Extender(builder)
        extender.setCaptureRequestOption(
            CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE,
            android.util.Range(fpsRange.first, fpsRange.last),
        )
        extender.setSessionCaptureCallback(object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(
                session: CameraCaptureSession,
                request: CaptureRequest,
                result: TotalCaptureResult,
            ) {
                result.get(CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW)?.let {
                    rollingShutterSkewNanos.set(it)
                }
            }
        })
    }

    @SuppressLint("UnsafeOptInUsageError")
    private fun queryCapabilities(cameraInfo: CameraInfo): CameraCapabilities {
        val camera2Info = Camera2CameraInfo.from(cameraInfo)
        val ranges = camera2Info
            .getCameraCharacteristic(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
            ?.map { it.lower..it.upper }
            ?: listOf(30..30)
        val orientation = camera2Info
            .getCameraCharacteristic(CameraCharacteristics.SENSOR_ORIENTATION)
            ?: 0
        return CameraCapabilities(ranges, orientation)
    }

    /**
     * Prefer a fixed range at 60, then 30, then 24, then 15, then 10 fps.
     * If none exists, choose the range with the highest upper bound.
     */
    private fun chooseFpsRange(supported: List<IntRange>): IntRange {
        val preferred = listOf(60, 30, 24, 15, 10)
        for (target in preferred) {
            supported.firstOrNull { it.first == target && it.last == target }
                ?.let { return it }
        }
        for (target in preferred) {
            supported.firstOrNull { target in it }?.let { return it }
        }
        return supported.maxByOrNull { it.last } ?: 30..30
    }

    companion object {
        private const val TAG = "CameraController"

        /**
         * Highest resolution the scan needs: 4K when the device offers it,
         * otherwise the closest lower size. Preview and analysis share it so the
         * live view shows the same detail the decoder reads.
         */
        private val CAPTURE_RESOLUTION_SELECTOR: ResolutionSelector =
            ResolutionSelector.Builder()
                .setResolutionStrategy(
                    ResolutionStrategy(
                        android.util.Size(3840, 2160),
                        ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER,
                    ),
                )
                .build()
    }
}
