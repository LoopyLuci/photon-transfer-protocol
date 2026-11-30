package com.photonp.ot.codec

/**
 * Chromatic–Geometric–Glyph alphabet.
 *
 * A symbol is an index in [0, alphabetSize). The index decomposes as:
 *
 *   index = shapeIndex * colourCount + colourIndex
 *
 * Shapes are geometric primitives rendered inside a square cell. Colours are
 * four pure inks (red, green, blue, black) given as CIELAB centres. Dense64
 * is the only alphabet; the decoder calibrates the centres per tile.
 *
 * The native encoder consumes [shapeTable] and [colourTable] to render
 * tiles; the native decoder receives the same tables so that symbol
 * indices are interpreted identically on both sides.
 */
object Alphabet {

    // ---- Dense 64: 16 shapes × 4 colours ----
    val DENSE_64_SHAPES: Array<FloatArray> = arrayOf(
        // Each shape is an 8×8 binary template, row-major.
        // 0: solid square
        floatArrayOf(
            1f, 1f, 1f, 1f, 1f, 1f, 1f, 1f,
            1f, 1f, 1f, 1f, 1f, 1f, 1f, 1f,
            1f, 1f, 1f, 1f, 1f, 1f, 1f, 1f,
            1f, 1f, 1f, 1f, 1f, 1f, 1f, 1f,
            1f, 1f, 1f, 1f, 1f, 1f, 1f, 1f,
            1f, 1f, 1f, 1f, 1f, 1f, 1f, 1f,
            1f, 1f, 1f, 1f, 1f, 1f, 1f, 1f,
            1f, 1f, 1f, 1f, 1f, 1f, 1f, 1f,
        ),
        // 1: hollow square (border only)
        floatArrayOf(
            1f, 1f, 1f, 1f, 1f, 1f, 1f, 1f,
            1f, 0f, 0f, 0f, 0f, 0f, 0f, 1f,
            1f, 0f, 0f, 0f, 0f, 0f, 0f, 1f,
            1f, 0f, 0f, 0f, 0f, 0f, 0f, 1f,
            1f, 0f, 0f, 0f, 0f, 0f, 0f, 1f,
            1f, 0f, 0f, 0f, 0f, 0f, 0f, 1f,
            1f, 0f, 0f, 0f, 0f, 0f, 0f, 1f,
            1f, 1f, 1f, 1f, 1f, 1f, 1f, 1f,
        ),
        // 2: diagonal stripe
        floatArrayOf(
            1f, 0f, 0f, 0f, 0f, 0f, 0f, 0f,
            0f, 1f, 0f, 0f, 0f, 0f, 0f, 0f,
            0f, 0f, 1f, 0f, 0f, 0f, 0f, 0f,
            0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f,
            0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f,
            0f, 0f, 0f, 0f, 0f, 1f, 0f, 0f,
            0f, 0f, 0f, 0f, 0f, 0f, 1f, 0f,
            0f, 0f, 0f, 0f, 0f, 0f, 0f, 1f,
        ),
        // 3: anti-diagonal stripe
        floatArrayOf(
            0f, 0f, 0f, 0f, 0f, 0f, 0f, 1f,
            0f, 0f, 0f, 0f, 0f, 0f, 1f, 0f,
            0f, 0f, 0f, 0f, 0f, 1f, 0f, 0f,
            0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f,
            0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f,
            0f, 0f, 1f, 0f, 0f, 0f, 0f, 0f,
            0f, 1f, 0f, 0f, 0f, 0f, 0f, 0f,
            1f, 0f, 0f, 0f, 0f, 0f, 0f, 0f,
        ),
        // 4: horizontal bars
        floatArrayOf(
            1f, 1f, 1f, 1f, 1f, 1f, 1f, 1f,
            1f, 1f, 1f, 1f, 1f, 1f, 1f, 1f,
            0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f,
            0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f,
            1f, 1f, 1f, 1f, 1f, 1f, 1f, 1f,
            1f, 1f, 1f, 1f, 1f, 1f, 1f, 1f,
            0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f,
            0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f,
        ),
        // 5: vertical bars
        floatArrayOf(
            1f, 1f, 0f, 0f, 1f, 1f, 0f, 0f,
            1f, 1f, 0f, 0f, 1f, 1f, 0f, 0f,
            1f, 1f, 0f, 0f, 1f, 1f, 0f, 0f,
            1f, 1f, 0f, 0f, 1f, 1f, 0f, 0f,
            1f, 1f, 0f, 0f, 1f, 1f, 0f, 0f,
            1f, 1f, 0f, 0f, 1f, 1f, 0f, 0f,
            1f, 1f, 0f, 0f, 1f, 1f, 0f, 0f,
            1f, 1f, 0f, 0f, 1f, 1f, 0f, 0f,
        ),
        // 6: checkerboard
        floatArrayOf(
            1f, 0f, 1f, 0f, 1f, 0f, 1f, 0f,
            0f, 1f, 0f, 1f, 0f, 1f, 0f, 1f,
            1f, 0f, 1f, 0f, 1f, 0f, 1f, 0f,
            0f, 1f, 0f, 1f, 0f, 1f, 0f, 1f,
            1f, 0f, 1f, 0f, 1f, 0f, 1f, 0f,
            0f, 1f, 0f, 1f, 0f, 1f, 0f, 1f,
            1f, 0f, 1f, 0f, 1f, 0f, 1f, 0f,
            0f, 1f, 0f, 1f, 0f, 1f, 0f, 1f,
        ),
        // 7: cross
        floatArrayOf(
            0f, 0f, 0f, 1f, 1f, 0f, 0f, 0f,
            0f, 0f, 0f, 1f, 1f, 0f, 0f, 0f,
            0f, 0f, 0f, 1f, 1f, 0f, 0f, 0f,
            1f, 1f, 1f, 1f, 1f, 1f, 1f, 1f,
            1f, 1f, 1f, 1f, 1f, 1f, 1f, 1f,
            0f, 0f, 0f, 1f, 1f, 0f, 0f, 0f,
            0f, 0f, 0f, 1f, 1f, 0f, 0f, 0f,
            0f, 0f, 0f, 1f, 1f, 0f, 0f, 0f,
        ),
        // 8: top half
        floatArrayOf(
            1f, 1f, 1f, 1f, 1f, 1f, 1f, 1f,
            1f, 1f, 1f, 1f, 1f, 1f, 1f, 1f,
            1f, 1f, 1f, 1f, 1f, 1f, 1f, 1f,
            1f, 1f, 1f, 1f, 1f, 1f, 1f, 1f,
            0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f,
            0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f,
            0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f,
            0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f,
        ),
        // 9: bottom half
        floatArrayOf(
            0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f,
            0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f,
            0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f,
            0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f,
            1f, 1f, 1f, 1f, 1f, 1f, 1f, 1f,
            1f, 1f, 1f, 1f, 1f, 1f, 1f, 1f,
            1f, 1f, 1f, 1f, 1f, 1f, 1f, 1f,
            1f, 1f, 1f, 1f, 1f, 1f, 1f, 1f,
        ),
        // 10: left half
        floatArrayOf(
            1f, 1f, 1f, 1f, 0f, 0f, 0f, 0f,
            1f, 1f, 1f, 1f, 0f, 0f, 0f, 0f,
            1f, 1f, 1f, 1f, 0f, 0f, 0f, 0f,
            1f, 1f, 1f, 1f, 0f, 0f, 0f, 0f,
            1f, 1f, 1f, 1f, 0f, 0f, 0f, 0f,
            1f, 1f, 1f, 1f, 0f, 0f, 0f, 0f,
            1f, 1f, 1f, 1f, 0f, 0f, 0f, 0f,
            1f, 1f, 1f, 1f, 0f, 0f, 0f, 0f,
        ),
        // 11: right half
        floatArrayOf(
            0f, 0f, 0f, 0f, 1f, 1f, 1f, 1f,
            0f, 0f, 0f, 0f, 1f, 1f, 1f, 1f,
            0f, 0f, 0f, 0f, 1f, 1f, 1f, 1f,
            0f, 0f, 0f, 0f, 1f, 1f, 1f, 1f,
            0f, 0f, 0f, 0f, 1f, 1f, 1f, 1f,
            0f, 0f, 0f, 0f, 1f, 1f, 1f, 1f,
            0f, 0f, 0f, 0f, 1f, 1f, 1f, 1f,
            0f, 0f, 0f, 0f, 1f, 1f, 1f, 1f,
        ),
        // 12: X
        floatArrayOf(
            1f, 0f, 0f, 0f, 0f, 0f, 0f, 1f,
            0f, 1f, 0f, 0f, 0f, 0f, 1f, 0f,
            0f, 0f, 1f, 0f, 0f, 1f, 0f, 0f,
            0f, 0f, 0f, 1f, 1f, 0f, 0f, 0f,
            0f, 0f, 0f, 1f, 1f, 0f, 0f, 0f,
            0f, 0f, 1f, 0f, 0f, 1f, 0f, 0f,
            0f, 1f, 0f, 0f, 0f, 0f, 1f, 0f,
            1f, 0f, 0f, 0f, 0f, 0f, 0f, 1f,
        ),
        // 13: circle (approximated)
        floatArrayOf(
            0f, 0f, 1f, 1f, 1f, 1f, 0f, 0f,
            0f, 1f, 1f, 0f, 0f, 1f, 1f, 0f,
            1f, 1f, 0f, 0f, 0f, 0f, 1f, 1f,
            1f, 0f, 0f, 0f, 0f, 0f, 0f, 1f,
            1f, 0f, 0f, 0f, 0f, 0f, 0f, 1f,
            1f, 1f, 0f, 0f, 0f, 0f, 1f, 1f,
            0f, 1f, 1f, 0f, 0f, 1f, 1f, 0f,
            0f, 0f, 1f, 1f, 1f, 1f, 0f, 0f,
        ),
        // 14: diamond
        floatArrayOf(
            0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f,
            0f, 0f, 0f, 1f, 1f, 1f, 0f, 0f,
            0f, 0f, 1f, 1f, 1f, 1f, 1f, 0f,
            0f, 1f, 1f, 1f, 1f, 1f, 1f, 1f,
            1f, 1f, 1f, 1f, 1f, 1f, 1f, 1f,
            0f, 1f, 1f, 1f, 1f, 1f, 1f, 1f,
            0f, 0f, 1f, 1f, 1f, 1f, 1f, 0f,
            0f, 0f, 0f, 1f, 1f, 1f, 0f, 0f,
        ),
        // 15: dot (center only)
        floatArrayOf(
            0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f,
            0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f,
            0f, 0f, 1f, 1f, 1f, 1f, 0f, 0f,
            0f, 0f, 1f, 1f, 1f, 1f, 0f, 0f,
            0f, 0f, 1f, 1f, 1f, 1f, 0f, 0f,
            0f, 0f, 1f, 1f, 1f, 1f, 0f, 0f,
            0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f,
            0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f,
        ),
    )

    /**
     * Dense 64 colour table: four pure inks as CIELAB centres. No colour sits
     * between two others, so a screen's colour shift or a camera's white
     * balance cannot turn one ink into another. The native decoder calibrates
     * the centres per tile and falls back to these values when calibration is
     * not trustworthy. AlphabetTest checks the separation.
     */
    val DENSE_64_COLOURS: Array<FloatArray> = arrayOf(
        floatArrayOf(49.31f, 71.08f, 52.76f),   // 0 red    (230, 30, 30)
        floatArrayOf(65.98f, -62.56f, 50.80f),  // 1 green  (30, 185, 60)
        floatArrayOf(40.77f, 40.71f, -79.66f),  // 2 blue   (30, 80, 230)
        floatArrayOf(6.32f, 0.0f, 0.0f),        // 3 black  (20, 20, 20)
    )

    fun alphabetSize(mode: AlphabetMode): Int = when (mode) {
        AlphabetMode.DENSE_64 -> DENSE_64_SHAPES.size * DENSE_64_COLOURS.size
    }

    fun bitsPerCell(mode: AlphabetMode): Int =
        Integer.SIZE - Integer.numberOfLeadingZeros(alphabetSize(mode) - 1)
}
