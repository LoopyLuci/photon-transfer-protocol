package com.protonp.ot.ml.wrapper

import com.protonp.ot.core.ProtonpLogger
import com.protonp.ot.ml.ModelLoader
import com.protonp.ot.ml.model.Accelerator
import com.protonp.ot.ml.model.MlModelId
import javax.inject.Inject
import javax.inject.Singleton

/**
 * M2 — Tile Localiser.
 *
 * Detects the bounding box of the CGG symbol grid in a captured frame.
 * Runs on GPU or XNNPACK. Lifecycle only: inference is not wired up yet, so
 * the bridge reports M2 as unavailable.
 */
@Singleton
class LocaliserWrapper @Inject constructor(
    loader: ModelLoader,
    logger: ProtonpLogger,
) : BaseModelWrapper<Any>(loader, logger, MlModelId.M02_LOCALISER) {

    override suspend fun buildInterpreter(accelerator: Accelerator): InterpreterHandle {
        loader.readBytes(modelId)
        return object : InterpreterHandle {
            override fun close() {}
        }
    }
}
