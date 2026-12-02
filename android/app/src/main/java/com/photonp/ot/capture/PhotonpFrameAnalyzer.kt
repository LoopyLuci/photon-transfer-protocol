package com.photonp.ot.capture

import android.graphics.Bitmap
import com.photonp.ot.codec.CodecBridge
import com.photonp.ot.core.PhotonpConstants
import com.photonp.ot.core.PhotonpError
import com.photonp.ot.core.PhotonpLogger
import com.photonp.ot.core.PhotonpNativeLibrary
import com.photonp.ot.core.PhotonpResult
import com.photonp.ot.ml.ChannelFeatureVector
import com.photonp.ot.data.model.DecodedTile
import com.photonp.ot.data.model.FrameData
import com.photonp.ot.ml.MlBridge
import com.photonp.ot.ml.model.DecodabilityScore
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.nio.ByteBuffer
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Production frame analyzer.
 *
 * Pipeline per frame:
 *   1. ImageProxy → Bitmap (hardware RGBA path on API 30+).
 *   2. M1 on a 224×224 downscale; reject the frame early if it is not
 *      worth decoding. This is the single largest power saving in the
 *      pipeline.
 *   3. M2 detects Spectre tiles. An empty result is a normal outcome, not
 *      an error.
 *   4. For each tile, bounded by [MAX_CONCURRENT_DECODERS]:
 *        rectify → extract pilots → M4 → M5 → M6 → DecodedTile.
 *   5. Emit each DecodedTile to the [TileSink].
 *
 * The analyzer deliberately does not own a codec session. It produces
 * fountain packets; the session owns the fountain decoder and the
 * SHA-256 verification.
 */
