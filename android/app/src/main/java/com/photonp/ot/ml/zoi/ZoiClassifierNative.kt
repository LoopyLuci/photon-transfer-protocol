package com.photonp.ot.ml.zoi

import com.photonp.ot.core.PhotonpNativeLibrary
import com.photonp.ot.ml.KeepForJni

/**
 * Zero-overhead inference for M5 (Shape–Colour Classifier).
 *
 * The weights are a PZM1 float32 MLP (see python/ml/photonp_ml/pzm.py), loaded
 * once into native memory. Inference runs in Rust with no LiteRT or TFLite
 * runtime, which keeps startup and memory use low on older devices.
 *
 * This class takes one cell as a flat vector and returns raw probabilities.
 * Splitting a tile into cells is done by [com.photonp.ot.ml.wrapper.ClassifierWrapper].
 */
@KeepForJni
class ZoiClassifierNative private constructor(
    private val handle: Long,
    val alphabetSize: Int,
) : AutoCloseable {

    /**
     * Returns a probability vector of length [alphabetSize]. The native side
     * applies the calibrated temperature passed at load time.
     *
     * [input] is one cell as 16 × 16 × 3 floats in [0, 1], row-major, RGB interleaved.
     */
    /** The native handle, for the photo reader. It is valid until [close] is called. */
    val nativeHandle: Long
        get() = handle

    fun forward(input: FloatArray): FloatArray = nativeForward(handle, input)

    override fun close() {
        nativeRelease(handle)
    }

    private external fun nativeForward(handle: Long, input: FloatArray): FloatArray
    private external fun nativeRelease(handle: Long)

    companion object {
        /**
         * Loads a PZM1 float32 classifier from [weights]. [temperature] is the
         * calibrated softmax temperature from train_m05.py.
         */
        fun load(
            weights: ByteArray,
            alphabetSize: Int,
            temperature: Float,
        ): ZoiClassifierNative {
            PhotonpNativeLibrary.requireAvailable()
            val handle = nativeCreate(weights, alphabetSize, temperature)
            require(handle != 0L) { "ZOI classifier handle creation failed" }
            return ZoiClassifierNative(handle, alphabetSize)
        }

        @JvmStatic
        private external fun nativeCreate(
            weights: ByteArray,
            alphabetSize: Int,
            temperature: Float,
        ): Long
    }
}
