package com.protonp.ot.capture

import android.content.Context
import android.graphics.Bitmap
import com.protonp.ot.BuildConfig
import com.protonp.ot.codec.CodecBridge
import com.protonp.ot.core.ProtonpConstants
import com.protonp.ot.core.ProtonpError
import com.protonp.ot.core.ProtonpLogger
import com.protonp.ot.core.ProtonpNativeLibrary
import com.protonp.ot.core.ProtonpResult
import com.protonp.ot.ml.ChannelFeatureVector
import com.protonp.ot.data.model.DecodedTile
import com.protonp.ot.data.model.FrameData
import com.protonp.ot.ml.MlBridge
import com.protonp.ot.ml.model.DecodabilityScore
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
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
class ProtonpFrameAnalyzer @Inject constructor(
    private val mlBridge: MlBridge,
    private val codec: CodecBridge,
    private val frameConverter: FrameConverter,
    private val rollingShutter: RollingShutterEstimator,
    private val logger: ProtonpLogger,
    @ApplicationContext private val context: Context, // TEMP-CAL: frame dump, remove before commit
) : FrameAnalyzer {

    private val decoderSemaphore = Semaphore(ProtonpConstants.MAX_CONCURRENT_DECODERS)

    /** Reused RGBA buffer for the native photo decoder; see [analyzePhoto]. */
    private var rgbaScratch = ByteArray(0)

    private var lastDumpMillis = 0L // TEMP-CAL

    @Volatile
    private var tileSink: TileSink? = null

    fun setTileSink(sink: TileSink?) {
        tileSink = sink
    }

    override suspend fun analyze(frame: FrameData): ProtonpResult<FrameAnalysisResult> =
        runCatching {
            val bitmap = frameConverter.toBitmap(frame.imageProxy, frame.rotationDegrees)
            try {
                if (ProtonpNativeLibrary.isAvailable) {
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
            onSuccess = { ProtonpResult.Success(it) },
            onFailure = { t ->
                logger.e(TAG, "Frame analysis failed: ${t.message}", t)
                ProtonpResult.Failure(
                    ProtonpError.Unexpected(t.message ?: t.javaClass.simpleName),
                    t,
                )
            },
        )

    /**
     * Reads the tile in the frame with the native photo decoder. That path needs
     * no models, so it runs whenever the native core loads. The decodability
     * score reports whether a tile was read.
     */
    private suspend fun analyzePhoto(frame: FrameData, bitmap: android.graphics.Bitmap): FrameAnalysisResult {
        // Frames arrive one at a time on the analyzer thread, so one scratch
        // buffer serves every frame. Allocating a new one per frame would churn
        // tens of megabytes at 4K.
        if (rgbaScratch.size != bitmap.byteCount) rgbaScratch = ByteArray(bitmap.byteCount)
        bitmap.copyPixelsToBuffer(ByteBuffer.wrap(rgbaScratch))
        val startedNanos = System.nanoTime()
        val packet = codec.decodePhotoTile(rgbaScratch, bitmap.width, bitmap.height)
        val elapsedMs = (System.nanoTime() - startedNanos) / 1_000_000
        val outcome = if (packet != null) "tile read" else "no tile"
        logger.d(TAG, "Photo decode ${bitmap.width}x${bitmap.height} in $elapsedMs ms: $outcome")
        if (packet == null) dumpFrameIfDue(bitmap) // TEMP-CAL
        val decoded = packet?.let {
            DecodedTile(
                tileId = 0,
                packetBytes = it,
                symbolConfidence = 1f,
                wasErrorCorrected = false,
                capturedAtEpochMs = System.currentTimeMillis(),
            )
        }
        val decodability = DecodabilityScore(
            score = if (decoded != null) 1f else 0f,
            blurEstimateSigmaPx = 0f,
            contrastEstimate = 0f,
            occlusionEstimate = 0f,
        )
        decoded?.let { tileSink?.onTileDecoded(it) }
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

    // TEMP-CAL: writes an unreadable frame to the app cache every 5 s, for calibration.
    // Debug builds only. Release builds return before any file is written.
    private fun dumpFrameIfDue(bitmap: Bitmap) {
        if (!BuildConfig.DEBUG) return
        val now = System.currentTimeMillis()
        if (now - lastDumpMillis < 5_000L) return
        lastDumpMillis = now
        runCatching {
            File(context.cacheDir, "debug-frame.png").outputStream().use {
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
            }
        }
    }

    /**
     * Processes a single detection. Returns null when any stage fails;
     * failures are counted as erasures by the caller.
     */
    private suspend fun processTile(
        frame: android.graphics.Bitmap,
        detection: com.protonp.ot.ml.model.AperiodicTileDetection,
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
        decodability: com.protonp.ot.ml.model.DecodabilityScore,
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
        private const val TAG = "ProtonpFrameAnalyzer"

        /** Parity-check matrix index reserved for payload tiles. */
        const val PAYLOAD_PCM_ID = 1

        /**
         * Below this entropy the soft-symbol distribution is sharp enough
         * that the inner decoder almost certainly corrected something.
         * This is a heuristic for telemetry, not a correctness signal.
         */
        const val ERROR_CORRECTION_ENTROPY_THRESHOLD = 0.35f
    }
}
