package com.protonp.ot.codec.fountain

import java.nio.ByteBuffer
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Pure-Kotlin Luby-transform fountain codec.
 *
 * This is the fallback path, used when the native core does not load. It
 * mirrors the reference LT code in `core/src/codec/lt.rs`: the same robust
 * soliton degree distribution, the same SplitMix64 neighbour derivation and
 * the same packet count rule, so both sides agree on which source symbols
 * each packet XORs together.
 *
 * Neighbour sets are derived from the packet sequence number alone, so the
 * decoder reconstructs them without them being sent. Packets are not
 * wire-compatible with the Rust packets yet (different header layout).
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
    private val cdf: DoubleArray

    init {
        require(k >= 1) { "at least one source symbol is required" }
        require(sourceSymbols.all { it.size == symbolBytes }) { "every symbol must be $symbolBytes bytes" }
        cdf = degreeCdf(k)
    }

    /** Encodes packet number [sequence]. Any sequence number is valid. */
    fun nextPacket(sequence: Int): ByteArray {
        val neighbours = neighbours(sequence)
        val payload = ByteArray(symbolBytes)
        for (index in neighbours) xorInto(payload, sourceSymbols[index])
        return encodePacket(sequence, neighbours.size, payload)
    }

    /**
     * Peeling decoder. Returns the k source symbols in order, or `null` if
     * the packets do not yet determine all of them. Malformed packets and
     * packets whose degree disagrees with their sequence number are ignored.
     */
    fun decode(packets: List<ByteArray>): List<ByteArray>? {
        val equations = packets.mapNotNull { raw ->
            val packet = runCatching { decodePacket(raw) }.getOrNull() ?: return@mapNotNull null
            val neighbours = neighbours(packet.sequence)
            if (neighbours.size != packet.degree || packet.payload.size != symbolBytes) return@mapNotNull null
            Equation(neighbours.toMutableSet(), packet.payload)
        }
        val solved = arrayOfNulls<ByteArray>(k)

        var progress = true
        while (progress) {
            progress = false
            for (equation in equations) {
                // Fold already-solved symbols out of this equation.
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

    private fun neighbours(sequence: Int): List<Int> = neighbours(sequence, k, cdf)

    private fun encodePacket(sequence: Int, degree: Int, payload: ByteArray): ByteArray {
        val out = ByteBuffer.allocate(HEADER_BYTES + payload.size)
        out.putInt(sequence)
        out.putLong(sequence.toLong() and UINT32_MASK)
        out.putInt(degree)
        out.putInt(payload.size)
        out.put(payload)
        return out.array()
    }

    private class Equation(
        val neighbours: MutableSet<Int>,
        val payload: ByteArray,
    )

    private class DecodedPacket(
        val sequence: Int,
        val degree: Int,
        val payload: ByteArray,
    )

    private fun decodePacket(raw: ByteArray): DecodedPacket {
        val buf = ByteBuffer.wrap(raw)
        val sequence = buf.int
        buf.long // seed, reserved
        val degree = buf.int
        val length = buf.int
        val payload = ByteArray(length).also { buf.get(it) }
        return DecodedPacket(sequence, degree, payload)
    }

    companion object {
        /** Bytes before the payload: sequence, seed, degree and payload length. */
        const val HEADER_BYTES = 4 + 8 + 4 + 4

        /** Domain separator mixed into every packet seed. Matches the Rust core. */
        private const val DOMAIN = 0x5054_4C54_0000_0001L

        /** Robust soliton parameters (Luby, 2002). Matches the Rust core. */
        private const val C = 0.1
        private const val DELTA = 0.5

        /** Packets beyond k so tiny transfers still decode. Matches the Rust encoder. */
        private const val MIN_SLACK = 8

        private const val UINT32_MASK = 0xFFFF_FFFFL

        /**
         * Number of packets to emit for [k] source symbols at the given
         * [overhead] factor, never fewer than k + [MIN_SLACK].
         */
        fun recommendedPacketCount(k: Int, overhead: Double = 1.3): Int =
            max(ceil(k * overhead).toInt(), k + MIN_SLACK)

        /**
         * Cumulative robust-soliton distribution for [k] symbols. Entry `i` is
         * P(degree <= i + 1), so the last entry is 1.
         */
        internal fun degreeCdf(k: Int): DoubleArray {
            if (k <= 1) return doubleArrayOf(1.0)
            val kd = k.toDouble()
            val r = C * ln(kd / DELTA) * sqrt(kd)
            val spike = floor(kd / r)
            // Ideal soliton: rho(1) = 1/k, rho(d) = 1 / (d (d - 1)).
            val mass = DoubleArray(k)
            mass[0] = 1.0 / kd
            for (d in 2..k) {
                val df = d.toDouble()
                mass[d - 1] = 1.0 / (df * (df - 1.0))
            }
            // Robust correction tau(d).
            for (d in 1..k) {
                val df = d.toDouble()
                when {
                    df < spike -> mass[d - 1] += r / (kd * df)
                    df == spike -> mass[d - 1] += r * ln(r / DELTA).coerceAtLeast(0.0) / kd
                }
            }
            val total = mass.sum()
            var acc = 0.0
            return DoubleArray(k) { i ->
                acc += mass[i] / total
                acc
            }
        }

        /** Maps a uniform sample [u] in [0, 1) to a degree using [cdf]. */
        internal fun sampleDegree(cdf: DoubleArray, u: Double): Int {
            var index = 0
            while (index < cdf.size && cdf[index] <= u) index++
            return minOf(index + 1, cdf.size)
        }

        /** Sorted, distinct source-symbol indices XOR-ed into packet [sequence]. */
        internal fun neighbours(sequence: Int, k: Int, cdf: DoubleArray): List<Int> {
            val rng = SplitMix64(DOMAIN xor (sequence.toLong() and UINT32_MASK))
            val degree = sampleDegree(cdf, rng.nextUnit())
            val taken = BooleanArray(k)
            val chosen = ArrayList<Int>(degree)
            while (chosen.size < degree) {
                val index = java.lang.Long.remainderUnsigned(rng.nextU64(), k.toLong()).toInt()
                if (!taken[index]) {
                    taken[index] = true
                    chosen.add(index)
                }
            }
            return chosen.sorted()
        }

        private fun xorInto(target: ByteArray, source: ByteArray) {
            for (b in target.indices) {
                target[b] = (target[b].toInt() xor source[b].toInt()).toByte()
            }
        }
    }
}

/** Deterministic 64-bit generator (SplitMix64). Same constants as the Rust core. */
internal class SplitMix64(seed: Long) {
    private var state = seed

    fun nextU64(): Long {
        state += -0x61c8_8646_80b5_83ebL // 0x9E37_79B9_7F4A_7C15 as a signed long
        var z = state
        z = (z xor (z ushr 30)) * -0x40a7_b892_e31b_1a47L // 0xBF58_476D_1CE4_E5B9
        z = (z xor (z ushr 27)) * -0x6b2f_b644_ecce_ee15L // 0x94D0_49BB_1331_11EB
        return z xor (z ushr 31)
    }

    /** Uniform value in [0, 1), using the top 53 bits. */
    fun nextUnit(): Double = (nextU64() ushr 11).toDouble() / (1L shl 53).toDouble()
}
