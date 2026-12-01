package com.photonp.ot.ml.erasure

import com.photonp.ot.ml.model.SoftSymbolGrid
import com.photonp.ot.ml.pzm.Pzm1Network
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln

/**
 * Body layout of a Dense64 tile at the default geometry (64 x 64 cells), as laid out by
 * core/src/cgg.rs and reproduced by python/ml/train_m06.py. The Python self-check reads
 * clean renderings back through this layout, and ByteErasureModelTest pins the counts.
 */
object TileBodyLayout {
    const val COLS = 64
    const val ROWS = 64
    const val BITS = 6
    const val BLOCK = 255
    const val BODY_PARITY = 64
    const val DATA_PER_BLOCK = BLOCK - BODY_PARITY

    private const val FIDUCIAL_SIDE = 2
    private const val HEADER_BYTES = 42
    private const val HEADER_PARITY = 16

    /** Symbols in the header codeword: (42 + 16) bytes at 6 bits each, rounded up. */
    const val HEADER_CELLS = ((HEADER_BYTES + HEADER_PARITY) * 8 + BITS - 1) / BITS

    /** Row-major cell indices (0 until 4096) that carry symbols, in the order the payload fills them. */
    val DATA_CELLS: IntArray = (0 until COLS * ROWS).filter(::isDataCell).toIntArray()

    /** Interleaved Reed-Solomon codewords in the body. */
    val BLOCKS: Int = ((DATA_CELLS.size - HEADER_CELLS) * BITS / 8) / BLOCK

    /** Body bytes in the interleaved stream. */
    val BODY_BYTES: Int = BLOCKS * BLOCK

    /** Body symbols (6 bits each) that carry those bytes. */
    val BODY_SYMBOLS: Int = BODY_BYTES * 8 / BITS

    private fun isDataCell(cell: Int): Boolean {
        val col = cell % COLS
        val row = cell / COLS
        return !isFiducial(col, row) && !isMargin(col, row)
    }

    private fun isFiducial(col: Int, row: Int): Boolean =
        (col < FIDUCIAL_SIDE || col >= COLS - FIDUCIAL_SIDE) &&
            (row < FIDUCIAL_SIDE || row >= ROWS - FIDUCIAL_SIDE)

    private fun isMargin(col: Int, row: Int): Boolean {
        val besideCol = col == FIDUCIAL_SIDE || col + FIDUCIAL_SIDE + 1 == COLS
        val besideRow = row == FIDUCIAL_SIDE || row + FIDUCIAL_SIDE + 1 == ROWS
        val inColSpan = col < FIDUCIAL_SIDE || col >= COLS - FIDUCIAL_SIDE
        val inRowSpan = row < FIDUCIAL_SIDE || row >= ROWS - FIDUCIAL_SIDE
        return (besideCol && inRowSpan) || (besideRow && inColSpan)
    }
}

/**
 * M6, the body erasure predictor. For each body byte it estimates the probability that
 * M5's hard decision for that byte is wrong, so the Reed-Solomon decoder can flag the
 * doubtful bytes as erasures. The feature order and definitions match train_m06.py; change
 * both together.
 *
 * The network is PZM1 (input [FEATURES], one logit). This class does not decode anything.
 */
class ByteErasureModel(private val network: Pzm1Network) {

    init {
        require(network.inputDim == FEATURES && network.outputDim == 1) {
            "M6 expects $FEATURES features and 1 output, got ${network.inputDim} and ${network.outputDim}"
        }
    }

