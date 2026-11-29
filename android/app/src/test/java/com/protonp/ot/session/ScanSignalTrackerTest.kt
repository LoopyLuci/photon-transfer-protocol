package com.protonp.ot.session

import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe

/**
 * Still-versus-live classification from the identity of decoded packets.
 * Times are milliseconds on an arbitrary clock.
 */
class ScanSignalTrackerTest : FreeSpec({

    "a tile that stays in view is a still code" {
        val tracker = ScanSignalTracker()
        tracker.observe(1L, 0L) shouldBe ScanSignal.Settling
        tracker.observe(1L, 1_000L) shouldBe ScanSignal.Settling
        tracker.observe(1L, 1_600L) shouldBe ScanSignal.Still(1_600L)
        tracker.observe(1L, 4_000L) shouldBe ScanSignal.Still(4_000L)
    }

    "tiles that change every second are a live stream" {
        val tracker = ScanSignalTracker()
        tracker.observe(1L, 0L)
        tracker.observe(2L, 1_000L) shouldBe ScanSignal.Settling
        tracker.observe(3L, 2_000L) shouldBe ScanSignal.Live(1f)
    }

    "a live stream that stops becomes still once its changes age out" {
        val tracker = ScanSignalTracker()
        tracker.observe(1L, 0L)
        tracker.observe(2L, 1_000L)
        tracker.observe(3L, 2_000L) shouldBe ScanSignal.Live(1f)
        tracker.observe(3L, 4_000L) shouldBe ScanSignal.Live(1f)
        tracker.observe(3L, 7_500L) shouldBe ScanSignal.Still(5_500L)
    }

    "a gap longer than the window starts a fresh read" {
        val tracker = ScanSignalTracker()
        tracker.observe(1L, 0L)
        tracker.observe(2L, 1_000L)
        tracker.observe(3L, 2_000L) shouldBe ScanSignal.Live(1f)
        tracker.observe(4L, 9_000L) shouldBe ScanSignal.Settling
    }

    "the same bytes give the same packet key and different bytes do not" {
        val packet = byteArrayOf(1, 2, 3)
        packetKey(packet) shouldBe packetKey(packet.copyOf())
        packetKey(packet) shouldNotBe packetKey(byteArrayOf(1, 2, 4))
    }
})
