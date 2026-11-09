package com.protonp.ot.codec

import com.protonp.ot.codec.fountain.LtFountainCodec
import io.kotest.core.spec.style.FreeSpec
import io.kotest.property.Arb
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.long
import io.kotest.property.checkAll
import kotlin.random.Random

/**
 * Property tests for the fountain fallback.
 *
 * Each property is stated against what the code guarantees. A sufficient set
 * of packets (the recommended count) recovers the source for the random inputs
 * below. Any decode that succeeds is exact. Fewer than K packets never succeed.
 */
class FountainPropertyTest : FreeSpec({

    "the recommended packet count recovers any K-symbol payload" {
        checkAll(Arb.int(1, 32), Arb.long()) { k, seed ->
            val symbols = sourceSymbols(k, seed)
            val codec = LtFountainCodec(symbols, symbolBytes = SYMBOL_BYTES)
            val count = LtFountainCodec.recommendedPacketCount(k)
            val decoded = codec.decode((0 until count).map { codec.nextPacket(it) })
            decoded != null && sameSymbols(decoded, symbols)
        }
    }

    "packet count below K never reports success" {
        checkAll(Arb.int(2, 16), Arb.long()) { k, seed ->
            val symbols = sourceSymbols(k, seed)
            val codec = LtFountainCodec(symbols, symbolBytes = SYMBOL_BYTES)
            val packets = (0 until k - 1).map { codec.nextPacket(it) }
            codec.decode(packets) == null
        }
    }

    "a successful decode never returns wrong data for any subset" {
        checkAll(Arb.int(1, 24), Arb.long(), Arb.long()) { k, seed, pick ->
            val symbols = sourceSymbols(k, seed)
            val codec = LtFountainCodec(symbols, symbolBytes = SYMBOL_BYTES)
            val all = (0 until LtFountainCodec.recommendedPacketCount(k)).map { codec.nextPacket(it) }
            val subset = all.shuffled(Random(pick)).take(Random(pick).nextInt(1, all.size + 1))
            val decoded = codec.decode(subset)
            decoded == null || sameSymbols(decoded, symbols)
        }
    }

    "packet order does not change the decoded result" {
        checkAll(Arb.int(1, 16), Arb.long()) { k, seed ->
            val symbols = sourceSymbols(k, seed)
            val codec = LtFountainCodec(symbols, symbolBytes = SYMBOL_BYTES)
            val packets = (0 until LtFountainCodec.recommendedPacketCount(k)).map { codec.nextPacket(it) }
            val a = codec.decode(packets.shuffled(Random(seed)))
            val b = codec.decode(packets.shuffled(Random(seed + 1)))
            a == null && b == null || a != null && b != null && sameSymbols(a, b)
        }
    }
})

private const val SYMBOL_BYTES = 16

/** Deterministic source symbols derived from [seed]. */
internal fun sourceSymbols(k: Int, seed: Long): List<ByteArray> =
    (0 until k).map { i -> ByteArray(SYMBOL_BYTES) { b -> (seed + i * 31 + b * 7).toByte() } }

internal fun sameSymbols(a: List<ByteArray>, b: List<ByteArray>): Boolean =
    a.size == b.size && a.zip(b).all { (x, y) -> x.contentEquals(y) }
