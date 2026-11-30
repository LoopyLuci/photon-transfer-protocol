package com.protonp.ot.ml.wrapper

import android.graphics.Bitmap
import com.protonp.ot.core.ProtonpLogger
import com.protonp.ot.ml.LiteRtHandle
import com.protonp.ot.ml.ModelLoader
import com.protonp.ot.ml.model.Accelerator
import com.protonp.ot.ml.model.MlModelId
import com.protonp.ot.ml.model.PrintDefect
import com.protonp.ot.ml.model.PrintDefectReport
import com.protonp.ot.ml.model.PrintDefectType
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.abs
import kotlin.math.exp

/**
 * M12 — Print Defect Inspector.
 *
 * Input: a 128 x 128 RGB crop of a printed mosaic. Output: six presence logits, then six
 * severity logits, in the order of [TYPES] (train_m12.py). A defect is reported when its
 * presence is at least 0.5. The page is printable when no reported defect has severity of at
 * least 0.5. The model does not localise defects, so each one covers the whole crop.
 */
@Singleton
class DefectInspectorWrapper @Inject constructor(
    loader: ModelLoader,
    logger: ProtonpLogger,
) : BaseModelWrapper<Any>(loader, logger, MlModelId.M12_DEFECT_INSPECTOR) {

    @Volatile private var liteRt: LiteRtHandle? = null

    override suspend fun buildInterpreter(accelerator: Accelerator): InterpreterHandle {
        val file = loader.materialize(modelId)
        val handle = LiteRtHandle(
            modelPath = file.absolutePath,
            accelerator = accelerator,
            inputShape = intArrayOf(1, SIDE, SIDE, 3),
            outputShape = intArrayOf(1, 2 * TYPES.size),
        )
        liteRt = handle
        return object : InterpreterHandle {
            override fun close() = handle.close()
        }
    }

    /** Inspects [crop]. The crop is scaled to 128 x 128. */
    fun inspect(crop: Bitmap): PrintDefectReport {
        requireHandle()
        val handle = requireNotNull(liteRt) { "M12 not initialised" }
        val (out, _) = handle.runSingle(crop, modelId)

        val defects = ArrayList<PrintDefect>()
        var printable = true
        var decisiveness = 0f
        for (j in TYPES.indices) {
            val presence = sigmoid(out[j])
            val severity = sigmoid(out[TYPES.size + j])
            decisiveness += abs(2f * presence - 1f)
            if (presence >= 0.5f) {
                defects += PrintDefect(
                    type = TYPES[j],
                    severity = severity,
                    boundingBoxNormalised = WHOLE_CROP.copyOf(),
                )
                if (severity >= 0.5f) printable = false
            }
        }
        return PrintDefectReport(
            isPrintable = printable,
            defects = defects,
            overallConfidence = decisiveness / TYPES.size,
        )
    }

    private fun sigmoid(x: Float): Float = 1f / (1f + exp(-x))

    companion object {
        const val SIDE = 128

        /** Order of the presence and severity outputs. Matches train_m12.py DEFECTS. */
        val TYPES: List<PrintDefectType> = listOf(
            PrintDefectType.INK_BLEED,
            PrintDefectType.COLOR_MISREGISTRATION,
            PrintDefectType.MISSING_TILE,
            PrintDefectType.SMUDGE,
            PrintDefectType.FOLD_CREASE,
            PrintDefectType.SPECULAR_HOTSPOT,
        )

        private val WHOLE_CROP = floatArrayOf(0f, 0f, 1f, 1f)
    }
}