@Singleton
class PhotonpFrameAnalyzer @Inject constructor(
    private val mlBridge: MlBridge,
    private val codec: CodecBridge,
    private val frameConverter: FrameConverter,
    private val rollingShutter: RollingShutterEstimator,
    private val logger: PhotonpLogger,
    private val lastRead: LastReadStore,
    private val debugFrames: DebugFrameStore,
    private val photoBudget: PhotoReadBudget,
) : FrameAnalyzer {

    private val decoderSemaphore = Semaphore(PhotonpConstants.MAX_CONCURRENT_DECODERS)

    /** Reused RGBA buffer for the native photo decoder; see [analyzePhoto]. */
    private var rgbaScratch = ByteArray(0)

    private var lastCounterLogMillis = 0L

    @Volatile
    private var tileSink: TileSink? = null

    fun setTileSink(sink: TileSink?) {
        tileSink = sink
    }

    override suspend fun analyze(frame: FrameData): PhotonpResult<FrameAnalysisResult> =
        runCatching {
            val bitmap = frameConverter.toBitmap(frame.imageProxy, frame.rotationDegrees)
            try {
                if (PhotonpNativeLibrary.isAvailable) {
                    return@runCatching analyzePhoto(frame, bitmap)
                }
                val oracleInput = frameConverter.scaleForOracle(bitmap)
                val decodability = try {
                    mlBridge.scoreDecodability(oracleInput).getOrThrow()
                } finally {
                    if (oracleInput !== bitmap) oracleInput.recycle()
                }

                if (!decodability.isWorthDecoding) {
                    return@runCatching FrameAnalysisResult(
                        decodedTiles = emptyList(),
                        channelFeatures = buildChannelFeatures(frame, decodability, erasureRate = 1f),
                        decodability = decodability,
                        detections = 0,
                    )
                }

                val detections = mlBridge.detectAperiodicTiles(bitmap).getOrThrow()
                if (detections.isEmpty()) {
                    return@runCatching FrameAnalysisResult(
                        decodedTiles = emptyList(),
                        channelFeatures = buildChannelFeatures(frame, decodability, erasureRate = 1f),
                        decodability = decodability,
                        detections = 0,
                    )
                }

                val decoded = coroutineScope {
                    detections.map { detection ->
                        async {
                            decoderSemaphore.withPermit {
                                processTile(bitmap, detection, frame)
                            }
                        }
                    }.awaitAll().filterNotNull()
                }

                decoded.forEach { tile -> tileSink?.onTileDecoded(tile) }

                val erasure = if (detections.isEmpty()) 1f
                else 1f - (decoded.size.toFloat() / detections.size.toFloat())

                FrameAnalysisResult(
                    decodedTiles = decoded,
                    channelFeatures = buildChannelFeatures(frame, decodability, erasure),
                    decodability = decodability,
                    detections = detections.size,
                )
            } finally {
                bitmap.recycle()
            }
        }.fold(
            onSuccess = { PhotonpResult.Success(it) },
            onFailure = { t ->
                logger.e(TAG, "Frame analysis failed: ${t.message}", t)
                PhotonpResult.Failure(
                    PhotonpError.Unexpected(t.message ?: t.javaClass.simpleName),
                    t,
                )
            },
        )

    /**
     * Reads the tile in the frame with M5 first, on every frame, and with the
     * deterministic reader when M5 does not read it. Each result is checked by
     * SHA-256 in the core. M1 scores every frame for telemetry.
     */
    private suspend fun analyzePhoto(frame: FrameData, bitmap: android.graphics.Bitmap): FrameAnalysisResult {
        // Frames arrive one at a time on the analyzer thread, so one scratch
        // buffer serves every frame. Allocating a new one per frame would churn
        // tens of megabytes at 4K.
        if (rgbaScratch.size != bitmap.byteCount) rgbaScratch = ByteArray(bitmap.byteCount)
        bitmap.copyPixelsToBuffer(ByteBuffer.wrap(rgbaScratch))
        val startedNanos = System.nanoTime()
        val packet = mlBridge.withSymbolClassifier { handle ->
            codec.decodePhotoTileMl(
                handle,
                rgbaScratch,
                bitmap.width,
                bitmap.height,
                photoBudget.classifierMs,
                photoBudget.searchMs,
            )
        }
        val elapsedMs = (System.nanoTime() - startedNanos) / 1_000_000
        logCountersIfDue(elapsedMs)
        val decoded = packet?.let {
            DecodedTile(
                tileId = 0,
                packetBytes = it,
                symbolConfidence = 1f,
                wasErrorCorrected = false,
                capturedAtEpochMs = System.currentTimeMillis(),
            )
        }
        val decodability = scoreFrame(bitmap) ?: DecodabilityScore(
            score = if (decoded != null) 1f else 0f,
            blurEstimateSigmaPx = 0f,
            contrastEstimate = 0f,
            occlusionEstimate = 0f,
        )
        // Debug builds keep each frame that was read or missed, so it can be checked on a PC.
        debugFrames.saveReadFrame(
            bitmap,
            System.currentTimeMillis(),
            read = decoded != null,
            elapsedMs = elapsedMs,
        )
        decoded?.let {
            lastRead.markRead(it.capturedAtEpochMs)
            tileSink?.onTileDecoded(it)
        }
        return FrameAnalysisResult(
            decodedTiles = listOfNotNull(decoded),
            channelFeatures = buildChannelFeatures(
                frame,
                decodability,
                erasureRate = if (decoded != null) 0f else 1f,
            ),
            decodability = decodability,
            detections = if (decoded != null) 1 else 0,
        )
    }

    /** M1's decodability score for [bitmap], or null when M1 is not available. */
    private suspend fun scoreFrame(bitmap: Bitmap): DecodabilityScore? {
        val oracleInput = frameConverter.scaleForOracle(bitmap)
        return try {
            mlBridge.scoreDecodability(oracleInput).getOrNull()
        } finally {
            if (oracleInput !== bitmap) oracleInput.recycle()
        }
    }

    /** Logs the photo-read counters, at most every [COUNTER_LOG_INTERVAL_MS]. */
    private fun logCountersIfDue(elapsedMs: Long) {
        val now = System.currentTimeMillis()
        if (now - lastCounterLogMillis < COUNTER_LOG_INTERVAL_MS) return
        lastCounterLogMillis = now
        val counts = codec.photoDecodeCounters()
        logger.i(
            TAG,
            "Photo reads: classifier ${counts[0]}, deterministic ${counts[1]}, " +
                "unread ${counts[2]}; last frame $elapsedMs ms",
        )
    }

    /**
     * Processes a single detection. Returns null when any stage fails;
     * failures are counted as erasures by the caller.
     */
    private suspend fun processTile(
        frame: android.graphics.Bitmap,
        detection: com.photonp.ot.ml.model.AperiodicTileDetection,
        frameData: FrameData,
    ): DecodedTile? {
        val rectified = TileRectifier.rectify(frame, detection)
        return try {
            val pilots = PilotExtractor.extract(rectified)
            val calibration = mlBridge.calibrateChromatic(pilots).getOrNull() ?: return null
            val softSymbols = mlBridge.classifySymbols(rectified, calibration).getOrNull() ?: return null
            val packet = mlBridge.neuralLdpcDecode(softSymbols, PAYLOAD_PCM_ID).getOrNull() ?: return null

            DecodedTile(
                tileId = detection.centroidX.hashCode() * 31 +
                    detection.centroidY.hashCode() * 17 +
                    detection.orientationRadians.hashCode(),
                faceId = null,
                packetBytes = packet,
                symbolConfidence = softSymbols.topSymbolConfidence,
                wasErrorCorrected = softSymbols.entropy < ERROR_CORRECTION_ENTROPY_THRESHOLD,
                capturedAtEpochMs = frameData.timestampNanos / 1_000_000L,
            )
        } catch (t: Throwable) {
            logger.w(TAG, "Tile decode failed: ${t.message}", t)
            null
        } finally {
            rectified.recycle()
        }
    }

    private fun buildChannelFeatures(
        frame: FrameData,
        decodability: com.photonp.ot.ml.model.DecodabilityScore,
        erasureRate: Float,
    ): ChannelFeatureVector = ChannelFeatureVector(
        blurSigmaPx = decodability.blurEstimateSigmaPx,
        colorResidualDeltaE00 = 0f, // populated by the calibrator in Batch 7's session glue
        snrProxyDb = decodability.score * 40f,
        recentErasureRate = erasureRate.coerceIn(0f, 1f),
        recentDecodeRate = (1f - erasureRate).coerceIn(0f, 1f),
        captureFps = frame.estimatedFps,
        perspectiveAngleDeg = 0f,
        frameTimestampNanos = frame.timestampNanos,
    )

    companion object {
        private const val TAG = "PhotonpFrameAnalyzer"

        /** Parity-check matrix index reserved for payload tiles. */
        const val PAYLOAD_PCM_ID = 1

        /**
         * Below this entropy the soft-symbol distribution is sharp enough
         * that the inner decoder almost certainly corrected something.
         * This is a heuristic for telemetry, not a correctness signal.
         */
        const val ERROR_CORRECTION_ENTROPY_THRESHOLD = 0.35f

        /** How often the photo-read counters are logged. */
        const val COUNTER_LOG_INTERVAL_MS = 2_000L
    }
}
