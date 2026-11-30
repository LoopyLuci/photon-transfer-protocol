package com.photonp.ot.ui.screens.home

import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.shouldBe
import java.time.Instant
import java.util.TimeZone

class HomeUiStateTest : FreeSpec({

    "last read says Never before any tile is read" {
        lastReadLabel(null, TimeZone.getTimeZone("UTC")) shouldBe "Never"
    }

    "last read shows the local clock time of the read" {
        // 09:05 UTC is 18:05 in Tokyo (UTC+9, no daylight saving).
        val epochMs = Instant.parse("2026-11-29T09:05:42Z").toEpochMilli()
        lastReadLabel(epochMs, TimeZone.getTimeZone("UTC")) shouldBe "09:05"
        lastReadLabel(epochMs, TimeZone.getTimeZone("Asia/Tokyo")) shouldBe "18:05"
    }
})
