package com.protonp.ot.ml.wrapper

import android.graphics.Bitmap
import com.protonp.ot.core.ProtonpConstants
import com.protonp.ot.core.ProtonpLogger
import com.protonp.ot.ml.ModelLoader
import com.protonp.ot.ml.model.Accelerator
import com.protonp.ot.ml.model.MlModelId
import com.protonp.ot.ml.model.SoftSymbolGrid
import com.protonp.ot.ml.model.SoftSymbolProbabilities
import com.protonp.ot.ml.model.softSymbolsOf
import com.protonp.ot.ml.zoi.ZoiClassifierNative
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * M5 — Shape–Colour Classifier (ZOI).
 *
 * Classifies one cell at a time. The input is a 16 × 16 RGB crop of a single
 * cell, and the output is soft probabilities over the Dense64 alphabet
 * (symbol = colour << 4 | shape). It runs entirely through [ZoiClassifierNative],
 * with no LiteRT runtime at inference time.
 *
 * The network is a 768 → 128 → 64 MLP stored as PZM1 f32 weights. It is trained
 * and exported by python/ml/train_m05.py, which also fits the temperature in
 * [ProtonpConstants.MODEL_TEMPERATURE].
 */
@Singleton
class ClassifierWrapper @Inject constructor(
    loader: ModelLoader,
    logger: ProtonpLogger,
) : BaseModelWrapper<Any>(loader, logger, MlModelId.M05_CLASSIFIER) {

    @Volatile private var native: ZoiClassifierNative? = null

    override suspend fun buildInterpreter(accelerator: Accelerator): InterpreterHandle {
        require(accelerator == Accelerator.ZERO_OVERHEAD_NATIVE) {
            "M5 only supports ZOI"
        }
        val weights = loader.readBytes(modelId)
        val instance = ZoiClassifierNative.load(
            weights = weights,
            alphabetSize = ProtonpConstants.SYMBOL_ALPHABET_SIZE_DENSE,
            temperature = ProtonpConstants.MODEL_TEMPERATURE,
        )
        native = instance
        return object : InterpreterHandle {
            override fun close() = instance.close()
        }
    }

    /**
     * Classifies every cell of a rectified tile. [tile] must be square and at
     * least [CELLS_PER_SIDE] px per side. Each cell is sampled to the 16 × 16
     * model input at cell-relative pixel centres, so the cell size does not
     * need to be exactly 16 px.
     *
     * Calibration is not applied yet: M4's transform is not wired into the M5
     * input. This is a known gap, so colour errors are not corrected here.
     */
    suspend fun classifyTile(tile: Bitmap): SoftSymbolGrid = withContext(Dispatchers.Default) {
        val n = requireNotNull(native) { "M5 not initialised" }
        require(tile.width == tile.height && tile.width >= CELLS_PER_SIDE) {
            "M5 needs a square tile of at least $CELLS_PER_SIDE px, got ${tile.width}x${tile.height}"
        }
        val side = ProtonpConstants.MODEL_CELL_INPUT_SIZE
        val cellPx = tile.width / CELLS_PER_SIDE
        val pixels = IntArray(tile.width * tile.height)
        tile.getPixels(pixels, 0, tile.width, 0, 0, tile.width, tile.height)

        val input = FloatArray(side * side * 3)
        val cells = ArrayList<SoftSymbolProbabilities>(CELLS_PER_SIDE * CELLS_PER_SIDE)
        for (row in 0 until CELLS_PER_SIDE) {
            for (col in 0 until CELLS_PER_SIDE) {
                fillCellInput(pixels, tile.width, col * cellPx, row * cellPx, cellPx, side, input)
                cells += softSymbolsOf(n.forward(input))
            }
        }
        SoftSymbolGrid(cells, CELLS_PER_SIDE, CELLS_PER_SIDE)
    }

    private fun fillCellInput(
        pixels: IntArray,
        stride: Int,
        originX: Int,
        originY: Int,
        cellPx: Int,
        side: Int,
        out: FloatArray,
    ) {
        var idx = 0
        for (v in 0 until side) {
            val y = originY + ((v + 0.5f) * cellPx / side).toInt()
            for (u in 0 until side) {
                val x = originX + ((u + 0.5f) * cellPx / side).toInt()
                val p = pixels[y * stride + x]
                out[idx++] = ((p shr 16) and 0xFF) / 255f
                out[idx++] = ((p shr 8) and 0xFF) / 255f
                out[idx++] = (p and 0xFF) / 255f
            }
        }
    }

    companion object {
        /** The codec tile is a 64 × 64 grid of cells (core/src/cgg.rs). */
        const val CELLS_PER_SIDE: Int = 64
    }
}
