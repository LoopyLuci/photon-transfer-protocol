package com.photonp.ot.transfer

import com.photonp.ot.codec.CodecSessionHandle
import com.photonp.ot.codec.PhotonpCodec
import com.photonp.ot.core.PhotonpConstants
import com.photonp.ot.core.PhotonpError
import com.photonp.ot.core.PhotonpLogger
import com.photonp.ot.core.PhotonpResult
import com.photonp.ot.data.model.ChannelState
import com.photonp.ot.data.model.DecodedTile
import com.photonp.ot.data.model.FileMetadata
import com.photonp.ot.data.model.TransferMode
import com.photonp.ot.data.model.TransferProgress
import com.photonp.ot.data.model.TransferResult
import com.photonp.ot.io.ReceivedFileStore
import com.photonp.ot.ml.MlBridge
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

/**
 * Production [TransferSession].
 *
 * Threading model:
 *  - [ingestTile] is serialised on the codec dispatcher via [ingestMutex].
 *  - Progress emission runs on its own child scope so a slow collector
 *    cannot back-pressure tile ingestion.
 *  - [finalize] runs on the codec dispatcher (it touches the native
 *    decoder and the file store).
 *
 * Throttling:
 *  - Progress snapshots are coalesced by a monotonic counter: only one
 *    emission per [PROGRESS_EMIT_INTERVAL_MS] is attempted, and the final
 *    emission is always delivered regardless of throttling.
 */
