package com.photonp.ot.ml

import android.graphics.Bitmap
import com.photonp.ot.core.PhotonpError
import com.photonp.ot.core.PhotonpLogger
import com.photonp.ot.core.PhotonpNativeLibrary
import com.photonp.ot.core.PhotonpResult
import com.photonp.ot.data.model.ChannelState
import com.photonp.ot.ml.erasure.ByteErasureEstimate
import com.photonp.ot.ml.model.AperiodicTileDetection
import com.photonp.ot.ml.model.DeblurResult
import com.photonp.ot.ml.model.DecodabilityScore
import com.photonp.ot.ml.model.FaceOrientation
import com.photonp.ot.ml.model.FaceTrackState
import com.photonp.ot.ml.model.FountainPolicy
import com.photonp.ot.ml.model.MlModelId
import com.photonp.ot.ml.model.ModelStatus
import com.photonp.ot.ml.model.PrintDefectReport
import com.photonp.ot.ml.model.SoftSymbolGrid
import com.photonp.ot.ml.model.SuperResolutionResult
import com.photonp.ot.ml.wrapper.BaseModelWrapper
import com.photonp.ot.ml.wrapper.CalibratorWrapper
import com.photonp.ot.ml.wrapper.ChannelTransformerWrapper
import com.photonp.ot.ml.wrapper.ClassifierWrapper
import com.photonp.ot.ml.wrapper.DeblurrerWrapper
import com.photonp.ot.ml.wrapper.DecodabilityWrapper
import com.photonp.ot.ml.wrapper.DefectInspectorWrapper
import com.photonp.ot.ml.wrapper.FaceTrackerWrapper
import com.photonp.ot.ml.wrapper.FountainPolicyWrapper
import com.photonp.ot.ml.wrapper.LocaliserWrapper
import com.photonp.ot.ml.wrapper.MotorPolicyWrapper
import com.photonp.ot.ml.wrapper.NeuralLdpcWrapper
import com.photonp.ot.ml.wrapper.SyntheticChannelWrapper
import com.photonp.ot.ml.wrapper.SuperResolutionWrapper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.abs

/**
 * Orchestrator for the cognitive plane. Delegates every model call to its
 * wrapper, normalises errors, and keeps a single native handle for the
 * Rust ZOI path.
 *
 * Threading: each wrapper owns its own executor / interpreter; this class
 * only marshals calls and is safe to invoke from any dispatcher.
 */
