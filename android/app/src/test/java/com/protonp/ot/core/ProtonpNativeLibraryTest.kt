package com.protonp.ot.core

import com.protonp.ot.codec.AlphabetMode
import com.protonp.ot.codec.CodecBridgeImpl
import com.protonp.ot.codec.InnerCodeMode
import com.protonp.ot.codec.OuterCodeMode
import com.protonp.ot.codec.ProtonpCodecImpl
import com.protonp.ot.codec.SessionConfig
import com.protonp.ot.data.model.FileMetadata
import com.protonp.ot.data.model.TransferMode
import com.protonp.ot.ml.NativeMlCore
import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.mockk
import kotlinx.coroutines.runBlocking

/**
 * The JVM test runner has no `libprotonp_core`, so the tests that depend on
 * availability run the missing-library path. Native-backed classes must
 * construct without throwing, and codec entry points must return a failure
 * result instead of crashing.
 */
class ProtonpNativeLibraryTest : FreeSpec({

    "constructing native-backed classes never throws" {
        val logger = mockk<ProtonpLogger>(relaxed = true)
        CodecBridgeImpl(logger)
        NativeMlCore()
    }

    "availability and failure message agree" {
        (ProtonpNativeLibrary.failureMessage == null) shouldBe ProtonpNativeLibrary.isAvailable
    }

    "a missing library makes encoder session creation fail with a result" {
        if (!ProtonpNativeLibrary.isAvailable) {
            val logger = mockk<ProtonpLogger>(relaxed = true)
            val codec = ProtonpCodecImpl(CodecBridgeImpl(logger), logger)
            val result = runBlocking {
                codec.createEncoderSession(testMetadata(), TransferMode.STATIC, testConfig())
            }
            result.shouldBeInstanceOf<ProtonpResult.Failure>()
        }
    }

    "a missing library makes decoder session creation fail with a result" {
        if (!ProtonpNativeLibrary.isAvailable) {
            val logger = mockk<ProtonpLogger>(relaxed = true)
            val codec = ProtonpCodecImpl(CodecBridgeImpl(logger), logger)
            val result = runBlocking { codec.createDecoderSession(testConfig()) }
            result.shouldBeInstanceOf<ProtonpResult.Failure>()
        }
    }

    "requireAvailable throws IllegalStateException when the library is missing" {
        if (!ProtonpNativeLibrary.isAvailable) {
            val thrown = runCatching { ProtonpNativeLibrary.requireAvailable() }.exceptionOrNull()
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
    innerCodeMode = InnerCodeMode.NB_LDPC_GF64,
    outerCodeMode = OuterCodeMode.RAPTORQ,
    segmentBytes = 1_024,
    symbolBytes = 256,
    targetOverhead = 1.30f,
    distributionId = 0,
    useHierarchicalPartitioning = true,
    errorCorrectionBudget = 0.35f,
)
