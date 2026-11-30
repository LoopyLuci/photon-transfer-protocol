package com.photonp.ot.ml.erasure

import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.shouldBe

class ByteErasureModelTest : FreeSpec({

    "tile body layout" - {

        "matches the Rust encoder" {
            // Dense64, default geometry: 4096 cells, 32 reserved; a 58-byte header; 11 body codewords.
            TileBodyLayout.DATA_CELLS.size shouldBe 4064
            TileBodyLayout.HEADER_CELLS shouldBe 78
            TileBodyLayout.BLOCKS shouldBe 11
            TileBodyLayout.BODY_BYTES shouldBe 2805
            TileBodyLayout.BODY_SYMBOLS shouldBe 3740
            TileBodyLayout.DATA_PER_BLOCK shouldBe 191
        }
    }

    "erasure order" - {

        "puts the most doubtful byte first" {
            // Stream byte p = j * BLOCKS + i is byte j of codeword i. Make byte j of every
            // codeword more doubtful as j grows, so codeword 3 should be ordered 254 down to 0.
            val probabilities = FloatArray(TileBodyLayout.BODY_BYTES) { p ->
                (p / TileBodyLayout.BLOCKS).toFloat() / TileBodyLayout.BLOCK
            }
            val order = ByteErasureEstimate(probabilities).erasureOrder(3)
            order.size shouldBe TileBodyLayout.BLOCK
            order.first() shouldBe 254
            order.last() shouldBe 0
        }
    }
})
