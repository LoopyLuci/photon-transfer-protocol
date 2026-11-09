package com.protonp.ot.codec.fountain

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Pure-Kotlin Luby-transform fountain codec for the PTP2 wire format.
 *
 * This is the fallback used when the native core does not load. It reads and
 * writes the same bytes as `core/src/codec/packet.rs` and `core/src/codec/lt.rs`:
 * the same 69-byte header, the same robust soliton degrees, the same SplitMix64
 * neighbour derivation and the same packet count. A transfer encoded here
 * decodes in the Rust core, and the reverse.
 *
 * Only plain bodies are supported. zstd compression and AES-256-GCM need the
 * native core, so a packet that sets either flag is rejected.
 */
object LtFountainCodec {

    /** Bytes before the payload. Matches `HEADER_LEN` in the Rust packet module. */
    const val HEADER_BYTES = 69

    private val MAGIC = "PTP2".toByteArray(Charsets.US_ASCII)
    private const val NONCE_BYTES = 12
    private const val SHA256_BYTES = 32

    /** Domain separator mixed into every packet seed. Matches the Rust core. */
    private const val DOMAIN = 0x5054_4C54_0000_0001L

    /** Robust soliton parameters (Luby, 2002). Matches the Rust core. */
    private const val C = 0.1
    private const val DELTA = 0.5

    /** Packets beyond K so tiny transfers still decode. Matches the Rust encoder. */
    private const val MIN_SLACK = 8

    private const val UINT32_MASK = 0xFFFF_FFFFL

    /**
     * Encodes [data] into PTP2 packets. [symbolBytes] is the payload length of
     * every packet and [overhead] scales the packet count.
     */
    fun encode(data: ByteArray, symbolBytes: Int, overhead: Double = 1.3): List<ByteArray> {
        require(symbolBytes > 0) { "symbolBytes must be positive" }
        require(overhead.isFinite() && overhead >= 1.0) { "overhead must be a finite value >= 1.0" }

        val k = max((data.size + symbolBytes - 1) / symbolBytes, 1)
        val source = ByteArray(k * symbolBytes)
        data.copyInto(source)
        val symbols = List(k) { i -> source.copyOfRange(i * symbolBytes, (i + 1) * symbolBytes) }
        val cdf = degreeCdf(k)
        val digest = sha256(data)

        return (0 until recommendedPacketCount(k, overhead)).map { seq ->
            val payload = ByteArray(symbolBytes)
            for (index in neighbours(seq, k, cdf)) xorInto(payload, symbols[index])
            writePacket(
                seq = seq,
                k = k,
                symbolBytes = symbolBytes,
                bodyLen = data.size.toLong(),
                sha256 = digest,
                payload = payload,
            )
        }
    }

    /**
     * Recovers the file from PTP2 packets, in any order and with any losses.
     *
     * Returns null while the packets do not yet determine every source symbol.
     * Throws [IllegalArgumentException] for malformed packets or packets from
     * different transfers, [UnsupportedOperationException] for compressed or
     * encrypted transfers, and [IllegalStateException] if the recovered file
     * fails its SHA-256 check.
     */
    fun decode(packets: List<ByteArray>): ByteArray? {
        if (packets.isEmpty()) return null
        val parsed = packets.map(::parse)
        val first = parsed.first()
        require(parsed.all { it.sameTransferAs(first) }) { "packet belongs to a different transfer" }
        if (first.flags != 0) {
            throw UnsupportedOperationException("compressed or encrypted transfers need the native core")
        }

        val k = first.k
        val cdf = degreeCdf(k)
        val equations = parsed
            .distinctBy { it.seq }
            .map { Equation(neighbours(it.seq, k, cdf).toMutableSet(), it.payload) }
        val solved = peel(equations, k)
        if (solved.any { it == null }) return null

        val body = ByteArray(k * first.symbolBytes)
        for (index in 0 until k) solved[index]!!.copyInto(body, index * first.symbolBytes)
        require(first.bodyLen <= body.size) { "header declares more bytes than were transferred" }
        val file = body.copyOf(first.bodyLen.toInt())
        check(sha256(file).contentEquals(first.sha256)) { "SHA-256 mismatch: reconstructed data is corrupt" }
        return file
    }

    /** Packets [decode] needs for a transfer of [k] source symbols. */
    fun recommendedPacketCount(k: Int, overhead: Double = 1.3): Int =
        max(ceil(k * overhead).toInt(), k + MIN_SLACK)

    /** Cumulative robust-soliton distribution for [k] symbols. */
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

    /** Parsed PTP2 packet. Fields mirror `packet::Header` in the Rust core. */
    private class Ptp2Packet(
        val seq: Int,
        val k: Int,
        val symbolBytes: Int,
        val bodyLen: Long,
        val sha256: ByteArray,
        val flags: Int,
        val nonce: ByteArray,
        val payload: ByteArray,
    ) {
        fun sameTransferAs(other: Ptp2Packet): Boolean =
            k == other.k &&
                symbolBytes == other.symbolBytes &&
                bodyLen == other.bodyLen &&
                flags == other.flags &&
                sha256.contentEquals(other.sha256) &&
                nonce.contentEquals(other.nonce)
    }

    private fun parse(bytes: ByteArray): Ptp2Packet {
        require(bytes.size >= HEADER_BYTES) { "packet too short: ${bytes.size} bytes" }
        require(bytes.copyOfRange(0, MAGIC.size).contentEquals(MAGIC)) { "not a PTP2 packet" }
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        buf.position(MAGIC.size)
        val seq = buf.int
        val k = buf.int
        val symbolBytes = buf.int
        val bodyLen = buf.long
        val sha256 = ByteArray(SHA256_BYTES).also { buf.get(it) }
        val flags = buf.get().toInt() and 0xFF
        val nonce = ByteArray(NONCE_BYTES).also { buf.get(it) }
        val payload = bytes.copyOfRange(HEADER_BYTES, bytes.size)
        require(k > 0) { "packet declares zero source symbols" }
        require(payload.size == symbolBytes) {
            "payload is ${payload.size} bytes but header declares $symbolBytes"
        }
        return Ptp2Packet(seq, k, symbolBytes, bodyLen, sha256, flags, nonce, payload)
    }

    private fun writePacket(
        seq: Int,
        k: Int,
        symbolBytes: Int,
        bodyLen: Long,
        sha256: ByteArray,
        payload: ByteArray,
    ): ByteArray {
        val buf = ByteBuffer.allocate(HEADER_BYTES + payload.size).order(ByteOrder.LITTLE_ENDIAN)
        buf.put(MAGIC)
        buf.putInt(seq)
        buf.putInt(k)
        buf.putInt(symbolBytes)
        buf.putLong(bodyLen)
        buf.put(sha256)
        buf.put(0.toByte()) // flags: plain body
        buf.put(ByteArray(NONCE_BYTES)) // nonce: zero when not encrypted
        buf.put(payload)
        return buf.array()
    }

    /** A linear equation over source symbols: XOR of [neighbours] equals [payload]. */
    private class Equation(val neighbours: MutableSet<Int>, val payload: ByteArray)

    /** Peeling decoder. Returns the solved symbols, or nulls where unknown. */
    private fun peel(equations: List<Equation>, k: Int): Array<ByteArray?> {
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
        return solved
    }

    private fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)

    private fun xorInto(target: ByteArray, source: ByteArray) {
        for (b in target.indices) {
            target[b] = (target[b].toInt() xor source[b].toInt()).toByte()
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
