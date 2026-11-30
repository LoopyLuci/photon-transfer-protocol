package com.photonp.ot.data.model

import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.shouldBe

class FileMetadataTest : FreeSpec({

    val undescribed = FileMetadata(
        fileName = "pending",
        mimeType = "application/octet-stream",
        sizeBytes = 0L,
        sha256Hex = FileMetadata.UNKNOWN_SHA256_HEX,
        segmentSizeBytes = 1,
        segmentCount = 0,
        formatVersion = 1,
        createdAtEpochMs = 0L,
    )

    "a transfer that carries no file description" - {
        "does not know its digest" {
            undescribed.digestKnown shouldBe false
        }

        "describes the received bytes by their size and SHA-256" {
            val described = undescribed.describing("hello".toByteArray())

            described.sizeBytes shouldBe 5L
            described.sha256Hex shouldBe "2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824"
            described.digestKnown shouldBe true
        }
    }
})
