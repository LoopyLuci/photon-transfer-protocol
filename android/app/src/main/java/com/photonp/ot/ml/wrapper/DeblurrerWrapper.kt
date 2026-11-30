package com.photonp.ot.ml.wrapper

import android.graphics.Bitmap
import com.photonp.ot.core.PhotonpLogger
import com.photonp.ot.ml.LiteRtHandle
import com.photonp.ot.ml.ModelLoader
import com.photonp.ot.ml.model.Accelerator
import com.photonp.ot.ml.model.MlModelId
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.roundToInt

/**
 * M9 — Motion Deblurrer.
 *
 * Input: a 64 x 64 face patch as RGB in [-1, 1], plus a fourth plane holding the rotation
 * during the exposure divided by [MAX_BLUR_ANGLE_RAD] (train_m09.py). Output: the deblurred
 * RGB patch, returned as a 64 x 64 bitmap.
 */
@Singleton
class DeblurrerWrapper @Inject constructor(
    loader: ModelLoader,
    logger: PhotonpLogger,
) : BaseModelWrapper<Any>(loader, logger, MlModelId.M09_DEBLURRER) {

    @Volatile private var liteRt: LiteRtHandle? = null

    override suspend fun buildInterpreter(accelerator: Accelerator): InterpreterHandle {
        val file = loader.materialize(modelId)
        val handle = LiteRtHandle(
            modelPath = file.absolutePath,
            accelerator = accelerator,
            inputShape = intArrayOf(1, SIDE, SIDE, 4),
            outputShape = intArrayOf(1, SIDE, SIDE, 3),
        )
        liteRt = handle
        return object : InterpreterHandle {
            override fun close() = handle.close()
        }
    }

    /** Deblurs [patch], given the total rotation during the exposure in radians. */
    fun deblur(patch: Bitmap, rotationRad: Float): Bitmap {
        requireHandle()
        val handle = requireNotNull(liteRt) { "M9 not initialised" }

        val scaled = Bitmap.createScaledBitmap(patch, SIDE, SIDE, true)
        val pixels = IntArray(SIDE * SIDE)
        scaled.getPixels(pixels, 0, SIDE, 0, 0, SIDE, SIDE)
        if (scaled !== patch) scaled.recycle()

        val plane = (rotationRad / MAX_BLUR_ANGLE_RAD).coerceIn(0f, 1f)
        val input = FloatArray(SIDE * SIDE * 4)
        for (i in pixels.indices) {
            val p = pixels[i]
            input[4 * i] = ((p shr 16) and 0xFF) / 127.5f - 1f
            input[4 * i + 1] = ((p shr 8) and 0xFF) / 127.5f - 1f
            input[4 * i + 2] = (p and 0xFF) / 127.5f - 1f
            input[4 * i + 3] = plane
        }

        val out = handle.runFloats(input)
        val result = IntArray(SIDE * SIDE)
        for (i in result.indices) {
            val r = toByte(out[3 * i])
            val g = toByte(out[3 * i + 1])
            val b = toByte(out[3 * i + 2])
            result[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
        return Bitmap.createBitmap(result, SIDE, SIDE, Bitmap.Config.ARGB_8888)
    }

    private fun toByte(v: Float): Int = ((v + 1f) * 127.5f).roundToInt().coerceIn(0, 255)

    companion object {
        const val SIDE = 64

        /** The largest exposure rotation the model was trained on (train_m09.py MAX_BLUR_ANGLE). */
        const val MAX_BLUR_ANGLE_RAD = 0.08f
    }
}
