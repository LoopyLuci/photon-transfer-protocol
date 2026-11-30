package com.protonp.ot.ml.wrapper

import com.protonp.ot.core.ProtonpLogger
import com.protonp.ot.ml.ModelLoader
import com.protonp.ot.ml.model.Accelerator
import com.protonp.ot.ml.model.ChannelEstimate
import com.protonp.ot.ml.model.MlModelId
import com.protonp.ot.ml.pzm.Pzm1Network
import javax.inject.Inject
import javax.inject.Singleton

/**
 * M11 — Channel State Estimator. The class keeps its DI name, but the model is a window MLP
 * (see train_m11.py), not a transformer.
 *
 * Input: a window of [WINDOW] frames of [FEATURES] values each, oldest first, in the order
 * blur sigma (px), colour residual (dE00), SNR (dB), erasure indicator, decode indicator,
 * perspective (deg). Output: the channel state at the last frame. Pure Kotlin on the CPU.
 */
@Singleton
class ChannelTransformerWrapper @Inject constructor(
    loader: ModelLoader,
    logger: ProtonpLogger,
) : BaseModelWrapper<Any>(loader, logger, MlModelId.M11_CHANNEL_TRANSFORMER) {

    @Volatile private var network: Pzm1Network? = null

    override suspend fun buildInterpreter(accelerator: Accelerator): InterpreterHandle {
        val parsed = Pzm1Network.parse(loader.readBytes(modelId))
        require(parsed.inputDim == WINDOW * FEATURES && parsed.outputDim == TARGETS) {
            "M11 expects ${WINDOW * FEATURES} inputs and $TARGETS outputs, " +
                "got ${parsed.inputDim} and ${parsed.outputDim}"
        }
        network = parsed
        return object : InterpreterHandle {
            override fun close() {
                network = null
            }
        }
    }

    /**
     * Channel state at the last frame of [window], which holds [WINDOW] * [FEATURES] floats.
     * Outputs are clamped to the ranges the model was trained on.
     */
    fun estimate(window: FloatArray): ChannelEstimate {
        requireHandle()
        val net = requireNotNull(network) { "M11 not initialised" }
        require(window.size == WINDOW * FEATURES) {
            "M11 window must hold ${WINDOW * FEATURES} values, got ${window.size}"
        }
        val y = net.forward(window)
        return ChannelEstimate(
            blurSigmaPx = y[0].coerceIn(0f, 3f),
            colourShiftDe00 = y[1].coerceIn(0f, 15f),
            perspectiveDeg = y[2].coerceIn(0f, 30f),
            snrDb = y[3].coerceIn(10f, 40f),
            erasureRate = y[4].coerceIn(0f, 1f),
            decodeRate = y[5].coerceIn(0f, 1f),
        )
    }

    companion object {
        const val WINDOW = 8
        const val FEATURES = 6
        const val TARGETS = 6
    }
}
