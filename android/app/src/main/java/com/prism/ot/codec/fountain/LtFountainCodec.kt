package com.prism.ot.codec.fountain

import java.nio.ByteBuffer
import kotlin.math.ln
import kotlin.random.Random

/**
 * Pure-Kotlin Luby-transform fountain codec.
 *
 * This is **not** the production path — the native RaptorQ implementation
 * is used when available. This class exists for three reasons:
 *  1. Unit tests can exercise fountain semantics without the NDK.
 *  2. Devices where the native core fails to load still get a working
 *     (slower, higher-overhead) transfer.
 *  3. The degree-distribution logic here is the reference the native
 *     side is validated against.
 *
 * Neighbour sets are derived from the packet sequence number, so the
 * decoder reconstructs them without them being sent. Packets are not
 * wire-compatible with the Rust `prism_core` LT packets yet.
 *
 * Wire format per packet (little-endian):
 *   [4] sequence
 *   [8] seed (equal to the sequence; kept for format stability)
 *   [4] degree
 *   [4] payloadLength
 *   [payloadLength] payload
 */
class LtFountainCodec(
    private val sourceSymbols: List<ByteArray>,
    private val symbolBytes: Int,
) {

    private val k = sourceSymbols.size
    private val idealDegree = maxOf(2, (ln(k.toDouble()) + 1.0).toInt())

    fun nextPacket(sequence: Int): ByteArray {
        val degree = sampleDegree(Random(sequence))
        val neighbours = sampleNeighbours(Random(sequence), degree)
        val payload = xorSymbols(neighbours)
        return encodePacket(sequence, sequence.toLong(), degree, payload)
    }

    /**
     * Peeling decoder. Returns the k source symbols in order, or `null` if
     * the packets do not yet determine all of them.
     */
    fun decode(packets: List<ByteArray>, required: Int = k): List<ByteArray>? {
        val equations = packets.map { raw ->
            val packet = decodePacket(raw)
            Equation(
                neighbours = sampleNeighbours(Random(packet.sequence), packet.degree).toMutableSet(),
                payload = packet.payload.copyOf(),
            )
        }
        val solved = arrayOfNulls<ByteArray>(k)

        var progress = true
        while (progress) {
            progress = false
            for (equation in equations) {
                // Fold known symbols out of this equation.
                val iterator = equation.neighbours.iterator()
                while (iterator.hasNext()) {
                    val known = solved[iterator.next()] ?: continue
                    xorInto(equation.payload, known)
                    iterator.remove()
                }
                if (equation.neighbours.size == 1) {
                    val index = equation.neighbours.first()
                    equation.neighbours.clear()
                    if (solved[index] == null) {
                        solved[index] = equation.payload
                        progress = true
                    }
                }
            }
        }
        return if (solved.all { it != null }) solved.map { it!! } else null
    }

    private fun sampleDegree(rng: Random): Int {
        // Robust Soliton approximation; k=1 is handled specially.
        if (k <= 1) return 1
        val u = rng.nextDouble()
        val pivot = 1.0 / k
        return when {
            u < pivot -> 1
            u < pivot * 2 -> 2
            else -> minOf(k, idealDegree + rng.nextInt(0, 3))
        }
    }

    private fun sampleNeighbours(rng: Random, degree: Int): Set<Int> =
        buildSet {
            while (size < degree.coerceAtMost(k)) add(rng.nextInt(k))
        }

    private fun xorSymbols(indices: Set<Int>): ByteArray {
        val out = ByteArray(symbolBytes)
        for (i in indices) xorInto(out, sourceSymbols[i])
        return out
    }

    private fun xorInto(target: ByteArray, source: ByteArray) {
        for (b in 0 until symbolBytes) {
            target[b] = (target[b].toInt() xor source[b].toInt()).toByte()
        }
    }

    private fun encodePacket(sequence: Int, seed: Long, degree: Int, payload: ByteArray): ByteArray {
        val out = ByteBuffer.allocate(HEADER_BYTES + payload.size)
        out.putInt(sequence)
        out.putLong(seed)
        out.putInt(degree)
        out.putInt(payload.size)
        out.put(payload)
        return out.array()
    }

    private class Equation(
        val neighbours: MutableSet<Int>,
        val payload: ByteArray,
    )

    private data class DecodedPacket(
        val sequence: Int,
        val seed: Long,
        val degree: Int,
        val payload: ByteArray,
    )

    private fun decodePacket(raw: ByteArray): DecodedPacket {
        val buf = ByteBuffer.wrap(raw)
        val seq = buf.int
        val seed = buf.long
        val degree = buf.int
        val len = buf.int
        val payload = ByteArray(len).also { buf.get(it) }
        return DecodedPacket(seq, seed, degree, payload)
    }

    private companion object {
        /** Bytes before the payload: sequence, seed, degree and payload length. */
        const val HEADER_BYTES = 4 + 8 + 4 + 4
    }
}
