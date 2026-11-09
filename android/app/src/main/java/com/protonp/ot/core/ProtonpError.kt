package com.protonp.ot.core

/**
 * Exhaustive error taxonomy. Every layer returns one of these rather than
 * raw exceptions so the UI can render an actionable message and analytics
 * can bucket failures consistently.
 */
sealed class ProtonpError(val userMessage: String, val code: String) {

    // ---- Camera / capture ----
    data object CameraPermissionDenied :
        ProtonpError("Camera permission is required to scan.", "CAM_PERM")

    data object CameraUnavailable :
        ProtonpError("Camera is not available or in use by another app.", "CAM_UNAVAIL")

    data class CameraInitializationFailed(val detail: String) :
        ProtonpError("Camera failed to start: $detail", "CAM_INIT")

    data class CameraFrameDropped(val count: Long) :
        ProtonpError("$count frames were dropped by the camera.", "CAM_DROP")

    // ---- Codec / symbol ----
    data object NativeLibraryMissing :
        ProtonpError("PROTONP native core is missing from this build.", "CODEC_NATIVE")

    data class CodecInitializationFailed(val detail: String) :
        ProtonpError("Codec initialisation failed: $detail", "CODEC_INIT")

    data class InvalidTile(val reason: String) :
        ProtonpError("A code tile could not be decoded: $reason", "CODEC_TILE")

    data class UnsupportedSymbolVersion(val version: Int) :
        ProtonpError("This code uses a newer PROTONP format (v$version).", "CODEC_VERSION")

    data object NoTilesDetected :
        ProtonpError("No PROTONP code was detected in the frame.", "CODEC_NOTILES")

    // ---- Fountain / transfer ----
    data class FountainDecodeFailed(val reason: String) :
        ProtonpError("Fountain decoding stalled: $reason", "FNT_STALL")

    data class IntegrityMismatch(val expectedSha256: String, val actualSha256: String) :
        ProtonpError(
            "File integrity check failed. The transfer was corrupted and discarded.",
            "FNT_HASH"
        )

    data class InsufficientPackets(val collected: Int, val required: Int) :
        ProtonpError(
            "Collected $collected of $required packets. Keep scanning.",
            "FNT_PACKETS"
        )

    data object TransferCancelled :
        ProtonpError("Transfer was cancelled.", "FNT_CANCEL")

    // ---- I/O ----
    data class FileReadFailed(val detail: String) :
        ProtonpError("Could not read the source file: $detail", "IO_READ")

    data class FileWriteFailed(val detail: String) :
        ProtonpError("Could not write the received file: $detail", "IO_WRITE")

    data object InsufficientStorage :
        ProtonpError("Not enough free storage for this transfer.", "IO_STORAGE")

    // ---- Motor / kinetic ----
    data object BluetoothUnavailable :
        ProtonpError("Bluetooth is required to control the rotating mass.", "MOTOR_BT")

    data class MotorConnectionFailed(val detail: String) :
        ProtonpError("Could not connect to the rotating mass: $detail", "MOTOR_CONN")

    data class MotorCommandFailed(val detail: String) :
        ProtonpError("Motor command failed: $detail", "MOTOR_CMD")

    // ---- ML ----
    data class ModelLoadFailed(val modelId: String, val detail: String) :
        ProtonpError("AI model '$modelId' failed to load: $detail", "ML_LOAD")

    data class ModelInferenceFailed(val modelId: String, val detail: String) :
        ProtonpError("AI model '$modelId' inference error: $detail", "ML_INFER")

    // ---- UI / flow ----
    data object UserAborted :
        ProtonpError("Operation cancelled by the user.", "USER_ABORT")

    data class Unexpected(val detail: String) :
        ProtonpError("Unexpected error: $detail", "UNEXPECTED")
}
