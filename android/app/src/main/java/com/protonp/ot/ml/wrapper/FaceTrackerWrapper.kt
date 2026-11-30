package com.protonp.ot.ml.wrapper

import android.graphics.Bitmap
import com.protonp.ot.core.ProtonpLogger
import com.protonp.ot.ml.LiteRtHandle
import com.protonp.ot.ml.ModelLoader
import com.protonp.ot.ml.model.Accelerator
import com.protonp.ot.ml.model.FaceOrientation
import com.protonp.ot.ml.model.MlModelId
import javax.inject.Inject
import javax.inject.Singleton

/**
 * M8 — Face Tracker, single-frame orientation.
 *
 * Input: a 64 x 64 RGB face patch, scaled to fit. Output: the rotation phase at mid-exposure,
 * modulo a quarter turn, and the blur extent at the face's rim (train_m08.py). The decoder
 * resolves the quarter-turn. The model does not track identities, bounding boxes or
 * visibility, which FaceTrackState describes and which are not modelled.
 */
@Singleton
class FaceTrackerWrapper @Inject constructor(
    loader: ModelLoader,
    logger: ProtonpLogger,
) : BaseModelWrapper<Any>(loader, logger, MlModelId.M08_FACE_TRACKER) {

    @Volatile private var liteRt: LiteRtHandle? = null

    override suspend fun buildInterpreter(accelerator: Accelerator): InterpreterHandle {
        val file = loader.materialize(modelId)
        val handle = LiteRtHandle(
            modelPath = file.absolutePath,
            accelerator = accelerator,
            inputShape = intArrayOf(1, SIDE, SIDE, 3),
            outputShape = intArrayOf(1, 3),
        )
        liteRt = handle
        return object : InterpreterHandle {
            override fun close() = handle.close()
        }
    }

    /** Orientation of the face in [patch]. The patch is scaled to 64 x 64. */
    fun estimate(patch: Bitmap): FaceOrientation {
        requireHandle()
        val handle = requireNotNull(liteRt) { "M8 not initialised" }
        val (out, _) = handle.runSingle(patch, modelId)
        return FaceOrientation.fromNetworkOutputs(out[0], out[1], out[2])
    }

    companion object {
        const val SIDE = 64
    }
}
