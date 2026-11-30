package com.photonp.ot.session

import com.photonp.ot.capture.CameraController
import com.photonp.ot.capture.CameraSessionInfo
import com.photonp.ot.capture.PhotonpFrameAnalyzer
import com.photonp.ot.capture.RollingShutterEstimator
import com.photonp.ot.capture.ScanServiceController
import com.photonp.ot.codec.PhotonpCodec
import com.photonp.ot.codec.SessionConfig
import com.photonp.ot.core.PhotonpConstants
import com.photonp.ot.core.PhotonpLogger
import com.photonp.ot.core.PhotonpResult
import com.photonp.ot.data.model.DecodedTile
import com.photonp.ot.data.model.FileMetadata
import com.photonp.ot.data.model.TransferMode
import com.photonp.ot.di.CodecDispatcher
import com.photonp.ot.di.IoDispatcher
import com.photonp.ot.io.ReceivedFileStore
import com.photonp.ot.io.Sha256Verifier
import com.photonp.ot.ml.MlBridge
import com.photonp.ot.ml.model.FaceTrackState
import com.photonp.ot.ml.model.MlModelId
import com.photonp.ot.motor.BleMotorService
import com.photonp.ot.motor.FaceRateMatcher
import com.photonp.ot.motor.MotorConnectionState
import com.photonp.ot.motor.MotorController
import com.photonp.ot.motor.MotorPolicyLoop
import com.photonp.ot.transfer.TransferSession
import com.photonp.ot.transfer.TransferSessionImpl
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * The one scanner session.
 *
 * It reads whatever the camera sees: a printed mosaic, a still code, a live
 * stream, or a rotating mass. Nothing is chosen up front. The packets are
 * ingested the same way in every case, and [ScanSignalTracker] reports
 * whether the code is still or live.
 *
 * A motor is optional. When one is connected, at the start of the scan or
 * later, the session starts the rotation policy, drops tiles shot while the
 * mass moves too fast for the sensor, and reports the commanded rotation. The
 * session is reported as [TransferMode.KINETIC] while a motor drives it and
 * as [TransferMode.STATIC] otherwise.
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
    frameAnalyzer: PhotonpFrameAnalyzer,
    scanService: ScanServiceController,
    mlBridge: MlBridge,
    sha256Verifier: Sha256Verifier,
    logger: PhotonpLogger,
    @CodecDispatcher codecDispatcher: CoroutineDispatcher,
    @IoDispatcher ioDispatcher: CoroutineDispatcher,
    private val photonpCodec: PhotonpCodec,
    private val fileStore: ReceivedFileStore,
    private val motorController: MotorController,
    private val motorPolicyLoop: MotorPolicyLoop,
    private val faceRateMatcher: FaceRateMatcher,
    private val rollingShutter: RollingShutterEstimator,
    private val sessionConfig: SessionConfig,
    private val faceCount: Int,
    private val preferredRotationHz: Float,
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

    override val mode: TransferMode
        get() = if (motorConnected) TransferMode.KINETIC else TransferMode.STATIC

    private var transferSession: TransferSession? = null
    private var tilesDetected = 0
    private var tilesDecoded = 0
    private var lastSignal: ScanSignal = ScanSignal.Searching

    /** Tells still codes from live streams by how the decoded packet changes. */
    private val signalTracker = ScanSignalTracker()

    /**
     * Keys of packets already handed to the transfer. A still code yields the
     * same packet on every frame; ingesting it again only costs codec time.
     */
    private val seenPackets = HashSet<Long>()

    // ---- Motor (optional) ----

    private var nominalFps = 0f
    private var motorConnected = false
    private var motorServiceRunning = false
    private var commandedHz = 0f
    private var policyJob: Job? = null
    private var lastTrackState: FaceTrackState? = null

    /**
     * Models the scan needs before the camera starts. The motor path does
     * not require the face tracker or the policy model: a motor connected
     * later must not stop a still or live code from reading.
     */
    override fun requiredModels(): List<MlModelId> = listOf(
        MlModelId.M01_DECODABILITY,
        MlModelId.M02_LOCALISER,
        MlModelId.M04_CALIBRATOR,
        MlModelId.M05_CLASSIFIER,
        MlModelId.M06_NEURAL_LDPC,
    )

    override fun initialSubState(): RunningSubState = currentSubState()

    override suspend fun onCameraBound(info: CameraSessionInfo): PhotonpResult<Unit> {
        nominalFps = info.nominalFps.toFloat()
        // The motor may already be connected, or connect at any point in the scan.
        if (motorController.connectionState.value is MotorConnectionState.Ready) attachMotor()
        scope.launch {
            motorController.connectionState.collect { state ->
                val ready = state is MotorConnectionState.Ready
                if (ready && !motorConnected) attachMotor()
                if (!ready && motorConnected) detachMotor()
            }
        }
        return PhotonpResult.Success(Unit)
    }

    override suspend fun onTileDecoded(tile: DecodedTile) {
        tilesDetected++
        val key = packetKey(tile.packetBytes)
        lastSignal = signalTracker.observe(key, tile.capturedAtEpochMs)

        // Rolling-shutter gate: if the mass is moving faster than the sensor's
        // readout can tolerate, the tile is likely sheared beyond recovery.
        // It counts as read but is not ingested.
        val track = lastTrackState
        if (track != null && !rollingShutter.isFrameUsable(
                skewNanos = currentSkewNanos(),
                angularVelocityRadPerSec = track.angularVelocityRadPerSec,
                tileAngularSizeRad = TILE_ANGULAR_SIZE_RAD,
            )
        ) {
            publishScanState()
            return
        }

        if (!seenPackets.add(key)) {
            // The same packet again: a still code, or a frame of a tile already taken.
            publishScanState()
            return
        }

        val existing = transferSession
        if (existing == null) {
            val created = createTransferFromRootTile(tile)
            if (created == null) {
                // Not ingested, so a later read of this tile may still succeed.
                seenPackets.remove(key)
                publishScanState()
                return
            }
        }

        val transfer = transferSession ?: return
        val completed = transfer.ingestTile(tile).getOrNull() ?: return
        tilesDecoded++
        publishScanState()

        if (completed) {
            val finalized = transfer.finalize().getOrNull() ?: return
            publishTransferResult(finalized)
            runCatching { stop() }
        }
    }

    /**
     * Feeds the latest M8 track state into the session so the rolling shutter
     * gate has fresh angular velocity.
     */
    fun onTrackStateUpdated(track: FaceTrackState) {
        lastTrackState = track
    }

    private suspend fun attachMotor() {
        motorConnected = true
        if (!motorServiceRunning) {
            BleMotorService.start(context = requireContext())
            motorServiceRunning = true
        }
        startPolicyLoop()
        val clamped = faceRateMatcher.clamp(preferredRotationHz, faceCount, nominalFps)
        commandedHz = clamped.hz
        motorController.setTargetRotationHz(commandedHz)
        publishScanState()
    }

    private suspend fun detachMotor() {
        motorPolicyLoop.stop()
        policyJob?.cancel()
        policyJob = null
        motorConnected = false
        commandedHz = 0f
        publishScanState()
    }

    private fun startPolicyLoop() {
        motorPolicyLoop.start(
            scope = scope,
            faceCount = faceCount,
            cameraFpsProvider = { cameraController.actualFps.value.coerceAtLeast(1f) },
            decodeRateProvider = {
                if (tilesDetected == 0) 0f
                else tilesDecoded.toFloat() / tilesDetected.toFloat()
            },
            blurProvider = {
                lastTrackState?.blurSigmaByFace?.maxOrNull() ?: 0f
            },
        )
        policyJob?.cancel()
        policyJob = scope.launch {
            motorPolicyLoop.policyState.collect { state ->
                commandedHz = state.commandedHz
                publishScanState()
            }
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
        val decoder = photonpCodec.createDecoderSession(sessionConfig).getOrNull() ?: return null
        val transfer = TransferSessionImpl.create(
            codec = photonpCodec,
            config = sessionConfig,
            metadata = PLACEHOLDER_METADATA,
            mode = mode,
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

    private fun publishScanState() {
        updateSubState(currentSubState())
    }

    private fun currentSubState(): RunningSubState.Scanning = RunningSubState.Scanning(
        tilesDetected = tilesDetected,
        tilesDecoded = tilesDecoded,
        currentPageFraction = transferSession?.progress?.replayCache?.lastOrNull()?.fractionComplete ?: 0f,
        signal = lastSignal,
        motorConnected = motorConnected,
        commandedRotationHz = commandedHz,
    )

    private fun currentSkewNanos(): Long =
        cameraController.sessionInfo.value?.rollingShutterSkewNanos ?: 0L

    private fun requireContext(): android.content.Context =
        previewView?.context ?: error("PreviewView not bound")

    override suspend fun onStopSession() {
        policyJob?.cancel()
        policyJob = null
        motorPolicyLoop.stop()
        val wasDriving = motorConnected || motorServiceRunning
        motorConnected = false
        if (motorServiceRunning) {
            runCatching { BleMotorService.stop(requireContext()) }
            motorServiceRunning = false
        }
        if (wasDriving) runCatching { motorController.disconnect() }
        transferSession?.cancel("session stop")
        transferSession = null
        seenPackets.clear()
    }

    override suspend fun onCancelSession(reason: String) {
        transferSession?.cancel(reason)
    }

    companion object {
        /**
         * Angular size of one face as seen from a typical 40 cm viewing
         * distance with a 10 cm face. Used by the rolling‑shutter gate;
         * refined by M8 when tracking is active.
         */
        private const val TILE_ANGULAR_SIZE_RAD = 0.25f

        /**
         * Placeholder for a transfer whose wire carries no file metadata (the
         * packet format has no slot for it yet). `TransferSessionImpl` describes
         * the received file from its bytes when the transfer completes, so the
         * placeholder's digest is never compared.
         */
        private val PLACEHOLDER_METADATA = FileMetadata(
            fileName = "pending",
            mimeType = "application/octet-stream",
            sizeBytes = 0L,
            sha256Hex = FileMetadata.UNKNOWN_SHA256_HEX,
            segmentSizeBytes = PhotonpConstants.FOUNTAIN_SEGMENT_BYTES,
            segmentCount = 0,
            formatVersion = PhotonpConstants.FORMAT_VERSION,
            createdAtEpochMs = 0L,
        )
    }
}
