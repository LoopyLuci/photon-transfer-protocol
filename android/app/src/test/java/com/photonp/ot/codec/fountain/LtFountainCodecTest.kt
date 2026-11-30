package com.photonp.ot.codec.fountain

import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf

/**
 * Wire compatibility with the Rust core.
 *
 * The golden packets in `src/test/resources/ptp2` were written by
 * `photonp encode-static --symbol-bytes 16 --overhead 1.3 --no-compress` on
 * `sample.bin`. The Kotlin encoder must reproduce them byte for byte, and the
 * Kotlin decoder must recover `sample.bin` from them.
 */
class LtFountainCodecTest : FreeSpec({

    val sample = resource("ptp2/sample.bin")
    val golden = (0 until 15).map { resource("ptp2/packets/packet-%05d.bin".format(it)) }
    val symbolBytes = 16

    "encoding matches the Rust packets byte for byte" {
        val encoded = LtFountainCodec.encode(sample, symbolBytes = symbolBytes, overhead = 1.3)
        encoded.map { it.toList() } shouldBe golden.map { it.toList() }
    }

    "decoding the Rust packets recovers the original file" {
        LtFountainCodec.decode(golden)?.toList() shouldBe sample.toList()
    }

    "the packet count matches the Rust rule" {
        golden.size shouldBe LtFountainCodec.recommendedPacketCount(k = 7, overhead = 1.3)
        LtFountainCodec.recommendedPacketCount(100, overhead = 2.0) shouldBe 200
        LtFountainCodec.recommendedPacketCount(100, overhead = 1.3) shouldBe 130
        LtFountainCodec.recommendedPacketCount(2, overhead = 1.0) shouldBe 10
    }

    "returns null when fewer than K packets are supplied" {
        LtFountainCodec.decode(golden.take(6)) shouldBe null
    }

    "returns null for no packets" {
        LtFountainCodec.decode(emptyList()) shouldBe null
    }

    "an empty file round-trips" {
        val packets = LtFountainCodec.encode(ByteArray(0), symbolBytes = 8)
        LtFountainCodec.decode(packets)?.toList() shouldBe emptyList<Byte>()
    }

    "a single-symbol file decodes (K = 1)" {
        val file = ByteArray(12) { 0x7F }
        val packets = LtFountainCodec.encode(file, symbolBytes = 12)
        LtFountainCodec.decode(packets)?.toList() shouldBe file.toList()
    }

    "rejects packets from a different transfer" {
        val other = LtFountainCodec.encode("other file".toByteArray(), symbolBytes = symbolBytes)
        val mixed = golden.take(10) + other.take(1)
        val failure = runCatching { LtFountainCodec.decode(mixed) }.exceptionOrNull()
        failure.shouldBeInstanceOf<IllegalArgumentException>()
    }

    "rejects compressed or encrypted transfers" {
        val compressed = golden.map { it.copyOf().also { packet -> packet[56] = 0b01 } }
        val failure = runCatching { LtFountainCodec.decode(compressed) }.exceptionOrNull()
        failure.shouldBeInstanceOf<UnsupportedOperationException>()
    }

    "rejects bytes that are not a PTP2 packet" {
        val failure = runCatching { LtFountainCodec.decode(listOf(ByteArray(100))) }.exceptionOrNull()
        failure.shouldBeInstanceOf<IllegalArgumentException>()
    }
})

private fun resource(path: String): ByteArray =
    checkNotNull(LtFountainCodecTest::class.java.classLoader.getResourceAsStream(path)) {
        "missing test resource $path"
    }.use { it.readBytes() }
