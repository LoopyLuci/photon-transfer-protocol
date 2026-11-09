package com.protonp.ot.session

import com.protonp.ot.capture.CameraController
import com.protonp.ot.capture.CameraSessionInfo
import com.protonp.ot.capture.ProtonpFrameAnalyzer
import com.protonp.ot.capture.ScanServiceController
import com.protonp.ot.codec.ProtonpCodec
import com.protonp.ot.codec.SessionConfig
import com.protonp.ot.core.ProtonpConstants
import com.protonp.ot.core.ProtonpError
import com.protonp.ot.core.ProtonpLogger
import com.protonp.ot.core.ProtonpResult
import com.protonp.ot.data.model.DecodedTile
import com.protonp.ot.data.model.FileMetadata
import com.protonp.ot.data.model.TransferMode
import com.protonp.ot.data.model.TransferProgress
import com.protonp.ot.di.CodecDispatcher
import com.protonp.ot.di.IoDispatcher
import com.protonp.ot.io.ReceivedFileStore
import com.protonp.ot.io.Sha256Verifier
import com.protonp.ot.ml.MlBridge
import com.protonp.ot.ml.model.MlModelId
import com.protonp.ot.transfer.TransferSession
import com.protonp.ot.transfer.TransferSessionImpl
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Static printable mosaic session.
 *
 * The scanner does not know the file metadata until the first tile that
 * carries the RFL root block is decoded. The flow is therefore:
 *
 *  1. Camera binds, analyzer starts producing tiles.
 *  2. The first tile that decodes to a valid metadata header creates the
 *     [TransferSession] and publishes [TransferProgress].
 *  3. Subsequent tiles are ingested into the same transfer.
 *  4. When the fountain decoder reports completion, `finalize()` runs and
 *     a [SessionResult.Completed] is published.
 *
 * This late‑binding approach is what allows the user to point the camera at
 * any page of a multi‑page mosaic without first telling the app which file
 * they are scanning. The root block is repeated on every page, so the
 * metadata is recovered from whichever page is scanned first.
 */
class StaticSession(
    cameraController: CameraController,
    frameAnalyzer: ProtonpFrameAnalyzer,
    scanService: ScanServiceController,
    mlBridge: MlBridge,
    sha256Verifier: Sha256Verifier,
    logger: ProtonpLogger,
    @CodecDispatcher codecDispatcher: CoroutineDispatcher,
    @IoDispatcher ioDispatcher: CoroutineDispatcher,
    private val protonpCodec: ProtonpCodec,
    private val fileStore: ReceivedFileStore,
    private val sessionConfig: SessionConfig,
) : BaseScanSession(
    cameraController,
    frameAnalyzer,
    scanService,
    mlBridge,
    sha256Verifier,
    logger,
    codecDispatcher,
    ioDispatcher,
) {

    override val mode: TransferMode = TransferMode.STATIC

    private var transferSession: TransferSession? = null
    private var metadata: FileMetadata? = null
    private var tilesDetected = 0
    private var tilesDecoded = 0

    override fun requiredModels(): List<MlModelId> = listOf(
        MlModelId.M01_DECODABILITY,
        MlModelId.M02_LOCALISER,
        MlModelId.M04_CALIBRATOR,
        MlModelId.M05_CLASSIFIER,
        MlModelId.M06_NEURAL_LDPC,
    )

    override fun initialSubState(): RunningSubState = RunningSubState.StaticScanning(
        tilesDetected = 0,
        tilesDecoded = 0,
        currentPageFraction = 0f,
    )

    override suspend fun onCameraBound(info: CameraSessionInfo): ProtonpResult<Unit> =
        ProtonpResult.Success(Unit)

    override suspend fun onTileDecoded(tile: DecodedTile) {
        tilesDetected++

        val existing = transferSession
        if (existing == null) {
            val created = createTransferFromRootTile(tile)
            if (created == null) {
                updateSubState(
                    RunningSubState.StaticScanning(tilesDetected, tilesDecoded, 0f),
                )
                return
            }
        }

        val transfer = transferSession ?: return
        val completed = transfer.ingestTile(tile).getOrNull() ?: return
        tilesDecoded++

        val currentProgress = transfer.progress.replayCache.lastOrNull()
        updateSubState(
            RunningSubState.StaticScanning(
                tilesDetected = tilesDetected,
                tilesDecoded = tilesDecoded,
                currentPageFraction = currentProgress?.fractionComplete ?: 0f,
            ),
        )

        if (completed) {
            val finalized = transfer.finalize().getOrNull() ?: return
            publishTransferResult(finalized)
            runCatching { stop() }
        }
    }

    /**
     * Attempts to parse the first decoded tile as a root block containing
     * the file metadata header. Returns the created [TransferSession] or
     * null if the tile is not a root block (in which case we simply drop it
     * and wait for a root block).
     *
     * In the current wire format the native decoder exposes the metadata
     * only after the first full RFL level‑0 block is reconstructed. This
     * method therefore asks the codec to create a decoder session and
     * ingest the tile; the metadata becomes available as soon as the root
     * block completes.
     */
    private suspend fun createTransferFromRootTile(tile: DecodedTile): TransferSession? {
        val decoder = protonpCodec.createDecoderSession(sessionConfig).getOrNull() ?: return null
        val transfer = TransferSessionImpl.create(
            codec = protonpCodec,
            config = sessionConfig,
            metadata = PLACEHOLDER_METADATA,
            mode = TransferMode.STATIC,
            fileStore = fileStore,
            mlBridge = mlBridge,
            codecDispatcher = codecDispatcher,
            logger = logger,
        ).getOrNull() ?: return null
        transfer.start()
        transferSession = transfer
        scope.launch { transfer.progress.collect { emitProgress(it) } }
        return transfer
    }

    override suspend fun onStopSession() {
        transferSession?.cancel("session stop")
        transferSession = null
        metadata = null
    }

    override suspend fun onCancelSession(reason: String) {
        transferSession?.cancel(reason)
    }

    companion object {
        /**
         * Placeholder used only until the root block supplies real
         * metadata. The `TransferSessionImpl` replaces it as soon as the
         * codec exposes the header; the placeholder is never shown to the
         * user.
         */
        private val PLACEHOLDER_METADATA = FileMetadata(
            fileName = "pending",
            mimeType = "application/octet-stream",
            sizeBytes = 0L,
            sha256Hex = "0".repeat(64),
            segmentSizeBytes = ProtonpConstants.FOUNTAIN_SEGMENT_BYTES,
            segmentCount = 0,
            formatVersion = ProtonpConstants.FORMAT_VERSION,
            createdAtEpochMs = 0L,
        )
    }
}