@Singleton
class MlBridgeImpl @Inject constructor(
    private val logger: PhotonpLogger,
    private val native: NativeMlCore,
    private val decodability: DecodabilityWrapper,
    private val localiser: LocaliserWrapper,
    private val superResolution: SuperResolutionWrapper,
    private val calibrator: CalibratorWrapper,
    private val classifier: ClassifierWrapper,
    private val neuralLdpc: NeuralLdpcWrapper,
    private val fountainPolicy: FountainPolicyWrapper,
    private val faceTracker: FaceTrackerWrapper,
    private val deblurrer: DeblurrerWrapper,
    private val motorPolicy: MotorPolicyWrapper,
    private val channelTransformer: ChannelTransformerWrapper,
    private val defectInspector: DefectInspectorWrapper,
    private val syntheticChannel: SyntheticChannelWrapper,
) : MlBridge {

    @Volatile private var initialised = false

    /**
     * Loads every model on [Dispatchers.IO]. Model files are read and
     * interpreters built here, which takes seconds on low-end devices, so the
     * caller's dispatcher (often Main) is never blocked.
     */
    override suspend fun initialize(): PhotonpResult<Unit> {
        if (initialised) return PhotonpResult.Success(Unit)
        return withContext(Dispatchers.IO) {
            guarded("initialize") {
                // Models are optional: one missing or broken asset must not stop the
                // others loading or fail app startup. Missing ones are listed by
                // listMissingModelAssets() and reported by modelStatus().
                val wrappers: List<BaseModelWrapper<*>> = listOf(
                    decodability, localiser, superResolution, calibrator, classifier,
                    neuralLdpc, fountainPolicy, faceTracker, deblurrer, motorPolicy,
                    channelTransformer, defectInspector,
                )
                for (wrapper in wrappers) {
                    runCatching { wrapper.initialize() }.onFailure { t ->
                        logger.w(TAG, "${wrapper.modelId.displayName} unavailable: ${t.message}", t)
                    }
                }
                initialised = true
            }
        }
    }

    override fun nativeVersion(): String =
        if (PhotonpNativeLibrary.isAvailable) native.version() else UNAVAILABLE_VERSION

    override fun listMissingModelAssets(): List<String> = classifier.listMissingAssets() +
        decodability.listMissingAssets() +
        localiser.listMissingAssets() +
        superResolution.listMissingAssets() +
        calibrator.listMissingAssets() +
        neuralLdpc.listMissingAssets() +
        fountainPolicy.listMissingAssets() +
        faceTracker.listMissingAssets() +
        deblurrer.listMissingAssets() +
        motorPolicy.listMissingAssets() +
        channelTransformer.listMissingAssets() +
        defectInspector.listMissingAssets()

    override fun modelStatus(id: MlModelId): ModelStatus =
        when (id) {
            MlModelId.M01_DECODABILITY -> decodability.status()
            MlModelId.M02_LOCALISER -> localiser.status()
            MlModelId.M03_SUPER_RESOLUTION -> superResolution.status()
            MlModelId.M04_CALIBRATOR -> calibrator.status()
            MlModelId.M05_CLASSIFIER -> classifier.status()
            MlModelId.M06_NEURAL_LDPC -> neuralLdpc.status()
            MlModelId.M07_FOUNTAIN_POLICY -> fountainPolicy.status()
            MlModelId.M08_FACE_TRACKER -> faceTracker.status()
            MlModelId.M09_DEBLURRER -> deblurrer.status()
            MlModelId.M10_MOTOR_POLICY -> motorPolicy.status()
            MlModelId.M11_CHANNEL_TRANSFORMER -> channelTransformer.status()
            MlModelId.M12_DEFECT_INSPECTOR -> defectInspector.status()
            MlModelId.M13_CHANNEL_GENERATOR -> syntheticChannel.status()
        }

    override fun <T> withSymbolClassifier(block: (Long) -> T): T =
        classifier.withNativeHandle(block)

    // ---- M1 ----
    override suspend fun scoreDecodability(frame: Bitmap): PhotonpResult<DecodabilityScore> =
        guarded("M1") { decodability.score(frame) }

    // ---- M2 ----
    override suspend fun detectAperiodicTiles(
        frame: Bitmap,
    ): PhotonpResult<List<AperiodicTileDetection>> =
        guarded("M2") { localiser.localise(frame) }

    // ---- M3 ----
    override suspend fun restoreTile(
        tile: Bitmap,
        estimatedBlurSigmaPx: Float,
    ): PhotonpResult<SuperResolutionResult> =
        guarded("M3") {
            SuperResolutionResult(
                upscaled = superResolution.restore(tile),
                scaleFactor = 2,
                confidence = 0f, // M3 does not estimate confidence; decodePreserved is the gate
                decodePreserved = false,
            )
        }

    // ---- M4 ----
    override suspend fun calibrateChromatic(
        pilotPatches: List<ChromaticPilot>,
    ): PhotonpResult<ChromaticCalibration> =
        guarded("M4") { calibrator.calibrate(pilotPatches) }

    // ---- M5 ----
    override suspend fun classifySymbols(
        rectifiedTile: Bitmap,
        calibration: ChromaticCalibration,
    ): PhotonpResult<SoftSymbolGrid> =
        guarded("M5") { classifier.classifyTile(rectifiedTile) }

    // ---- M6 ----
    override suspend fun predictByteErasures(
        softSymbols: SoftSymbolGrid,
    ): PhotonpResult<ByteErasureEstimate> =
        guarded("M6") { neuralLdpc.predictErasures(softSymbols) }

    override suspend fun neuralLdpcDecode(
        softSymbols: SoftSymbolGrid,
        parityCheckMatrixId: Int,
    ): PhotonpResult<ByteArray> =
        notImplemented("M6", "payload decoding needs the erasure-aware Reed-Solomon decoder")

    // ---- M7 ----
    override suspend fun selectFountainPolicy(
        channelState: ChannelState,
        fileSizeBytes: Long,
    ): PhotonpResult<FountainPolicy> =
        guarded("M7") {
            // ChannelState carries no burst length, so losses are taken as independent (burst 1).
            fountainPolicy.select(
                erasureRate = channelState.erasureRate,
                burstLength = 1f,
                fileBytes = fileSizeBytes,
                supported = FountainPolicyWrapper.CODEC_SUPPORTED,
            )
        }

    // ---- M8 ----
    override suspend fun estimateFaceOrientation(patch: Bitmap): PhotonpResult<FaceOrientation> =
        guarded("M8") { faceTracker.estimate(patch) }

    override suspend fun trackRotatingMass(
        recentFrames: List<Bitmap>,
        previousState: FaceTrackState?,
    ): PhotonpResult<FaceTrackState> =
        notImplemented("M8", "identity, bounding-box and visibility tracking is not modelled; use estimateFaceOrientation")

    // ---- M9 ----
    override suspend fun deblurFace(
        faceFrame: Bitmap,
        estimatedAngularVelocityRadPerSec: Float,
        shutterNanos: Long,
    ): PhotonpResult<DeblurResult> =
        guarded("M9") {
            // Total rotation during the exposure: angular velocity times shutter time.
            val angle = abs(estimatedAngularVelocityRadPerSec) * (shutterNanos / 1e9f)
            DeblurResult(
                deblurred = deblurrer.deblur(faceFrame, angle),
                estimatedKernelEnergyReduction = 0f, // not estimated by M9
                confidence = 0f, // not estimated by M9
            )
        }

    // ---- M10 ----
    override suspend fun suggestRotationHz(
        cameraFps: Float,
        currentDecodeRate: Float,
        currentBlurSigmaPx: Float,
    ): PhotonpResult<Float> =
        guarded("M10") { motorPolicy.suggest(cameraFps, currentDecodeRate, currentBlurSigmaPx) }

    // ---- M11 ----
    override suspend fun updateChannelState(
        features: ChannelFeatureVector,
        history: List<ChannelState>,
    ): PhotonpResult<ChannelState> =
        guarded("M11") {
            val e = channelTransformer.estimate(buildChannelWindow(features, history))
            ChannelState(
                blurSigmaPx = e.blurSigmaPx,
                colorShiftDelta = e.colourShiftDe00,
                perspectiveAngleDeg = e.perspectiveDeg,
                snrDb = e.snrDb,
                erasureRate = e.erasureRate,
                recentDecodeRate = e.decodeRate,
                captureFps = features.captureFps,
                overallQuality = e.decodeRate,
            )
        }

    /**
     * The last [ChannelTransformerWrapper.WINDOW] frames, oldest first, in M11's feature order.
     * History holds window rates, so its erasure and decode indicators are those rates. Missing
     * history is padded with the oldest frame available.
     */
    private fun buildChannelWindow(features: ChannelFeatureVector, history: List<ChannelState>): FloatArray {
        val frames = ArrayList<FloatArray>()
        for (s in history.takeLast(ChannelTransformerWrapper.WINDOW - 1)) {
            frames += floatArrayOf(
                s.blurSigmaPx, s.colorShiftDelta, s.snrDb, s.erasureRate, 1f - s.erasureRate, s.perspectiveAngleDeg,
            )
        }
        frames += floatArrayOf(
            features.blurSigmaPx,
            features.colorResidualDeltaE00,
            features.snrProxyDb,
            features.recentErasureRate,
            features.recentDecodeRate,
            features.perspectiveAngleDeg,
        )
        val first = frames.first()
        while (frames.size < ChannelTransformerWrapper.WINDOW) frames.add(0, first)
        val window = FloatArray(ChannelTransformerWrapper.WINDOW * ChannelTransformerWrapper.FEATURES)
        frames.forEachIndexed { t, frame -> frame.copyInto(window, t * ChannelTransformerWrapper.FEATURES) }
        return window
    }

    // ---- M12 ----
    override suspend fun inspectPrintedMosaic(page: Bitmap): PhotonpResult<PrintDefectReport> =
        guarded("M12") { defectInspector.inspect(page) }

    // ---- M13 ----
    override suspend fun synthesizeChannelSample(
        cleanTile: Bitmap,
        targetBlurSigmaPx: Float,
        targetColorShiftDelta: Float,
        targetNoiseDb: Float,
    ): PhotonpResult<Bitmap> =
        notImplemented("M13", "channel synthesis")

    override suspend fun releaseAll() {
        runCatching { decodability.close() }
        runCatching { localiser.close() }
        runCatching { superResolution.close() }
        runCatching { calibrator.close() }
        runCatching { classifier.close() }
        runCatching { neuralLdpc.close() }
        runCatching { fountainPolicy.close() }
        runCatching { faceTracker.close() }
        runCatching { deblurrer.close() }
        runCatching { motorPolicy.close() }
        runCatching { channelTransformer.close() }
        runCatching { defectInspector.close() }
        runCatching { syntheticChannel.close() }
        initialised = false
    }

    /**
     * Reports a model whose inference path is not implemented in this build.
     * The model's assets and lifecycle are still managed; only the call fails.
     */
    private fun notImplemented(model: String, capability: String): PhotonpResult<Nothing> =
        PhotonpResult.Failure(
            PhotonpError.ModelInferenceFailed(model, "$capability is not implemented in this build"),
        )

    /**
     * Uniform error envelope. Wrappers may throw; we convert to PhotonpError
     * so callers never need try/catch around ML calls.
     */
    private inline fun <T> guarded(model: String, block: () -> T): PhotonpResult<T> =
        try {
            PhotonpResult.Success(block())
        } catch (t: Throwable) {
            logger.e(TAG, "$model inference failed: ${t.message}", t)
            PhotonpResult.Failure(
                PhotonpError.ModelInferenceFailed(model, t.message ?: t.javaClass.simpleName),
                t,
            )
        }

    companion object {
        private const val TAG = "MlBridge"
        private const val UNAVAILABLE_VERSION = "unavailable"
    }
}
