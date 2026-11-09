package com.protonp.ot.ml.wrapper

import com.protonp.ot.core.ProtonpLogger
import com.protonp.ot.ml.ModelLoader
import com.protonp.ot.ml.model.Accelerator
import com.protonp.ot.ml.model.MlModelId
import javax.inject.Inject
import javax.inject.Singleton

/**
 * M7 — Fountain Degree Optimiser.
 *
 * Predicts the optimal fountain coding degree based on current channel
 * conditions. Runs on GPU or NNAPI.
 */
@Singleton
class FountainPolicyWrapper @Inject constructor(
    loader: ModelLoader,
    logger: ProtonpLogger,
) : BaseModelWrapper<Any>(loader, logger, MlModelId.M07_FOUNTAIN_POLICY) {

    override suspend fun buildInterpreter(accelerator: Accelerator): InterpreterHandle {
        val weights = loader.readBytes(modelId)
        return object : InterpreterHandle {
            override fun close() {}
        }
    }
}
