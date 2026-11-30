package com.protonp.ot.ml

import android.graphics.Bitmap
import com.protonp.ot.core.ProtonpResult
import com.protonp.ot.data.model.ChannelState
import com.protonp.ot.data.model.DecodedTile
import com.protonp.ot.data.model.FountainPacket
import com.protonp.ot.ml.erasure.ByteErasureEstimate
import com.protonp.ot.ml.model.AperiodicTileDetection
import com.protonp.ot.ml.model.DeblurResult
import com.protonp.ot.ml.model.DecodabilityScore
import com.protonp.ot.ml.model.FaceOrientation
import com.protonp.ot.ml.model.FaceTrackState
import com.protonp.ot.ml.model.FountainPolicy
import com.protonp.ot.ml.model.MlModelId
import com.protonp.ot.ml.model.ModelStatus
import com.protonp.ot.ml.model.PrintDefectReport
import com.protonp.ot.ml.model.SoftSymbolGrid
import com.protonp.ot.ml.model.SuperResolutionResult

/**
 * Public façade for the PROTONP cognitive plane.
 *
 * All methods are suspend because every model may need to wait for a
 * LiteRT interpreter compilation, a GPU shader warm-up, or a native
 * ZOI buffer to be mapped. Implementations must be safe to call from
 * multiple coroutines.
 *
 * Return values are always [ProtonpResult] so callers can branch on
 * [com.protonp.ot.core.ProtonpError] without catching exceptions.
 */
interface MlBridge {

    // ---- Lifecycle ----
    suspend fun initialize(): ProtonpResult<Unit>
    fun nativeVersion(): String
    fun listMissingModelAssets(): List<String>
    fun modelStatus(id: MlModelId): ModelStatus

    // ---- M1: Decodability Oracle ----
    suspend fun scoreDecodability(frame: Bitmap): ProtonpResult<DecodabilityScore>

    // ---- M2: Tile Localiser ----
    suspend fun detectAperiodicTiles(frame: Bitmap): ProtonpResult<List<AperiodicTileDetection>>

    // ---- M3: Super-Resolution Restorer ----
    suspend fun restoreTile(
        tile: Bitmap,
        estimatedBlurSigmaPx: Float,
    ): ProtonpResult<SuperResolutionResult>

    // ---- M4: Chromatic Calibrator ----
    suspend fun calibrateChromatic(
        pilotPatches: List<ChromaticPilot>,
    ): ProtonpResult<ChromaticCalibration>

    // ---- M5: Shape–Colour Classifier (ZOI) ----
    suspend fun classifySymbols(
        rectifiedTile: Bitmap,
        calibration: ChromaticCalibration,
    ): ProtonpResult<SoftSymbolGrid>

    // ---- M6: Neural Inner Decoder (body erasure predictor) ----
    /** Probability that each body byte of the tile is wrong; the decoder flags the doubtful ones. */
    suspend fun predictByteErasures(
        softSymbols: SoftSymbolGrid,
    ): ProtonpResult<ByteErasureEstimate>

    /**
     * Not implemented in this build: payload decoding needs the erasure-aware Reed-Solomon
     * decoder. Use [predictByteErasures] for the erasure order.
     */
    suspend fun neuralLdpcDecode(
        softSymbols: SoftSymbolGrid,
        parityCheckMatrixId: Int,
    ): ProtonpResult<ByteArray>

    // ---- M7: Fountain Degree Optimiser ----
    suspend fun selectFountainPolicy(
        channelState: ChannelState,
        fileSizeBytes: Long,
    ): ProtonpResult<FountainPolicy>

    // ---- M8: Face Tracker & Rotation Estimator ----
    /** Phase modulo a quarter turn, and blur, of one face patch from a single frame. The decoder resolves the quarter-turn. */
    suspend fun estimateFaceOrientation(patch: Bitmap): ProtonpResult<FaceOrientation>

    /** Not implemented: tracking of identities, bounding boxes and visibility is not modelled. */
    suspend fun trackRotatingMass(
        recentFrames: List<Bitmap>,
        previousState: FaceTrackState?,
    ): ProtonpResult<FaceTrackState>

    // ---- M9: Motion Deblurrer ----
    suspend fun deblurFace(
        faceFrame: Bitmap,
        estimatedAngularVelocityRadPerSec: Float,
        shutterNanos: Long,
    ): ProtonpResult<DeblurResult>

    // ---- M10: Motor Synchroniser (policy inference only) ----
    suspend fun suggestRotationHz(
        cameraFps: Float,
        currentDecodeRate: Float,
        currentBlurSigmaPx: Float,
    ): ProtonpResult<Float>

    // ---- M11: Channel State Estimator ----
    suspend fun updateChannelState(
        features: ChannelFeatureVector,
        history: List<ChannelState>,
    ): ProtonpResult<ChannelState>

    // ---- M12: Print Defect Inspector ----
    suspend fun inspectPrintedMosaic(page: Bitmap): ProtonpResult<PrintDefectReport>

    // ---- M13: Synthetic Channel Generator (training/QA only) ----
    suspend fun synthesizeChannelSample(
        cleanTile: Bitmap,
        targetBlurSigmaPx: Float,
        targetColorShiftDelta: Float,
        targetNoiseDb: Float,
    ): ProtonpResult<Bitmap>

    // ---- Utility ----
    suspend fun releaseAll()
}

/**
 * A single calibration pilot patch with its intended CIELAB coordinate.
 * The receiver knows what the sender printed/displayed; the calibrator
 * learns the transform from received to intended.
 */
data class ChromaticPilot(
    val intendedL: Float,
    val intendedA: Float,
    val intendedB: Float,
    val receivedR: Int,
    val receivedG: Int,
    val receivedB: Int,
)

/**
 * Output of M4. [transformMatrix] is a 3×4 affine matrix in CIELAB
 * (row-major, 12 floats) plus a bias row. Apply as:
 *   labOut = transformMatrix * [L, a, b, 1]^T
 */
data class ChromaticCalibration(
    val transformMatrix: FloatArray,
    val residualDeltaE00: Float,
    val activeColorCount: Int,
) {
    init {
        require(transformMatrix.size == 12) { "Expected 3x4 affine matrix" }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ChromaticCalibration) return false
        return transformMatrix.contentEquals(other.transformMatrix) &&
            residualDeltaE00 == other.residualDeltaE00 &&
            activeColorCount == other.activeColorCount
    }

    override fun hashCode(): Int {
        var result = transformMatrix.contentHashCode()
        result = 31 * result + residualDeltaE00.hashCode()
        result = 31 * result + activeColorCount
        return result
    }
}

/**
 * Input features for M11. Produced by the capture pipeline from the
 * last N frames: blur estimate, colour residual, SNR proxy, erasure rate.
 */
data class ChannelFeatureVector(
    val blurSigmaPx: Float,
    val colorResidualDeltaE00: Float,
    val snrProxyDb: Float,
    val recentErasureRate: Float,
    val recentDecodeRate: Float,
    val captureFps: Float,
    val perspectiveAngleDeg: Float,
    val frameTimestampNanos: Long,
)
