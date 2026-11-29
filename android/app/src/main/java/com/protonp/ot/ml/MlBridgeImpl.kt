package com.protonp.ot.ml

import android.graphics.Bitmap
import com.protonp.ot.core.ProtonpError
import com.protonp.ot.core.ProtonpLogger
import com.protonp.ot.core.ProtonpNativeLibrary
import com.protonp.ot.core.ProtonpResult
import com.protonp.ot.data.model.ChannelState
import com.protonp.ot.ml.model.AperiodicTileDetection
import com.protonp.ot.ml.model.DeblurResult
import com.protonp.ot.ml.model.DecodabilityScore
import com.protonp.ot.ml.model.FaceTrackState
import com.protonp.ot.ml.model.FountainPolicy
import com.protonp.ot.ml.model.MlModelId
import com.protonp.ot.ml.model.ModelStatus
import com.protonp.ot.ml.model.PrintDefectReport
import com.protonp.ot.ml.model.SoftSymbolProbabilities
import com.protonp.ot.ml.model.SuperResolutionResult
import com.protonp.ot.ml.wrapper.BaseModelWrapper
import com.protonp.ot.ml.wrapper.CalibratorWrapper
import com.protonp.ot.ml.wrapper.ChannelTransformerWrapper
import com.protonp.ot.ml.wrapper.ClassifierWrapper
import com.protonp.ot.ml.wrapper.DeblurrerWrapper
import com.protonp.ot.ml.wrapper.DecodabilityWrapper
import com.protonp.ot.ml.wrapper.DefectInspectorWrapper
import com.protonp.ot.ml.wrapper.FaceTrackerWrapper
import com.protonp.ot.ml.wrapper.FountainPolicyWrapper
import com.protonp.ot.ml.wrapper.LocaliserWrapper
import com.protonp.ot.ml.wrapper.MotorPolicyWrapper
import com.protonp.ot.ml.wrapper.NeuralLdpcWrapper
import com.protonp.ot.ml.wrapper.SyntheticChannelWrapper
import com.protonp.ot.ml.wrapper.SuperResolutionWrapper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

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
    private val logger: ProtonpLogger,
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
    override suspend fun initialize(): ProtonpResult<Unit> {
        if (initialised) return ProtonpResult.Success(Unit)
        return withContext(Dispatchers.IO) {
            guarded("initialize") {
                // Models are optional: one missing or broken asset must not stop the
                // others loading or fail app startup. Missing ones are listed by
                // listMissingModelAssets() and reported by modelStatus().
                val wrappers: List<BaseModelWrapper<*>> = listOf(
                    decodability, localiser, superResolution, calibrator, classifier,
                    neuralLdpc, fountainPolicy, faceTracker, deblurrer, motorPolicy,
                    channelTransformer, defectInspector, syntheticChannel,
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
        if (ProtonpNativeLibrary.isAvailable) native.version() else UNAVAILABLE_VERSION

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
        defectInspector.listMissingAssets() +
        syntheticChannel.listMissingAssets()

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

    // ---- M1 ----
    override suspend fun scoreDecodability(frame: Bitmap): ProtonpResult<DecodabilityScore> =
        guarded("M1") { decodability.score(frame) }

    // ---- M2 ----
    override suspend fun detectAperiodicTiles(
        frame: Bitmap,
    ): ProtonpResult<List<AperiodicTileDetection>> =
        notImplemented("M2", "tile localisation")

    // ---- M3 ----
    override suspend fun restoreTile(
        tile: Bitmap,
        estimatedBlurSigmaPx: Float,
    ): ProtonpResult<SuperResolutionResult> =
        notImplemented("M3", "super-resolution")

    // ---- M4 ----
    override suspend fun calibrateChromatic(
        pilotPatches: List<ChromaticPilot>,
    ): ProtonpResult<ChromaticCalibration> =
        guarded("M4") { calibrator.calibrate(pilotPatches) }

    // ---- M5 ----
    override suspend fun classifySymbols(
        rectifiedTile: Bitmap,
        calibration: ChromaticCalibration,
    ): ProtonpResult<SoftSymbolProbabilities> =
        guarded("M5") { classifier.classify(rectifiedTile, calibration) }

    // ---- M6 ----
    override suspend fun neuralLdpcDecode(
        softSymbols: SoftSymbolProbabilities,
        parityCheckMatrixId: Int,
    ): ProtonpResult<ByteArray> =
        guarded("M6") { neuralLdpc.decode(softSymbols, parityCheckMatrixId) }

    // ---- M7 ----
    override suspend fun selectFountainPolicy(
        channelState: ChannelState,
        fileSizeBytes: Long,
    ): ProtonpResult<FountainPolicy> =
        notImplemented("M7", "fountain policy selection")

    // ---- M8 ----
    override suspend fun trackRotatingMass(
        recentFrames: List<Bitmap>,
        previousState: FaceTrackState?,
    ): ProtonpResult<FaceTrackState> =
        notImplemented("M8", "face tracking")

    // ---- M9 ----
    override suspend fun deblurFace(
        faceFrame: Bitmap,
        estimatedAngularVelocityRadPerSec: Float,
        shutterNanos: Long,
    ): ProtonpResult<DeblurResult> =
        notImplemented("M9", "motion deblurring")

    // ---- M10 ----
    override suspend fun suggestRotationHz(
        cameraFps: Float,
        currentDecodeRate: Float,
        currentBlurSigmaPx: Float,
    ): ProtonpResult<Float> =
        guarded("M10") { motorPolicy.suggest(cameraFps, currentDecodeRate, currentBlurSigmaPx) }

    // ---- M11 ----
    override suspend fun updateChannelState(
        features: ChannelFeatureVector,
        history: List<ChannelState>,
    ): ProtonpResult<ChannelState> =
        notImplemented("M11", "channel state transform")

    // ---- M12 ----
    override suspend fun inspectPrintedMosaic(page: Bitmap): ProtonpResult<PrintDefectReport> =
        notImplemented("M12", "print defect inspection")

    // ---- M13 ----
    override suspend fun synthesizeChannelSample(
        cleanTile: Bitmap,
        targetBlurSigmaPx: Float,
        targetColorShiftDelta: Float,
        targetNoiseDb: Float,
    ): ProtonpResult<Bitmap> =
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
    private fun notImplemented(model: String, capability: String): ProtonpResult<Nothing> =
        ProtonpResult.Failure(
            ProtonpError.ModelInferenceFailed(model, "$capability is not implemented in this build"),
        )

    /**
     * Uniform error envelope. Wrappers may throw; we convert to ProtonpError
     * so callers never need try/catch around ML calls.
     */
    private inline fun <T> guarded(model: String, block: () -> T): ProtonpResult<T> =
        try {
            ProtonpResult.Success(block())
        } catch (t: Throwable) {
            logger.e(TAG, "$model inference failed: ${t.message}", t)
            ProtonpResult.Failure(
                ProtonpError.ModelInferenceFailed(model, t.message ?: t.javaClass.simpleName),
                t,
            )
        }

    companion object {
        private const val TAG = "MlBridge"
        private const val UNAVAILABLE_VERSION = "unavailable"
    }
}
