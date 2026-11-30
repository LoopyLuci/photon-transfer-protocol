package com.protonp.ot.ml.model

import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.floats.plusOrMinus
import io.kotest.matchers.shouldBe
import kotlin.math.PI

class FaceOrientationTest : FreeSpec({

    "M8 network outputs" - {

        "zero phase when cos 4φ is 1 and sin 4φ is 0" {
            FaceOrientation.fromNetworkOutputs(1f, 0f, 2f).phaseModQuarterTurnRadians shouldBe 0f.plusOrMinus(1e-6f)
        }

        "an eighth of a turn when 4φ is a quarter turn" {
            // 4φ = π/2 gives φ = π/8, which is 22.5 degrees.
            FaceOrientation.fromNetworkOutputs(0f, 1f, 2f).phaseModQuarterTurnRadians shouldBe
                (PI / 8).toFloat().plusOrMinus(1e-6f)
        }

        "a negative phase when sin 4φ is negative" {
            FaceOrientation.fromNetworkOutputs(0f, -1f, 2f).phaseModQuarterTurnRadians shouldBe
                (-PI / 8).toFloat().plusOrMinus(1e-6f)
        }

        "phase stays within a quarter turn" {
            // Any 4φ maps into (-π/4, π/4], so the reported phase is never outside a quarter turn.
            val phase = FaceOrientation.fromNetworkOutputs(-1f, 0f, 2f).phaseModQuarterTurnRadians
            (phase <= PI.toFloat() / 4f + 1e-6f) shouldBe true
            (phase > -PI.toFloat() / 4f - 1e-6f) shouldBe true
        }

        "negative blur is clamped to zero" {
            FaceOrientation.fromNetworkOutputs(1f, 0f, -0.5f).blurExtentPx shouldBe 0f
        }
    }
})
