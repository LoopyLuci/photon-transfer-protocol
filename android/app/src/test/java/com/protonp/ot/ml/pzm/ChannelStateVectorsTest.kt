package com.protonp.ot.ml.pzm

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.floats.plusOrMinus
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import java.io.File

/**
 * Checks the shipped M11 weights against the reference vectors that train_m11.py writes to
 * core/tests/fixtures/ml. The Python side computes in float64 and this side in float32, so
 * the comparison uses a small absolute tolerance.
 */
class ChannelStateVectorsTest : FreeSpec({

    "shipped M11 weights" - {

        "reproduce the reference vectors" {
            val weights = File("src/main/assets/models/m11_channel_state.bin").readBytes()
            val json = File("../../core/tests/fixtures/ml/m11_vectors.json").readText()
            val net = Pzm1Network.parse(weights)

            val inputs = Regex("\"input\": \\[([^\\]]*)]").findAll(json).map { parseVector(it.groupValues[1]) }.toList()
            val outputs = Regex("\"output\": \\[([^\\]]*)]").findAll(json).map { parseVector(it.groupValues[1]) }.toList()
            inputs.size shouldBeGreaterThan 0
            outputs shouldHaveSize inputs.size

            for (case in inputs.indices) {
                val y = net.forward(inputs[case])
                y.size shouldBe outputs[case].size
                for (k in y.indices) {
                    withClue("case $case, output $k") {
                        y[k] shouldBe outputs[case][k].plusOrMinus(2e-3f)
                    }
                }
            }
        }
    }
})

private fun parseVector(numbers: String): FloatArray =
    numbers.split(',').map { it.trim() }.filter { it.isNotEmpty() }.map { it.toFloat() }.toFloatArray()
