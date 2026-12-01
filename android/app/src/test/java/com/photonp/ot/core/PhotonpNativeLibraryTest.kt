package com.photonp.ot.core

import com.photonp.ot.codec.AlphabetMode
import com.photonp.ot.codec.CodecBridgeImpl
import com.photonp.ot.codec.InnerCodeMode
import com.photonp.ot.codec.OuterCodeMode
import com.photonp.ot.codec.PhotonpCodecImpl
import com.photonp.ot.codec.SessionConfig
import com.photonp.ot.data.model.FileMetadata
import com.photonp.ot.data.model.TransferMode
import com.photonp.ot.ml.NativeMlCore
import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.mockk
import kotlinx.coroutines.runBlocking

/**
 * The JVM test runner has no `libphotonp_core`, so the tests that depend on
 * availability run the missing-library path. Native-backed classes must
 * construct without throwing, and codec entry points must return a failure
 * result instead of crashing.
 */
class PhotonpNativeLibraryTest : FreeSpec({

    "constructing native-backed classes never throws" {
        val logger = mockk<PhotonpLogger>(relaxed = true)
        CodecBridgeImpl(logger)
        NativeMlCore()
    }

    "availability and failure message agree" {
        (PhotonpNativeLibrary.failureMessage == null) shouldBe PhotonpNativeLibrary.isAvailable
    }

    "a missing library makes encoder session creation fail with a result" {
        if (!PhotonpNativeLibrary.isAvailable) {
            val logger = mockk<PhotonpLogger>(relaxed = true)
            val codec = PhotonpCodecImpl(CodecBridgeImpl(logger), logger)
            val result = runBlocking {
                codec.createEncoderSession(testMetadata(), TransferMode.STATIC, testConfig())
            }
            result.shouldBeInstanceOf<PhotonpResult.Failure>()
        }
    }

    "a missing library makes decoder session creation fail with a result" {
        if (!PhotonpNativeLibrary.isAvailable) {
            val logger = mockk<PhotonpLogger>(relaxed = true)
            val codec = PhotonpCodecImpl(CodecBridgeImpl(logger), logger)
            val result = runBlocking { codec.createDecoderSession(testConfig()) }
            result.shouldBeInstanceOf<PhotonpResult.Failure>()
        }
    }

    "requireAvailable throws IllegalStateException when the library is missing" {
        if (!PhotonpNativeLibrary.isAvailable) {
            val thrown = runCatching { PhotonpNativeLibrary.requireAvailable() }.exceptionOrNull()
            thrown.shouldBeInstanceOf<IllegalStateException>()
        }
    }
})

private fun testMetadata() = FileMetadata(
    fileName = "sample.bin",
    mimeType = "application/octet-stream",
    sizeBytes = 1_024L,
    sha256Hex = "00".repeat(32),
    segmentSizeBytes = 1_024,
    segmentCount = 1,
    formatVersion = 1,
    createdAtEpochMs = 0L,
)

private fun testConfig() = SessionConfig(
    formatVersion = 1,
    alphabetMode = AlphabetMode.DENSE_64,
    innerCodeMode = InnerCodeMode.NONE,
    outerCodeMode = OuterCodeMode.LT_FOUNTAIN,
    segmentBytes = 1_024,
    symbolBytes = 256,
    targetOverhead = 1.30f,
    distributionId = 0,
    useHierarchicalPartitioning = true,
    errorCorrectionBudget = 0.35f,
)
