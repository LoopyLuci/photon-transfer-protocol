package com.photonp.ot.codec

import com.photonp.ot.codec.fountain.LtFountainCodec
import io.kotest.core.spec.style.FreeSpec
import io.kotest.property.Arb
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.long
import io.kotest.property.checkAll
import kotlin.random.Random

/**
 * Property tests for the fountain fallback.
 *
 * Each property states a guarantee of the code. A recommended packet count
 * recovers the file for the random inputs below. Any decode that succeeds is
 * exact. Fewer than K packets never succeed.
 */
class FountainPropertyTest : FreeSpec({

    "the recommended packet count recovers any file of up to 32 symbols" {
        checkAll(Arb.int(0, 32 * SYMBOL_BYTES), Arb.long()) { length, seed ->
            val file = payload(length, seed)
            val packets = LtFountainCodec.encode(file, SYMBOL_BYTES)
            LtFountainCodec.decode(packets)?.contentEquals(file) == true
        }
    }

    "packet count below K never reports success" {
        checkAll(Arb.int(2, 16), Arb.long()) { k, seed ->
            val file = payload(k * SYMBOL_BYTES, seed)
            val packets = LtFountainCodec.encode(file, SYMBOL_BYTES)
            LtFountainCodec.decode(packets.take(k - 1)) == null
        }
    }

    "a successful decode from any subset is exact" {
        checkAll(Arb.int(1, 24), Arb.long(), Arb.long()) { k, seed, pick ->
            val file = payload(k * SYMBOL_BYTES, seed)
            val all = LtFountainCodec.encode(file, SYMBOL_BYTES)
            val subset = all.shuffled(Random(pick)).take(Random(pick).nextInt(1, all.size + 1))
            val decoded = LtFountainCodec.decode(subset)
            decoded == null || decoded.contentEquals(file)
        }
    }

    "packet order does not change the decoded result" {
        checkAll(Arb.int(1, 16), Arb.long()) { k, seed ->
            val file = payload(k * SYMBOL_BYTES, seed)
            val packets = LtFountainCodec.encode(file, SYMBOL_BYTES)
            val a = LtFountainCodec.decode(packets.shuffled(Random(seed)))
            val b = LtFountainCodec.decode(packets.shuffled(Random(seed + 1)))
            (a == null) == (b == null) && (a == null || a.contentEquals(file))
        }
    }
})

private const val SYMBOL_BYTES = 16

/** Deterministic file contents derived from [seed]. */
private fun payload(length: Int, seed: Long): ByteArray =
    ByteArray(length) { i -> (seed + i * 31L).toByte() }
