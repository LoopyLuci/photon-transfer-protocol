package com.protonp.ot.ml.wrapper

import com.protonp.ot.core.ProtonpLogger
import com.protonp.ot.ml.ModelLoader
import com.protonp.ot.ml.erasure.ByteErasureEstimate
import com.protonp.ot.ml.erasure.ByteErasureModel
import com.protonp.ot.ml.model.Accelerator
import com.protonp.ot.ml.model.MlModelId
import com.protonp.ot.ml.model.SoftSymbolGrid
import com.protonp.ot.ml.pzm.Pzm1Network
import javax.inject.Inject
import javax.inject.Singleton

/**
 * M6 — Neural Inner Decoder: the body erasure predictor.
 *
 * Input: the M5 soft symbols of one tile. Output: for each body byte, the probability that
 * M5's hard decision for it is wrong. The Reed-Solomon decoder marks the most doubtful bytes
 * as erasures. This model does not decode anything, and the erasure-aware decoder is not in
 * this build, so no payload is produced from it yet.
 *
 * Pure Kotlin on the CPU (PZM1), so it needs no LiteRT and no accelerator.
 */
@Singleton
class NeuralLdpcWrapper @Inject constructor(
    loader: ModelLoader,
    logger: ProtonpLogger,
) : BaseModelWrapper<Any>(loader, logger, MlModelId.M06_NEURAL_LDPC) {

    @Volatile private var model: ByteErasureModel? = null

    override suspend fun buildInterpreter(accelerator: Accelerator): InterpreterHandle {
        model = ByteErasureModel(Pzm1Network.parse(loader.readBytes(modelId)))
        return object : InterpreterHandle {
            override fun close() {
                model = null
            }
        }
    }

    /** Erasure probability of every body byte of one tile. */
    fun predictErasures(softSymbols: SoftSymbolGrid): ByteErasureEstimate {
        requireHandle()
        val m = requireNotNull(model) { "M6 not initialised" }
        return m.predict(softSymbols)
    }
}
