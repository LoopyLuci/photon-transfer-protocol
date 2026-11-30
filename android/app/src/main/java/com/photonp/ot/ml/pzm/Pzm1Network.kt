package com.photonp.ot.ml.pzm

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * A fully connected network in the PZM1 format written by python/ml/photonp_ml/pzm.py.
 *
 * File layout, little-endian: the magic "PZM1", the version (1), the layer count and the
 * input dimension, each a uint32. Then, for each layer, its input size, output size and
 * activation (0 linear, 1 ReLU), followed by its weights (output-major float32) and its
 * biases. The writer folds input normalisation into the first layer, so [forward] takes
 * raw features.
 *
 * Pure Kotlin, on purpose: M6, M7 and M11 run without LiteRT, and this is the same
 * arithmetic as the Python reference that the tests compare against.
 */
class Pzm1Network private constructor(
    val inputDim: Int,
    val outputDim: Int,
    private val layers: List<Layer>,
) {
    private class Layer(
        val inDim: Int,
        val outDim: Int,
        val weights: FloatArray,
        val bias: FloatArray,
        val relu: Boolean,
    )

    /** Runs the network on [input], which must hold exactly [inputDim] values. */
    fun forward(input: FloatArray): FloatArray {
        require(input.size == inputDim) { "expected $inputDim inputs, got ${input.size}" }
        var h = input
        for (layer in layers) {
            val out = FloatArray(layer.outDim)
            for (o in 0 until layer.outDim) {
                var acc = layer.bias[o]
                val base = o * layer.inDim
                for (i in 0 until layer.inDim) acc += layer.weights[base + i] * h[i]
                out[o] = if (layer.relu && acc < 0f) 0f else acc
            }
            h = out
        }
        return h
    }

    companion object {
        private val MAGIC = "PZM1".toByteArray(Charsets.US_ASCII)
        private const val VERSION = 1
        private const val ACTIVATION_RELU = 1
        private const val FILE_HEADER_BYTES = 16
        private const val LAYER_HEADER_BYTES = 12

        /** Parses a PZM1 file, rejecting what the Python reader rejects. */
        fun parse(bytes: ByteArray): Pzm1Network {
            require(bytes.size >= FILE_HEADER_BYTES) { "PZM1 file is ${bytes.size} bytes, too short" }
            val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            val magic = ByteArray(4).also { buf.get(it) }
            require(magic.contentEquals(MAGIC)) { "not a PZM1 file" }
            val version = buf.int
            require(version == VERSION) { "PZM1 version $version is not supported" }
            val count = buf.int
            val inputDim = buf.int
            require(count >= 1 && inputDim >= 1) { "PZM1 file declares no layers or no inputs" }

            val layers = ArrayList<Layer>(count)
            var prev = inputDim
            repeat(count) {
                require(bytes.size - buf.position() >= LAYER_HEADER_BYTES) { "PZM1 file is truncated" }
                val inDim = buf.int
                val outDim = buf.int
                val activation = buf.int
                require(inDim == prev) { "PZM1 layer input $inDim does not follow output $prev" }
                require(outDim >= 1) { "PZM1 layer has no outputs" }
                val weightCount = inDim.toLong() * outDim
                require(weightCount * 4 + outDim * 4L <= bytes.size - buf.position()) {
                    "PZM1 file is truncated"
                }
                val weights = FloatArray(weightCount.toInt()) { buf.float }
                val bias = FloatArray(outDim) { buf.float }
                layers += Layer(inDim, outDim, weights, bias, relu = activation == ACTIVATION_RELU)
                prev = outDim
            }
            require(buf.position() == bytes.size) { "trailing bytes after the last PZM1 layer" }
            return Pzm1Network(inputDim, prev, layers)
        }
    }
}
