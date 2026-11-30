package com.photonp.ot.ml.wrapper

import android.graphics.Bitmap
import com.photonp.ot.core.PhotonpConstants
import com.photonp.ot.core.PhotonpLogger
import com.photonp.ot.ml.LiteRtHandle
import com.photonp.ot.ml.ModelLoader
import com.photonp.ot.ml.model.Accelerator
import com.photonp.ot.ml.model.AperiodicTileDetection
import com.photonp.ot.ml.model.MlModelId
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin

/**
 * M2 — Tile Localiser.
 *
 * Model contract (python/ml/train_m02.py):
 *  input  : float32[1, 224, 224, 3], RGB in [-1, 1], frame resized to a square
 *  outputs: [present logit, cx, cy, cos, sin, scale]
 *    cx, cy : tile centre as fractions of the frame
 *    cos, sin : direction of the tile's top edge, from its top-left to top-right corner
 *    scale  : tile side as a fraction of the frame side
 *
 * The model finds at most one tile per frame. Fractions are taken in the
 * squashed input, so a non-square frame skews the corners. The caller should
 * pass a square crop of the frame.
 */
@Singleton
class LocaliserWrapper @Inject constructor(
    loader: ModelLoader,
    logger: PhotonpLogger,
) : BaseModelWrapper<Any>(loader, logger, MlModelId.M02_LOCALISER) {

    private var liteRt: LiteRtHandle? = null

    override suspend fun buildInterpreter(accelerator: Accelerator): InterpreterHandle {
        val file = loader.materialize(modelId)
        val handle = LiteRtHandle(
            modelPath = file.absolutePath,
            accelerator = accelerator,
            inputShape = intArrayOf(1, INPUT_SIDE, INPUT_SIDE, 3),
            outputShape = intArrayOf(1, OUTPUT_COUNT),
        )
        liteRt = handle
        return object : InterpreterHandle {
            override fun close() = handle.close()
        }
    }

    /** Returns the tile in [frame] if the model is confident there is one, else an empty list. */
    suspend fun localise(frame: Bitmap): List<AperiodicTileDetection> {
        requireHandle()
        val handle = requireNotNull(liteRt) { "${modelId.displayName} not initialised" }
        val (out, _) = handle.runSingle(frame, modelId)
        val presence = 1f / (1f + exp(-out[0]))
        if (presence < PhotonpConstants.MODEL_DECISION_THRESHOLD) return emptyList()

        val cx = out[1].coerceIn(0f, 1f)
        val cy = out[2].coerceIn(0f, 1f)
        val angle = atan2(out[4], out[3])
        val side = out[5].coerceIn(0f, 1f)
        val half = side / 2f
        // Corners clockwise from top-left, in the tile's own frame, then rotated by the angle.
        val local = arrayOf(
            floatArrayOf(-half, -half),
            floatArrayOf(half, -half),
            floatArrayOf(half, half),
            floatArrayOf(-half, half),
        )
        val c = cos(angle)
        val s = sin(angle)
        val xs = FloatArray(4) { i -> cx + local[i][0] * c - local[i][1] * s }
        val ys = FloatArray(4) { i -> cy + local[i][0] * s + local[i][1] * c }
        return listOf(
            AperiodicTileDetection(
                centroidX = cx,
                centroidY = cy,
                orientationRadians = angle,
                scaleFraction = side,
                confidence = presence,
                vertexXs = xs,
                vertexYs = ys,
                clusterLevel = 0,
            ),
        )
    }

    companion object {
        const val INPUT_SIDE: Int = 224
        const val OUTPUT_COUNT: Int = 6
    }
}
