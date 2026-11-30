package com.photonp.ot.capture

import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.shouldBe

private fun lighting(mean: Float, dark: Float = 0f, bright: Float = 0f) =
    LightingSample(meanLuma = mean, darkFraction = dark, brightFraction = bright)

private val DARK_SCENE = lighting(mean = 30f)
private val BRIGHT_SCENE = lighting(mean = 150f, bright = 0.35f)
private val WORKING_SCENE = lighting(mean = 120f)

class ExposureAdvisorTest : FreeSpec({

    "lighting sampler" - {

        "a uniformly bright frame reads as bright" {
            val sample = LightingSampler.measure(64, 64) { _, _ -> 250 }
            sample.meanLuma shouldBe 250f
            sample.brightFraction shouldBe 1f
            sample.darkFraction shouldBe 0f
        }

        "half a frame in shadow reads as half dark" {
            val sample = LightingSampler.measure(64, 64) { x, _ -> if (x < 32) 10 else 200 }
            sample.darkFraction shouldBe 0.5f
            sample.brightFraction shouldBe 0f
            sample.meanLuma shouldBe 105f
        }

        "an empty frame reads as neutral" {
            LightingSampler.measure(0, 0) { _, _ -> 0 } shouldBe LightingSample(128f, 0f, 0f)
        }
    }

    "exposure advisor" - {

        "a steady scene in the working range changes nothing" {
            val advisor = ExposureAdvisor(minIndex = -6, maxIndex = 6, initialIndex = 0, torchAvailable = true)
            var now = 0L
            repeat(20) {
                advisor.onSample(WORKING_SCENE, now, torchOn = false) shouldBe ExposureAdvice()
                now += 100
            }
            advisor.exposureIndex shouldBe 0
        }

        "a single dark frame does not move the exposure" {
            val advisor = ExposureAdvisor(minIndex = -6, maxIndex = 6, initialIndex = 0, torchAvailable = true)
            advisor.onSample(DARK_SCENE, nowMs = 0L, torchOn = false) shouldBe ExposureAdvice()
            advisor.exposureIndex shouldBe 0
        }

        "three dark frames in a row raise the exposure one step" {
            val advisor = ExposureAdvisor(minIndex = -6, maxIndex = 6, initialIndex = 0, torchAvailable = true)
            advisor.onSample(DARK_SCENE, 0L, torchOn = false) shouldBe ExposureAdvice()
            advisor.onSample(DARK_SCENE, 100L, torchOn = false) shouldBe ExposureAdvice()
            advisor.onSample(DARK_SCENE, 200L, torchOn = false) shouldBe ExposureAdvice(exposureIndex = 1)
            advisor.exposureIndex shouldBe 1
        }

        "blown-out frames lower the exposure, and a bright share alone is enough" {
            val advisor = ExposureAdvisor(minIndex = -6, maxIndex = 6, initialIndex = 2, torchAvailable = true)
            var now = 0L
            repeat(2) {
                advisor.onSample(BRIGHT_SCENE, now, torchOn = false) shouldBe ExposureAdvice()
                now += 100
            }
            advisor.onSample(BRIGHT_SCENE, now, torchOn = false) shouldBe ExposureAdvice(exposureIndex = 1)
        }

        "a change waits out the cooldown before the next one" {
            val advisor = ExposureAdvisor(minIndex = -6, maxIndex = 6, initialIndex = 0, torchAvailable = true)
            var now = 0L
            repeat(3) {
                advisor.onSample(DARK_SCENE, now, torchOn = false)
                now += 100
            }
            advisor.exposureIndex shouldBe 1

            // Still dark, but inside the 800 ms cooldown that began at t = 200.
            while (now < 1_000L) {
                advisor.onSample(DARK_SCENE, now, torchOn = false)
                now += 100
            }
            advisor.exposureIndex shouldBe 1

            advisor.onSample(DARK_SCENE, now, torchOn = false) shouldBe ExposureAdvice(exposureIndex = 2)
        }

        "exposure never leaves its range" {
            val advisor = ExposureAdvisor(minIndex = 0, maxIndex = 1, initialIndex = 1, torchAvailable = false)
            var now = 0L
            repeat(10) {
                advisor.onSample(DARK_SCENE, now, torchOn = false) shouldBe ExposureAdvice()
                now += 1_000
            }
            advisor.exposureIndex shouldBe 1
        }

        "a dark scene at maximum exposure switches the torch on after the dwell time" {
            val advisor = ExposureAdvisor(minIndex = -2, maxIndex = 0, initialIndex = 0, torchAvailable = true)
            var now = 0L
            var last = ExposureAdvice()
            while (now <= 2_500L) {
                last = advisor.onSample(DARK_SCENE, now, torchOn = false)
                now += 100
            }
            last shouldBe ExposureAdvice(torchEnabled = true)
        }

        "the torch is never requested when the camera has no flash" {
            val advisor = ExposureAdvisor(minIndex = -2, maxIndex = 0, initialIndex = 0, torchAvailable = false)
            var now = 0L
            repeat(60) {
                advisor.onSample(DARK_SCENE, now, torchOn = false).torchEnabled shouldBe null
                now += 100
            }
        }

        "a blown-out scene with the torch on switches it off at minimum exposure" {
            val advisor = ExposureAdvisor(minIndex = -2, maxIndex = 0, initialIndex = -2, torchAvailable = true)
            var now = 0L
            var last = ExposureAdvice()
            repeat(3) {
                last = advisor.onSample(BRIGHT_SCENE, now, torchOn = true)
                now += 100
            }
            last shouldBe ExposureAdvice(torchEnabled = false)
        }
    }
})
