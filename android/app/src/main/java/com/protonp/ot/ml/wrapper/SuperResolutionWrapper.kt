package com.protonp.ot.ml.wrapper

import android.graphics.Bitmap
import com.protonp.ot.core.ProtonpLogger
import com.protonp.ot.ml.LiteRtHandle
import com.protonp.ot.ml.ModelLoader
import com.protonp.ot.ml.model.Accelerator
import com.protonp.ot.ml.model.MlModelId
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.roundToInt

/**
 * M3 — Super-Resolution Restorer.
 *
 * Model contract (python/ml/train_m03.py):
 *  input  : float32[1, 64, 64, 3], RGB in [-1, 1]
 *  output : float32[1, 128, 128, 3], RGB in [-1, 1], a 2x restoration
 *
 * The model is not conditioned on blur and has no decode-in-the-loop term yet.
 * Callers must not treat its output as decode-verified.
 */
@Singleton
class SuperResolutionWrapper @Inject constructor(
    loader: ModelLoader,
    logger: ProtonpLogger,
) : BaseModelWrapper<Any>(loader, logger, MlModelId.M03_SUPER_RESOLUTION) {

    private var liteRt: LiteRtHandle? = null

    override suspend fun buildInterpreter(accelerator: Accelerator): InterpreterHandle {
        val file = loader.materialize(modelId)
        val handle = LiteRtHandle(
            modelPath = file.absolutePath,
            accelerator = accelerator,
            inputShape = intArrayOf(1, INPUT_SIDE, INPUT_SIDE, 3),
            outputShape = intArrayOf(1, OUTPUT_SIDE, OUTPUT_SIDE, 3),
        )
        liteRt = handle
        return object : InterpreterHandle {
            override fun close() = handle.close()
        }
    }

    /** Restores [patch] (resized to 64 × 64) to a 128 × 128 ARGB bitmap. */
    suspend fun restore(patch: Bitmap): Bitmap {
        requireHandle()
        val handle = requireNotNull(liteRt) { "${modelId.displayName} not initialised" }
        val (out, _) = handle.runSingle(patch, modelId)
        val pixels = IntArray(OUTPUT_SIDE * OUTPUT_SIDE) { i ->
            val r = toByte(out[3 * i])
            val g = toByte(out[3 * i + 1])
            val b = toByte(out[3 * i + 2])
            (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
        return Bitmap.createBitmap(pixels, OUTPUT_SIDE, OUTPUT_SIDE, Bitmap.Config.ARGB_8888)
    }

    private fun toByte(signed: Float): Int =
        ((signed.coerceIn(-1f, 1f) + 1f) * 127.5f).roundToInt()

    companion object {
        const val INPUT_SIDE: Int = 64
        const val OUTPUT_SIDE: Int = 128
    }
}
