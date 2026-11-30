package com.photonp.ot.ml

import android.graphics.Bitmap
import com.photonp.ot.core.PhotonpResult
import com.photonp.ot.data.model.ChannelState
import com.photonp.ot.data.model.DecodedTile
import com.photonp.ot.data.model.FountainPacket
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

/**
 * Public façade for the PHOTONP cognitive plane.
 *
 * All methods are suspend because every model may need to wait for a
 * LiteRT interpreter compilation, a GPU shader warm-up, or a native
 * ZOI buffer to be mapped. Implementations must be safe to call from
 * multiple coroutines.
 *
 * Return values are always [PhotonpResult] so callers can branch on
 * [com.photonp.ot.core.PhotonpError] without catching exceptions.
 */
interface MlBridge {

    // ---- Lifecycle ----
    suspend fun initialize(): PhotonpResult<Unit>
    fun nativeVersion(): String
    fun listMissingModelAssets(): List<String>
    fun modelStatus(id: MlModelId): ModelStatus

    // ---- M1: Decodability Oracle ----
    suspend fun scoreDecodability(frame: Bitmap): PhotonpResult<DecodabilityScore>

    // ---- M2: Tile Localiser ----
    suspend fun detectAperiodicTiles(frame: Bitmap): PhotonpResult<List<AperiodicTileDetection>>

    // ---- M3: Super-Resolution Restorer ----
    suspend fun restoreTile(
        tile: Bitmap,
        estimatedBlurSigmaPx: Float,
    ): PhotonpResult<SuperResolutionResult>

    // ---- M4: Chromatic Calibrator ----
    suspend fun calibrateChromatic(
        pilotPatches: List<ChromaticPilot>,
    ): PhotonpResult<ChromaticCalibration>

    // ---- M5: Shape–Colour Classifier (ZOI) ----
    suspend fun classifySymbols(
        rectifiedTile: Bitmap,
        calibration: ChromaticCalibration,
    ): PhotonpResult<SoftSymbolGrid>

    /**
     * Runs [block] with the M5 classifier's native handle, or with 0 when M5 is not
     * loaded. The handle stays valid while [block] runs, so [block] may use it
     * but must not keep it.
     */
    fun <T> withSymbolClassifier(block: (Long) -> T): T

    // ---- M6: Neural Inner Decoder (body erasure predictor) ----
    /** Probability that each body byte of the tile is wrong; the decoder flags the doubtful ones. */
    suspend fun predictByteErasures(
        softSymbols: SoftSymbolGrid,
    ): PhotonpResult<ByteErasureEstimate>

    /**
     * Not implemented in this build: payload decoding needs the erasure-aware Reed-Solomon
     * decoder. Use [predictByteErasures] for the erasure order.
     */
    suspend fun neuralLdpcDecode(
        softSymbols: SoftSymbolGrid,
        parityCheckMatrixId: Int,
    ): PhotonpResult<ByteArray>

    // ---- M7: Fountain Degree Optimiser ----
    suspend fun selectFountainPolicy(
        channelState: ChannelState,
        fileSizeBytes: Long,
    ): PhotonpResult<FountainPolicy>

    // ---- M8: Face Tracker & Rotation Estimator ----
    /** Phase modulo a quarter turn, and blur, of one face patch from a single frame. The decoder resolves the quarter-turn. */
    suspend fun estimateFaceOrientation(patch: Bitmap): PhotonpResult<FaceOrientation>

    /** Not implemented: tracking of identities, bounding boxes and visibility is not modelled. */
    suspend fun trackRotatingMass(
        recentFrames: List<Bitmap>,
        previousState: FaceTrackState?,
    ): PhotonpResult<FaceTrackState>

    // ---- M9: Motion Deblurrer ----
    suspend fun deblurFace(
        faceFrame: Bitmap,
        estimatedAngularVelocityRadPerSec: Float,
        shutterNanos: Long,
    ): PhotonpResult<DeblurResult>

    // ---- M10: Motor Synchroniser (policy inference only) ----
    suspend fun suggestRotationHz(
        cameraFps: Float,
        currentDecodeRate: Float,
        currentBlurSigmaPx: Float,
    ): PhotonpResult<Float>

    // ---- M11: Channel State Estimator ----
    suspend fun updateChannelState(
        features: ChannelFeatureVector,
        history: List<ChannelState>,
    ): PhotonpResult<ChannelState>

    // ---- M12: Print Defect Inspector ----
    suspend fun inspectPrintedMosaic(page: Bitmap): PhotonpResult<PrintDefectReport>

    // ---- M13: Synthetic Channel Generator (training/QA only) ----
    suspend fun synthesizeChannelSample(
        cleanTile: Bitmap,
        targetBlurSigmaPx: Float,
        targetColorShiftDelta: Float,
        targetNoiseDb: Float,
    ): PhotonpResult<Bitmap>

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