    /** Erasure probability for every body byte of a tile. [grid] must be the 64 x 64 M5 output. */
    fun predict(grid: SoftSymbolGrid): ByteErasureEstimate {
        require(grid.columns == TileBodyLayout.COLS && grid.rows == TileBodyLayout.ROWS) {
            "M6 needs a ${TileBodyLayout.COLS} x ${TileBodyLayout.ROWS} grid, got ${grid.columns} x ${grid.rows}"
        }
        val symbols = TileBodyLayout.BODY_SYMBOLS
        val pmax = FloatArray(symbols)
        val entropy = FloatArray(symbols)
        val bitConfidence = Array(symbols) { FloatArray(TileBodyLayout.BITS) }
        val rows = FloatArray(symbols)
        val cols = FloatArray(symbols)
        for (k in 0 until symbols) {
            val cell = TileBodyLayout.DATA_CELLS[TileBodyLayout.HEADER_CELLS + k]
            val p = grid.cells[cell].probabilities
            pmax[k] = p.max()
            entropy[k] = symbolEntropy(p)
            bitConfidence[k] = bitConfidences(p)
            rows[k] = (cell / TileBodyLayout.COLS).toFloat() / (TileBodyLayout.ROWS - 1)
            cols[k] = (cell % TileBodyLayout.COLS).toFloat() / (TileBodyLayout.COLS - 1)
        }

        val out = FloatArray(TileBodyLayout.BODY_BYTES)
        val blocks = TileBodyLayout.BLOCKS
        for (p in 0 until TileBodyLayout.BODY_BYTES) {
            val k0 = (8 * p) / TileBodyLayout.BITS
            val k1 = k0 + 1
            val bits = FloatArray(8) { b ->
                val t = 8 * p + b
                bitConfidence[t / TileBodyLayout.BITS][t % TileBodyLayout.BITS]
            }
            bits.sort()
            val prevPmax = if (k0 >= 1) pmax[k0 - 1] else 1f
            val nextPmax = if (k1 + 1 < symbols) pmax[k1 + 1] else 1f
            val feature = FloatArray(FEATURES)
            for (b in 0 until 8) feature[b] = bits[b]
            feature[8] = bits.average().toFloat()
            feature[9] = pmax[k0]
            feature[10] = pmax[k1]
            feature[11] = entropy[k0]
            feature[12] = entropy[k1]
            feature[13] = prevPmax
            feature[14] = nextPmax
            feature[15] = (p % blocks).toFloat() / (blocks - 1)
            feature[16] = (p / blocks).toFloat() / (TileBodyLayout.BLOCK - 1)
            feature[17] = rows[k0]
            feature[18] = cols[k0]
            val logit = network.forward(feature)[0]
            out[p] = sigmoid(logit)
        }
        return ByteErasureEstimate(out)
    }

    private fun symbolEntropy(p: FloatArray): Float {
        var h = 0.0
        for (v in p) h -= v * ln(v.toDouble() + 1e-12)
        return (h / ln(p.size.toDouble())).toFloat()
    }

    /** |2 P(bit = 1) - 1| for each of the six bits of a symbol, most significant first. */
    private fun bitConfidences(p: FloatArray): FloatArray {
        val out = FloatArray(TileBodyLayout.BITS)
        for (o in 0 until TileBodyLayout.BITS) {
            val j = TileBodyLayout.BITS - 1 - o
            var one = 0f
            for (s in p.indices) if ((s shr j) and 1 == 1) one += p[s]
            out[o] = abs(2f * one - 1f)
        }
        return out
    }

    private fun sigmoid(x: Float): Float = 1f / (1f + exp(-x))

    companion object {
        /** Features per body byte. */
        const val FEATURES = 19
    }
}

/**
 * M6 output for one tile: the probability that each body byte is wrong, in stream order.
 * Stream byte `j * BLOCKS + i` is byte `j` of codeword `i`.
 */
class ByteErasureEstimate(val erasureProbabilities: FloatArray) {
    init {
        require(erasureProbabilities.size == TileBodyLayout.BODY_BYTES) {
            "expected ${TileBodyLayout.BODY_BYTES} byte probabilities, got ${erasureProbabilities.size}"
        }
    }

    /**
     * Positions 0 until [TileBodyLayout.BLOCK] of codeword [codeword], most doubtful first.
     * The decoder marks a prefix of this order as erasures.
     */
    fun erasureOrder(codeword: Int): IntArray {
        require(codeword in 0 until TileBodyLayout.BLOCKS) { "codeword $codeword is out of range" }
        return (0 until TileBodyLayout.BLOCK)
            .sortedByDescending { j -> erasureProbabilities[j * TileBodyLayout.BLOCKS + codeword] }
            .toIntArray()
    }
}
