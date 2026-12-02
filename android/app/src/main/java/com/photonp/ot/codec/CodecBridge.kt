package com.photonp.ot.codec

import com.photonp.ot.data.model.FountainPacket
import com.photonp.ot.ml.model.SoftSymbolProbabilities

/**
 * Thin JNI surface into the Rust codec core (`libphotonp_core.so`).
 *
 * Every method here has a 1:1 counterpart in `core/src/jni/codec.rs`. The
 * contract is intentionally minimal: Kotlin does not know about Spectre
 * tiles, GF(64) arithmetic, or RaptorQ precode matrices. It only knows
 * opaque handles and byte arrays.
 *
 * Lifecycle:
 *  - [createEncoder] returns a handle that must be released with
 *    [releaseEncoder] when the session ends.
 *  - [createDecoder] returns a handle that must be released with
 *    [releaseDecoder].
 *  - Handles are **not** thread-safe. Callers must serialise access per
 *    handle (the codec dispatcher in Batch 2 provides this).
 */
interface CodecBridge {

    // ---- Lifecycle ----
    fun nativeVersion(): String
    fun createEncoder(sessionConfig: SessionConfig): Long
    fun releaseEncoder(handle: Long)
    fun createDecoder(sessionConfig: SessionConfig): Long
    fun releaseDecoder(handle: Long)

    // ---- Encoding (sender side) ----
    /**
     * Encode [fileBytes] into a stream of fountain-coded tiles.
     * Returns tile count; tiles are retrieved with [nextEncodedTile].
     * Call repeatedly until [isEncodingComplete] returns true.
     */
    fun beginEncoding(handle: Long, fileBytes: ByteArray, metadataHeader: ByteArray): Int
    fun nextEncodedTile(handle: Long): EncodedTileBytes?
    fun isEncodingComplete(handle: Long): Boolean

    // ---- Decoding (receiver side) ----
    /**
     * Feed a decoded tile's packet bytes into the fountain decoder.
     * Returns true if the file has been fully reconstructed and is
     * available via [takeReconstructedFile].
     */
    fun ingestPacket(handle: Long, packetBytes: ByteArray): Boolean

    /**
     * Reads the tile in an RGBA photo of a screen and returns the packet it
     * carries, or null when the photo holds no readable tile.
     */
    fun decodePhotoTile(rgba: ByteArray, width: Int, height: Int): ByteArray?

    /**
     * Reads the tile in an RGBA photo with the M5 classifier first, and with the
     * deterministic reader when the classifier does not read it. Every result is
     * checked by SHA-256 before it is returned. [classifierHandle] comes from
     * [com.photonp.ot.ml.MlBridge.withSymbolClassifier]; it is 0 when M5 is not
     * loaded, and then only the deterministic reader runs. The two budgets are the
     * time the classifier and the whole search may take, in milliseconds; a negative
     * value keeps the core's default. Returns the packet, or null when no tile is read.
     */
    fun decodePhotoTileMl(
        classifierHandle: Long,
        rgba: ByteArray,
        width: Int,
        height: Int,
        classifierBudgetMs: Long,
        searchBudgetMs: Long,
    ): ByteArray?

    /** Photos read since the process started: `[classifier, deterministic, unread]`. */
    fun photoDecodeCounters(): LongArray
    fun takeReconstructedFile(handle: Long): ByteArray?
    fun packetsCollected(handle: Long): Int
    fun packetsRequired(handle: Long): Int

    /** Applies a degree distribution and overhead target to later tiles. Idempotent per session. */
    fun reconfigurePolicy(handle: Long, distributionId: Int, targetOverhead: Float)

    // ---- Inner code (NB-LDPC) ----
    /**
     * Encode a fountain packet into GF(q) symbols using the HAP-MLC
     * partition tree. Returns a flat array of symbol indices.
     */
    fun encodeSymbols(handle: Long, packetBytes: ByteArray): IntArray

    /**
     * Decode soft symbol probabilities into packet bytes using the
     * configured NB-LDPC parity-check matrix.
     */
    fun decodeSymbols(handle: Long, softSymbols: SoftSymbolProbabilities): ByteArray

    // ---- RaptorQ specific ----
    /**
     * Returns the RaptorQ source-block parameters for a given payload size.
     * The Kotlin side uses this to size segments and compute overhead.
     */
    fun raptorQParams(payloadBytes: Long, symbolBytes: Int): RaptorQParams

    // ---- Diagnostics ----
    fun lastErrorCode(handle: Long): Int
    fun lastErrorMessage(handle: Long): String
}
