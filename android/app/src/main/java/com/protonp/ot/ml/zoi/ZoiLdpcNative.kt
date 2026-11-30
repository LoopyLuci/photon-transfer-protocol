package com.protonp.ot.ml.zoi

import com.protonp.ot.core.ProtonpNativeLibrary
import com.protonp.ot.ml.KeepForJni
import com.protonp.ot.ml.model.SoftSymbolGrid

/**
 * Zero-overhead inference for M6 (Neural Inner Decoder).
 *
 * Two native kernels are exposed:
 *  - [boostedNmsDecode] for bulk inner-code decoding using learned
 *    min-sum offset/slope parameters.
 *  - [messagePassingTransformerDecode] for short, critical root-layer blocks.
 *
 * Both accept the tile's M5 output ([SoftSymbolGrid], flattened row-major) and
 * return corrected bytes. The native kernels are not implemented in this build,
 * so loading or calling them fails and M6 reports itself unavailable.
 * The parity-check matrix is selected by [parityCheckMatrixId] and must have
 * been pre-loaded into the native core by [ProtonpCodec] during session setup.
 */
@KeepForJni
class ZoiLdpcNative private constructor(private val handle: Long) : AutoCloseable {

    /**
     * Boosted neural min-sum decoder. Fast, low memory, suitable for every
     * payload tile.
     */
    fun boostedNmsDecode(
        softSymbols: SoftSymbolGrid,
        parityCheckMatrixId: Int,
        maxIterations: Int = 32,
    ): ByteArray = nativeBoostedNms(
        handle,
        softSymbols.flatProbabilities(),
        parityCheckMatrixId,
        maxIterations,
    )

    /**
     * Message-passing transformer decoder. Higher latency, used only for
     * RFL root-level blocks that carry file metadata.
     */
    fun messagePassingTransformerDecode(
        softSymbols: SoftSymbolGrid,
        parityCheckMatrixId: Int,
        maxIterations: Int = 16,
    ): ByteArray = nativeMessagePassingTransformer(
        handle,
        softSymbols.flatProbabilities(),
        parityCheckMatrixId,
        maxIterations,
    )

    override fun close() {
        nativeRelease(handle)
    }

    private external fun nativeBoostedNms(
        handle: Long,
        probabilities: FloatArray,
        parityCheckMatrixId: Int,
        maxIterations: Int,
    ): ByteArray

    private external fun nativeMessagePassingTransformer(
        handle: Long,
        probabilities: FloatArray,
        parityCheckMatrixId: Int,
        maxIterations: Int,
    ): ByteArray

    private external fun nativeRelease(handle: Long)

    companion object {
        fun load(learnedParameters: ByteArray): ZoiLdpcNative {
            ProtonpNativeLibrary.requireAvailable()
            val handle = nativeCreate(learnedParameters)
            require(handle != 0L) { "ZOI LDPC handle creation failed" }
            return ZoiLdpcNative(handle)
        }

        @JvmStatic
        private external fun nativeCreate(learnedParameters: ByteArray): Long
    }
}
