package com.protonp.ot.ml.wrapper

import com.protonp.ot.core.ProtonpLogger
import com.protonp.ot.ml.ModelLoader
import com.protonp.ot.ml.model.Accelerator
import com.protonp.ot.ml.model.MlModelId
import javax.inject.Inject
import javax.inject.Singleton

/**
 * M12 — Print Defect Inspector.
 *
 * Inspects printed SPC pages for defects (smudges, misalignments) that
 * could affect decode accuracy. Runs on GPU or NNAPI.
 */
@Singleton
class DefectInspectorWrapper @Inject constructor(
    loader: ModelLoader,
    logger: ProtonpLogger,
) : BaseModelWrapper<Any>(loader, logger, MlModelId.M12_DEFECT_INSPECTOR) {

    override suspend fun buildInterpreter(accelerator: Accelerator): InterpreterHandle {
        val weights = loader.readBytes(modelId)
        return object : InterpreterHandle {
            override fun close() {}
        }
    }
}