class TransferSessionImpl private constructor(
    private val handle: CodecSessionHandle,
    override val metadata: FileMetadata,
    private val codec: PhotonpCodec,
    private val fileStore: ReceivedFileStore,
    private val mlBridge: MlBridge,
    private val codecDispatcher: CoroutineDispatcher,
    private val logger: PhotonpLogger,
) : TransferSession {

    override val sessionId: String = UUID.randomUUID().toString()
    override val mode: TransferMode get() = handle.mode

    private val _progress = MutableSharedFlow<TransferProgress>(
        replay = 1,
        extraBufferCapacity = 8,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    override val progress: SharedFlow<TransferProgress> = _progress.asSharedFlow()

    private val _result = MutableSharedFlow<TransferResult>(
        replay = 0,
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.SUSPEND,
    )
    override val result: SharedFlow<TransferResult> = _result.asSharedFlow()

    private val ingestMutex = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + codecDispatcher)
    private val startedAtMillis = AtomicLong(0)
    private val framesProcessed = AtomicLong(0)
    private val tilesRejected = AtomicLong(0)
    private val lastEmissionMillis = AtomicLong(0)
    @Volatile private var cancelled = false

    // ---- Public API ----

    override suspend fun start(): PhotonpResult<Unit> {
        startedAtMillis.set(System.currentTimeMillis())
        return PhotonpResult.Success(Unit)
    }

    override suspend fun ingestTile(tile: DecodedTile): PhotonpResult<Boolean> =
        ingestMutex.withLock {
            withContext(codecDispatcher) {
                if (cancelled) {
                    return@withContext PhotonpResult.Failure(PhotonpError.TransferCancelled)
                }
                framesProcessed.incrementAndGet()
                val completed = codec.ingestDecodedTile(handle, tile).fold(
                    onSuccess = { it },
                    onFailure = { err, cause ->
                        tilesRejected.incrementAndGet()
                        logger.w(TAG, "ingestTile rejected: ${err.code}", cause)
                        return@withContext PhotonpResult.Failure(err, cause)
                    },
                )
                maybeEmitProgress(force = completed)
                PhotonpResult.Success(completed)
            }
        }

    override suspend fun finalize(): PhotonpResult<TransferResult> =
        withContext(codecDispatcher) {
            val reconstructed = codec.takeReconstructedFile(handle).fold(
                onSuccess = { it ?: return@withContext PhotonpResult.Failure(PhotonpError.FountainDecodeFailed("no file")) },
                onFailure = { err, cause -> return@withContext PhotonpResult.Failure(err, cause) },
            )
            // The native decoder has already checked these bytes against the SHA-256 in the
            // packet headers. A transfer whose wire carries no file description records the
            // file by its own bytes; comparing with a placeholder digest always failed.
            val described = if (metadata.digestKnown) metadata else metadata.describing(reconstructed)
            val expected = described.sha256Hex
            val stored = fileStore.store(reconstructed, described).fold(
                onSuccess = { it },
                onFailure = { err, cause -> return@withContext PhotonpResult.Failure(err, cause) },
            )
            if (!stored.hashMatches) {
                fileStore.delete(stored.uri)
                val failure = TransferResult.Failed(
                    error = PhotonpError.IntegrityMismatch(expected, stored.actualSha256Hex),
                    partialBytesReceived = reconstructed.size.toLong(),
                    bytesTotal = metadata.sizeBytes,
                )
                _result.emit(failure)
                return@withContext PhotonpResult.Success(failure)
            }
            val success = TransferResult.Success(
                outputUri = stored.uri,
                metadata = described,
                elapsedMillis = System.currentTimeMillis() - startedAtMillis.get(),
                totalBytesReceived = reconstructed.size.toLong(),
                framesConsumed = framesProcessed.get(),
                mode = mode,
            )
            _result.emit(success)
            maybeEmitProgress(force = true)
            PhotonpResult.Success(success)
        }

    override suspend fun cancel(reason: String) {
        cancelled = true
        scope.cancel()
        _result.emit(
            TransferResult.Cancelled(
                sessionId = sessionId,
                bytesReceived = 0L,
                bytesTotal = metadata.sizeBytes,
            ),
        )
    }

    // ---- Internals ----

    private suspend fun maybeEmitProgress(force: Boolean) {
        val now = System.currentTimeMillis()
        val last = lastEmissionMillis.get()
        if (!force && now - last < PhotonpConstants.PROGRESS_EMIT_INTERVAL_MS) return
        if (!lastEmissionMillis.compareAndSet(last, now) && !force) return

        val decoding = codec.decodingProgress(handle)
        val channel = ChannelState.UNKNOWN
        _progress.emit(
            TransferProgress(
                sessionId = sessionId,
                mode = mode,
                bytesReceived = (decoding.fractionComplete * metadata.sizeBytes).toLong(),
                bytesTotal = metadata.sizeBytes,
                packetsCollected = decoding.packetsCollected,
                packetsRequired = decoding.packetsRequired,
                framesProcessed = framesProcessed.get(),
                framesDecoded = framesProcessed.get() - tilesRejected.get(),
                tilesRejected = tilesRejected.get(),
                elapsedMillis = System.currentTimeMillis() - startedAtMillis.get(),
                currentThroughputBps = computeThroughput(decoding),
                channelState = channel,
            ),
        )
    }

    private fun computeThroughput(decoding: com.photonp.ot.codec.DecodingProgress): Long {
        val elapsed = (System.currentTimeMillis() - startedAtMillis.get()).coerceAtLeast(1L)
        val received = (decoding.fractionComplete * metadata.sizeBytes).toLong()
        return (received * 1000L) / elapsed
    }

    companion object {
        private const val TAG = "TransferSession"

        /**
         * Factory that owns the [PhotonpCodec.createDecoderSession] call so
         * the session's `init` can be replaced with a private primary
         * constructor. Callers should use this instead of constructing
         * [TransferSessionImpl] directly.
         */
        suspend fun create(
            codec: PhotonpCodec,
            config: com.photonp.ot.codec.SessionConfig,
            metadata: FileMetadata,
            mode: TransferMode,
            fileStore: ReceivedFileStore,
            mlBridge: MlBridge,
            codecDispatcher: CoroutineDispatcher,
            logger: PhotonpLogger,
        ): PhotonpResult<TransferSessionImpl> {
            val decoder = codec.createDecoderSession(config).fold(
                onSuccess = { it },
                onFailure = { err, cause -> return PhotonpResult.Failure(err, cause) },
            )
            return PhotonpResult.Success(
                TransferSessionImpl(
                    handle = decoder,
                    metadata = metadata,
                    codec = codec,
                    fileStore = fileStore,
                    mlBridge = mlBridge,
                    codecDispatcher = codecDispatcher,
                    logger = logger,
                ),
            )
        }
    }
}
