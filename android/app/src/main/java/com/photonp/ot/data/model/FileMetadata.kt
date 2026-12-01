package com.photonp.ot.data.model

import kotlinx.serialization.Serializable
import java.security.MessageDigest

/**
 * Immutable description of a payload being sent or received.
 *
 * This header travels in the fountain code's root block (RFL level 0) so the
 * receiver can display progress, validate SHA-256, and reconstruct the file
 * even before any payload blocks are decoded.
 */
@Serializable
data class FileMetadata(
    val fileName: String,
    val mimeType: String,
    val sizeBytes: Long,
    val sha256Hex: String,
    val segmentSizeBytes: Int,
    val segmentCount: Int,
    val formatVersion: Int,
    val createdAtEpochMs: Long,
    val appPackageName: String? = null,  // for APK payloads
    val appVersionName: String? = null,
) {
    init {
        require(sizeBytes >= 0) { "sizeBytes must be non-negative" }
        require(segmentCount >= 0) { "segmentCount must be non-negative" }
        require(sha256Hex.length == 64) { "sha256Hex must be 64 hex chars" }
    }

    val totalPacketsRequired: Int
        get() = ((segmentCount * segmentSizeBytes).toDouble() * 1.0)
            .toInt() + segmentCount  // 1 metadata packet per segment minimum

    /** False while the transfer has not described the file, so [sha256Hex] is [UNKNOWN_SHA256_HEX]. */
    val digestKnown: Boolean
        get() = sha256Hex != UNKNOWN_SHA256_HEX

    /**
     * This record with the parts the wire does not carry filled in from the received [content]:
     * a generic name, and the size and SHA-256 of those bytes. The native decoder has already
     * checked the bytes against the packet headers, so call this only when [digestKnown] is false.
     */
    fun describing(content: ByteArray): FileMetadata = copy(
        fileName = "transfer.bin",
        sizeBytes = content.size.toLong(),
        sha256Hex = MessageDigest.getInstance("SHA-256").digest(content)
            .joinToString(separator = "") { "%02x".format(it) },
    )

    companion object {
        /** The digest of a transfer whose file is not described yet. */
        val UNKNOWN_SHA256_HEX: String = "0".repeat(64)
    }
}
