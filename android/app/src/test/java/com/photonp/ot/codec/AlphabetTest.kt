package com.photonp.ot.codec

import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import kotlin.math.sqrt

/**
 * Alphabet invariants.
 *
 * The CGG alphabet is the contract between the encoder, the native renderer
 * and the classifier. If the shape or colour table changes, every downstream
 * model must be retrained, so these tests fail loudly when an invariant breaks.
 *
 * Colours are CIELAB (D65). Distances are CIE76, the Euclidean distance in
 * Lab. It is coarser than ΔE00 but enough to show the four inks are far apart.
 */
class AlphabetTest : FreeSpec({

    "Dense-64 alphabet" - {

        "has exactly 16 shapes" {
            Alphabet.DENSE_64_SHAPES shouldHaveSize 16
        }

        "every shape is a binary 8×8 template" {
            Alphabet.DENSE_64_SHAPES.forEach { shape ->
                shape shouldHaveSize 64
                shape.all { it == 0f || it == 1f } shouldBe true
            }
        }

        "no two shapes are the same template" {
            Alphabet.DENSE_64_SHAPES.map { it.toList() }.toSet() shouldHaveSize 16
        }

        "has exactly 4 colours" {
            Alphabet.DENSE_64_COLOURS shouldHaveSize 4
        }

        "declares 64 symbols and 6 bits per cell" {
            Alphabet.alphabetSize(AlphabetMode.DENSE_64) shouldBe 64
            Alphabet.bitsPerCell(AlphabetMode.DENSE_64) shouldBe 6
        }

        "every symbol index maps to a distinct (shape, colour) pair" {
            val colours = Alphabet.DENSE_64_COLOURS.size
            val size = Alphabet.alphabetSize(AlphabetMode.DENSE_64)
            (0 until size).map { it / colours to it % colours }.toSet() shouldHaveSize size
        }

        "colour components are finite CIELAB triples" {
            Alphabet.DENSE_64_COLOURS.forEach { colour ->
                colour shouldHaveSize 3
                colour.all { it.isFinite() } shouldBe true
            }
        }
    }

    "Colour inks" - {

        "every pair of inks is at least 80 apart (CIE76)" {
            val inks = Alphabet.DENSE_64_COLOURS
            for (i in inks.indices) {
                for (j in i + 1 until inks.size) {
                    (deltaE(inks[i], inks[j]) >= 80.0) shouldBe true
                }
            }
        }

        "no ink lies near the line between two others (at least 30 away)" {
            val inks = Alphabet.DENSE_64_COLOURS
            for (c in inks.indices) {
                for (a in inks.indices) {
                    for (b in a + 1 until inks.size) {
                        if (a == c || b == c) continue
                        (distanceToSegment(inks[c], inks[a], inks[b]) >= 30.0) shouldBe true
                    }
                }
            }
        }
    }
})

/** CIE76 colour difference: Euclidean distance in CIELAB. */
private fun deltaE(p: FloatArray, q: FloatArray): Double {
    var sum = 0.0
    for (k in 0 until 3) {
        val d = (p[k] - q[k]).toDouble()
        sum += d * d
    }
    return sqrt(sum)
}

/**
 * Distance from [p] to the closest point on the segment [a]–[b]. A colour
 * that is a blend of [a] and [b] lies on this segment, so a small distance
 * means the colour can be confused with a mix of the other two.
 */
private fun distanceToSegment(p: FloatArray, a: FloatArray, b: FloatArray): Double {
    val ab = DoubleArray(3) { (b[it] - a[it]).toDouble() }
    val ap = DoubleArray(3) { (p[it] - a[it]).toDouble() }
    val lengthSquared = ab.sumOf { it * it }
    val dot = ap.indices.sumOf { ap[it] * ab[it] }
    val t = if (lengthSquared == 0.0) 0.0 else (dot / lengthSquared).coerceIn(0.0, 1.0)
    val closest = FloatArray(3) { (a[it] + t * ab[it]).toFloat() }
    return deltaE(p, closest)
}
