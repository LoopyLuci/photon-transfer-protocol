package com.protonp.ot.codec.fountain

import com.protonp.ot.codec.sameSymbols
import com.protonp.ot.codec.sourceSymbols
import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.property.Arb
import io.kotest.property.arbitrary.int
import io.kotest.property.forAll
import kotlin.random.Random

/**
 * Luby-transform behaviour for the pure-Kotlin fallback.
 *
 * The fallback is the reference the native path is checked against, so these
 * tests pin the same packet count and neighbour rules as `core/src/codec/lt.rs`.
 */
class LtFountainCodecTest : FreeSpec({

    "round-trips a 4-symbol payload from the recommended packet count" {
        val source = sourceSymbols(4, seed = 7)
        val codec = LtFountainCodec(source, symbolBytes = 16)
        val packets = (0 until LtFountainCodec.recommendedPacketCount(4)).map { codec.nextPacket(it) }
        val decoded = codec.decode(packets)
        decoded shouldNotBe null
        decoded!! shouldHaveSize source.size
        sameSymbols(decoded, source) shouldBe true
    }

    "recommended packet count is at least K plus the minimum slack" {
        forAll(Arb.int(1, 500)) { k ->
            LtFountainCodec.recommendedPacketCount(k) >= k + 8
        }
    }

    "recommended packet count scales with the overhead factor" {
        LtFountainCodec.recommendedPacketCount(100, overhead = 2.0) shouldBe 200
        LtFountainCodec.recommendedPacketCount(100, overhead = 1.3) shouldBe 130
        LtFountainCodec.recommendedPacketCount(2, overhead = 1.0) shouldBe 10
    }

    "returns null when fewer than K packets are supplied" {
        val source = sourceSymbols(6, seed = 3)
        val codec = LtFountainCodec(source, symbolBytes = 16)
        val packets = (0 until 3).map { codec.nextPacket(it) }
        codec.decode(packets) shouldBe null
    }

    "packet header encodes sequence, seed, degree, and payload length" {
        val source = listOf(ByteArray(8) { 0x42 })
        val codec = LtFountainCodec(source, symbolBytes = 8)
        val packet = codec.nextPacket(sequence = 99)
        val buf = java.nio.ByteBuffer.wrap(packet)
        buf.int shouldBe 99
        buf.long shouldBe 99L
        buf.int shouldBe 1 // degree: K = 1, so every packet covers the one symbol
        buf.int shouldBe 8 // payload length
    }

    "handles a single-symbol payload (K = 1) without division by zero" {
        val source = listOf(ByteArray(12) { 0x7F })
        val codec = LtFountainCodec(source, symbolBytes = 12)
        val decoded = codec.decode(listOf(codec.nextPacket(0)))
        decoded shouldNotBe null
        sameSymbols(decoded!!, source) shouldBe true
    }

    "rejects an empty source" {
        val failure = runCatching { LtFountainCodec(emptyList(), symbolBytes = 8) }.exceptionOrNull()
        (failure is IllegalArgumentException) shouldBe true
    }
})
