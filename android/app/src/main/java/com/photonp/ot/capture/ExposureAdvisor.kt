package com.photonp.ot.capture

/**
 * One frame's lighting, measured on a grid of luma samples.
 *
 * [meanLuma] runs from 0 (black) to 255 (white). [darkFraction] is the share of
 * samples at or below [LightingSampler.DARK_LUMA] (ink and shadow).
 * [brightFraction] is the share at or above [LightingSampler.BRIGHT_LUMA]
 * (blown highlights and screen glare).
 */
data class LightingSample(
    val meanLuma: Float,
    val darkFraction: Float,
    val brightFraction: Float,
)

/** Measures [LightingSample]s on a sparse grid, so the cost stays low at 4K. */
object LightingSampler {

    /** Pixels between samples in each direction: about one sample per 256 pixels. */
    const val STRIDE: Int = 16
    const val DARK_LUMA: Int = 24
    const val BRIGHT_LUMA: Int = 250

    /** Reported for a frame with no samples. It sits in the working range, so it changes nothing. */
    private const val NEUTRAL_LUMA: Float = 128f

    /** [lumaAt] takes pixel coordinates and returns luma from 0 to 255. */
    fun measure(width: Int, height: Int, lumaAt: (Int, Int) -> Int): LightingSample {
        var count = 0
        var sum = 0L
        var dark = 0
        var bright = 0
        for (y in 0 until height step STRIDE) {
            for (x in 0 until width step STRIDE) {
                val luma = lumaAt(x, y)
                count++
                sum += luma
                if (luma <= DARK_LUMA) dark++
                if (luma >= BRIGHT_LUMA) bright++
            }
        }
        if (count == 0) return LightingSample(NEUTRAL_LUMA, 0f, 0f)
        return LightingSample(
            meanLuma = sum.toFloat() / count,
            darkFraction = dark.toFloat() / count,
            brightFraction = bright.toFloat() / count,
        )
    }
}

/** What the camera should change after one frame. A null field means leave it as it is. */
data class ExposureAdvice(
    val exposureIndex: Int? = null,
    val torchEnabled: Boolean? = null,
)

/**
 * Chooses exposure compensation and the torch from successive lighting samples,
 * so the scanner copes with dim rooms, glare and bright screens without help.
 *
 *  - Too dark (mean luma under [DARK_MEAN], or most of the frame in shadow): raise
 *    exposure one step.
 *  - Blown out (mean over [BRIGHT_MEAN], or more than [BRIGHT_FRACTION] of the frame
 *    near white): lower exposure one step.
 *  - A change needs [CONSECUTIVE_FRAMES] frames in a row, so a single odd frame
 *    cannot move the camera. It also waits [COOLDOWN_MS] after the previous change,
 *    so auto-exposure can settle.
 *  - Torch failover: once exposure is at its maximum and the scene has stayed dark
 *    for [TORCH_AFTER_MS], the torch goes on. When the scene is blown out with the
 *    torch on and exposure at its minimum, the torch goes off. Torch changes are at
 *    least [TORCH_COOLDOWN_MS] apart, so the light does not flicker.
 *
 * Not thread-safe: call [onSample] from one thread, in frame order.
 */
class ExposureAdvisor(
    private val minIndex: Int,
    private val maxIndex: Int,
    initialIndex: Int,
    private val torchAvailable: Boolean,
) {
    init {
        require(minIndex <= maxIndex) { "empty exposure range $minIndex..$maxIndex" }
    }

    /** The exposure compensation index the advisor expects the camera to be using. */
    var exposureIndex: Int = initialIndex.coerceIn(minIndex, maxIndex)
        private set

    private var darkFrames = 0
    private var brightFrames = 0
    private var lastChangeMs: Long? = null
    private var darkAtMaxSinceMs: Long? = null
    private var lastTorchChangeMs: Long? = null

    fun onSample(sample: LightingSample, nowMs: Long, torchOn: Boolean): ExposureAdvice {
        val dark = sample.meanLuma < DARK_MEAN || sample.darkFraction > DARK_FRACTION
        val bright = sample.meanLuma > BRIGHT_MEAN || sample.brightFraction > BRIGHT_FRACTION
        darkFrames = if (dark) darkFrames + 1 else 0
        brightFrames = if (bright) brightFrames + 1 else 0

        val settled = lastChangeMs?.let { nowMs - it >= COOLDOWN_MS } ?: true
        var changed = false
        if (settled) {
            if (brightFrames >= CONSECUTIVE_FRAMES && exposureIndex > minIndex) {
                exposureIndex--
                changed = true
            } else if (darkFrames >= CONSECUTIVE_FRAMES && exposureIndex < maxIndex) {
                exposureIndex++
                changed = true
            }
        }
        if (changed) {
            lastChangeMs = nowMs
            darkFrames = 0
            brightFrames = 0
        }

        val torch = if (torchAvailable) torchDecision(dark, bright, nowMs, torchOn) else null
        return ExposureAdvice(
            exposureIndex = if (changed) exposureIndex else null,
            torchEnabled = torch,
        )
    }

    private fun torchDecision(dark: Boolean, bright: Boolean, nowMs: Long, torchOn: Boolean): Boolean? {
        val darkAtMax = dark && exposureIndex >= maxIndex
        darkAtMaxSinceMs = if (darkAtMax) darkAtMaxSinceMs ?: nowMs else null

        val wantOn = !torchOn && darkAtMax && nowMs - (darkAtMaxSinceMs ?: nowMs) >= TORCH_AFTER_MS
        val wantOff = torchOn && bright && exposureIndex <= minIndex && brightFrames >= CONSECUTIVE_FRAMES
        val torchSettled = lastTorchChangeMs?.let { nowMs - it >= TORCH_COOLDOWN_MS } ?: true
        if (!torchSettled || !(wantOn || wantOff)) return null

        lastTorchChangeMs = nowMs
        return wantOn
    }

    companion object {
        /** Mean luma below this counts as too dark. */
        const val DARK_MEAN: Float = 70f

        /** Share of samples in shadow above this also counts as too dark. */
        const val DARK_FRACTION: Float = 0.6f

        /** Mean luma above this counts as blown out. */
        const val BRIGHT_MEAN: Float = 210f

        /** Share of samples near white above this also counts as blown out. */
        const val BRIGHT_FRACTION: Float = 0.25f

        const val CONSECUTIVE_FRAMES: Int = 3
        const val COOLDOWN_MS: Long = 800L
        const val TORCH_AFTER_MS: Long = 2_500L
        const val TORCH_COOLDOWN_MS: Long = 5_000L
    }
}
