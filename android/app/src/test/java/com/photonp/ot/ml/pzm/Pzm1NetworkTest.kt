package com.photonp.ot.ml.pzm

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.floats.plusOrMinus
import io.kotest.matchers.shouldBe
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** One layer as written to a PZM1 file. [weights] are output-major: row o is weights[o * in + i]. */
private class PzmLayerSpec(
    val outDim: Int,
    val activation: Int,
    val weights: FloatArray,
    val bias: FloatArray,
)

private fun pzmBytes(inputDim: Int, specs: List<PzmLayerSpec>): ByteArray {
    val size = 16 + specs.sumOf { 12 + 4 * it.weights.size + 4 * it.bias.size }
    val buf = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)
    buf.put("PZM1".toByteArray(Charsets.US_ASCII))
    buf.putInt(1)
    buf.putInt(specs.size)
    buf.putInt(inputDim)
    var inDim = inputDim
    for (spec in specs) {
        buf.putInt(inDim)
        buf.putInt(spec.outDim)
        buf.putInt(spec.activation)
        spec.weights.forEach { buf.putFloat(it) }
        spec.bias.forEach { buf.putFloat(it) }
        inDim = spec.outDim
    }
    return buf.array()
}

private fun twoLayerNetworkBytes(): ByteArray = pzmBytes(
    inputDim = 2,
    specs = listOf(
        PzmLayerSpec(outDim = 2, activation = 1, weights = floatArrayOf(1f, -1f, 0.5f, 2f), bias = floatArrayOf(0f, -1f)),
        PzmLayerSpec(outDim = 1, activation = 0, weights = floatArrayOf(3f, -1f), bias = floatArrayOf(0.5f)),
    ),
)

class Pzm1NetworkTest : FreeSpec({

    "forward pass" - {

        "matches a hand-computed two-layer network" {
            val net = Pzm1Network.parse(twoLayerNetworkBytes())
            net.inputDim shouldBe 2
            net.outputDim shouldBe 1

            // h1 = relu([2 - 1 + 0, 1 + 2 - 1]) = [1, 2]; out = 3 - 2 + 0.5 = 1.5
            net.forward(floatArrayOf(2f, 1f))[0] shouldBe 1.5f.plusOrMinus(1e-6f)
            // h1 = relu([-2, -2]) = [0, 0]; out = 0.5
            net.forward(floatArrayOf(-2f, 0f))[0] shouldBe 0.5f.plusOrMinus(1e-6f)
        }
    }

    "parse rejects malformed files" - {

        "wrong magic" {
            val bytes = twoLayerNetworkBytes()
            bytes[0] = 'X'.code.toByte()
            shouldThrow<IllegalArgumentException> { Pzm1Network.parse(bytes) }
        }

        "trailing bytes" {
            shouldThrow<IllegalArgumentException> {
                Pzm1Network.parse(twoLayerNetworkBytes() + byteArrayOf(0))
            }
        }

        "forward with the wrong input size" {
            val net = Pzm1Network.parse(twoLayerNetworkBytes())
            shouldThrow<IllegalArgumentException> { net.forward(floatArrayOf(1f)) }
        }
    }
})
