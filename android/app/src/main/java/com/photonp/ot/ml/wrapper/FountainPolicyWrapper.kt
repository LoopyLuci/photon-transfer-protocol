package com.photonp.ot.ml.wrapper

import com.photonp.ot.core.PhotonpLogger
import com.photonp.ot.ml.ModelLoader
import com.photonp.ot.ml.model.Accelerator
import com.photonp.ot.ml.model.FountainPolicy
import com.photonp.ot.ml.model.MlModelId
import com.photonp.ot.ml.pzm.Pzm1Network
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.ceil
import kotlin.math.log2

/**
 * M7 — Fountain Degree Optimiser.
 *
 * Input: erasure rate, mean erasure burst length, and the source symbol count k. Output: the
 * predicted reception overhead for each distribution in the bank (train_m07.py). Pure Kotlin
 * on the CPU (PZM1).
 *
 * The codec can only use bank entry 0 today, because the packet header does not carry a
 * distribution id yet. [select] therefore chooses only among the ids passed in as supported.
 */
@Singleton
class FountainPolicyWrapper @Inject constructor(
    loader: ModelLoader,
    logger: PhotonpLogger,
) : BaseModelWrapper<Any>(loader, logger, MlModelId.M07_FOUNTAIN_POLICY) {

    @Volatile private var network: Pzm1Network? = null

    override suspend fun buildInterpreter(accelerator: Accelerator): InterpreterHandle {
        val parsed = Pzm1Network.parse(loader.readBytes(modelId))
        require(parsed.inputDim == FEATURES && parsed.outputDim == BANK_SIZE) {
            "M7 expects $FEATURES inputs and $BANK_SIZE outputs, got ${parsed.inputDim} and ${parsed.outputDim}"
        }
        network = parsed
        return object : InterpreterHandle {
            override fun close() {
                network = null
            }
        }
    }

    /** Predicted reception overhead for each bank distribution, given the channel and file size. */
    fun predictOverheads(erasureRate: Float, burstLength: Float, sourceSymbols: Int): FloatArray {
        requireHandle()
        val net = requireNotNull(network) { "M7 not initialised" }
        val k = sourceSymbols.coerceAtLeast(1)
        return net.forward(
            floatArrayOf(
                erasureRate.coerceIn(0f, 0.6f),
                log2(burstLength.coerceIn(1f, 8f)),
                log2(k.toFloat()),
            ),
        )
    }

    /**
     * The supported distribution with the lowest predicted overhead. [FountainPolicy.confidence]
     * is 0: M7 has no calibrated confidence, so none is reported.
     */
    fun select(
        erasureRate: Float,
        burstLength: Float,
        fileBytes: Long,
        supported: Set<Int>,
    ): FountainPolicy {
        require(supported.isNotEmpty() && supported.all { it in 0 until BANK_SIZE }) {
            "supported distributions must be a non-empty subset of 0 until $BANK_SIZE"
        }
        val sourceSymbols = ceil(fileBytes.toDouble() / SYMBOL_BYTES).toInt().coerceAtLeast(1)
        val overheads = predictOverheads(erasureRate, burstLength, sourceSymbols)
        val best = requireNotNull(supported.minByOrNull { overheads[it] })
        return FountainPolicy(
            distributionId = best,
            targetOverhead = overheads[best],
            recommendedSegmentBytes = SYMBOL_BYTES,
            confidence = 0f,
        )
    }

    companion object {
        const val FEATURES = 3
        const val BANK_SIZE = 4

        /** Packet payload length of the codec's default session (SessionConfig::default). */
        const val SYMBOL_BYTES = 7_500

        /** Distributions the codec can use today. Entry 0 is the codec's own distribution. */
        val CODEC_SUPPORTED: Set<Int> = setOf(0)
    }
}
