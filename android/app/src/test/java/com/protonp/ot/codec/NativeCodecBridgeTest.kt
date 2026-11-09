package com.protonp.ot.codec

import com.protonp.ot.core.ProtonpNativeLibrary
import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.mockk

/**
 * Round trips through the real JNI exports of the host build of the Rust core.
 *
 * These run only when `libprotonp_core` loads on the JVM, which needs the host
 * library built with `cargo build --release` in core/. Without it, the tests
 * are not registered. The packets must match the golden set that
 * [LtFountainCodecTest] checks, so the JNI path and the Kotlin fallback agree.
 */
class NativeCodecBridgeTest : FreeSpec({

    if (ProtonpNativeLibrary.isAvailable) {
        val sample = resource("ptp2/sample.bin")
        val golden = (0 until 15).map { resource("ptp2/packets/packet-%05d.bin".format(it)) }
        val config = SessionConfig(
            formatVersion = 1,
            alphabetMode = AlphabetMode.DENSE_64,
            innerCodeMode = InnerCodeMode.NB_LDPC_GF64,
            outerCodeMode = OuterCodeMode.LT_FOUNTAIN,
            segmentBytes = 1_024,
            symbolBytes = 16,
            targetOverhead = 1.3f,
            distributionId = 0,
            useHierarchicalPartitioning = false,
            errorCorrectionBudget = 0.35f,
        )

        "the native encoder's packets decode back to the file" {
            // The Kotlin SessionConfig has no compression switch, so the native
            // encoder uses the Rust default (zstd on). The golden set is plain,
            // so these packets are checked for the compression flag, not bytes.
            val bridge = CodecBridgeImpl(mockk(relaxed = true))
            val encoder = bridge.createEncoder(config)
            val packets = try {
                val count = bridge.beginEncoding(encoder, sample, ByteArray(0))
                count shouldBe golden.size
                generateSequence { bridge.nextEncodedTile(encoder) }
                    .map { it.packetBytes }
                    .toList()
            } finally {
                bridge.releaseEncoder(encoder)
            }

            packets.size shouldBe golden.size
            packets.all { it[PACKET_FLAGS] == COMPRESSED_FLAG } shouldBe true

            val decoder = bridge.createDecoder(config)
            try {
                var complete = false
                for (packet in packets) {
                    complete = bridge.ingestPacket(decoder, packet)
                    if (complete) break
                }
                complete shouldBe true
                bridge.takeReconstructedFile(decoder)?.toList() shouldBe sample.toList()
            } finally {
                bridge.releaseDecoder(decoder)
            }
        }

        "the native decoder recovers the file from the golden packets" {
            val bridge = CodecBridgeImpl(mockk(relaxed = true))
            val handle = bridge.createDecoder(config)
            try {
                var complete = false
                for (packet in golden) {
                    complete = bridge.ingestPacket(handle, packet)
                    if (complete) break
                }
                complete shouldBe true
                bridge.takeReconstructedFile(handle)?.toList() shouldBe sample.toList()
            } finally {
                bridge.releaseDecoder(handle)
            }
        }

        "a malformed packet throws with the core's message and sets the error" {
            val bridge = CodecBridgeImpl(mockk(relaxed = true))
            val handle = bridge.createDecoder(config)
            try {
                val failure = runCatching { bridge.ingestPacket(handle, ByteArray(100)) }.exceptionOrNull()
                failure.shouldBeInstanceOf<IllegalArgumentException>()
                bridge.lastErrorCode(handle) shouldBe 1
                bridge.lastErrorMessage(handle) shouldBe "not a PTP2 packet"
            } finally {
                bridge.releaseDecoder(handle)
            }
        }

        "methods the core does not provide throw UnsupportedOperationException" {
            val bridge = CodecBridgeImpl(mockk(relaxed = true))
            val handle = bridge.createEncoder(config)
            try {
                val failure = runCatching { bridge.reconfigurePolicy(handle, 0, 1.3f) }.exceptionOrNull()
                failure.shouldBeInstanceOf<UnsupportedOperationException>()
            } finally {
                bridge.releaseEncoder(handle)
            }
        }
    }
})

/** Offset of the flags byte in a PTP2 header. */
private const val PACKET_FLAGS = 56

/** FLAG_COMPRESSED in the PTP2 header. */
private const val COMPRESSED_FLAG: Byte = 0b01

private fun resource(path: String): ByteArray =
    checkNotNull(NativeCodecBridgeTest::class.java.classLoader.getResourceAsStream(path)) {
        "missing test resource $path"
    }.use { it.readBytes() }
