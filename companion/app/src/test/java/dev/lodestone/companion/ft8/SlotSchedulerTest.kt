// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.ft8

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SlotSchedulerTest {
    @Test fun utcEdgesForBothModes() {
        for (mode in Ft8Mode.entries) {
            val scheduler = SlotScheduler(mode, 60_000.0)
            val observed = mutableListOf<Long>()
            val frames = (mode.slotMillis * 12).toInt()
            repeat(frames * 4) { scheduler.accept(0f) { time, _ -> observed += time } }
            assertEquals(List(4) { 60_000L + mode.slotMillis * it }, observed)
        }
    }

    @Test fun earlyStartPadsAndLaterStartSkipsPartialSlot() {
        val early = SlotScheduler(Ft8Mode.Ft8, 60_200.0)
        assertFalse(early.waitingForNextSlot)
        val observed = mutableListOf<Long>()
        repeat(14_800 * 12) {
            early.accept(1f) { time, audio ->
                observed += time
                assertEquals(0f, audio[2_399])
                assertEquals(1f, audio[2_400])
            }
        }
        assertEquals(listOf(60_000L), observed)
        val late = SlotScheduler(Ft8Mode.Ft8, 60_400.0)
        assertTrue(late.waitingForNextSlot)
        repeat((14_600 + 15_000) * 12) { late.accept(0f) { time, _ -> observed += time } }
        assertEquals(listOf(60_000L, 75_000L), observed)
    }

    @Test fun modeRestartDropsOldPartialSlot() {
        val oldMode = SlotScheduler(Ft8Mode.Ft8, 60_000.0)
        repeat(4_000 * 12) { oldMode.accept(1f) { _, _ -> error("Old slot ended unexpectedly") } }
        val newMode = SlotScheduler(Ft8Mode.Ft4, 64_000.0)
        val completed = mutableListOf<Long>()
        repeat(11_000 * 12) { newMode.accept(0f) { time, _ -> completed += time } }
        assertEquals(listOf(67_500L), completed)
    }

    @Test fun realignDropsTheSamplesThatRanPastTheBoundary() {
        val scheduler = SlotScheduler(Ft8Mode.Ft8, 60_000.0)
        val completed = mutableListOf<Long>()
        repeat(180_000) { scheduler.accept(0f) { start, _ -> completed += start } }
        assertEquals(listOf(60_000L), completed)
        // The audio clock ran 120 ms fast, so the boundary really happened at 75 120 ms. The 120 ms
        // that belong to the new slot are dropped, and the slot still ends on the grid.
        scheduler.realign(75_120.0)
        assertEquals(14_880L, scheduler.countdownMillis)
        repeat(180_000 - 1_440 - 1) { scheduler.accept(0f) { start, _ -> completed += start } }
        assertEquals(listOf(60_000L), completed)
        scheduler.accept(0f) { start, _ -> completed += start }
        assertEquals(listOf(60_000L, 75_000L), completed)
        assertEquals(15_000L, scheduler.countdownMillis)
    }

    @Test fun realignPadsWhenTheAudioClockRanSlow() {
        val scheduler = SlotScheduler(Ft8Mode.Ft8, 60_000.0)
        val completed = mutableListOf<Long>()
        repeat(180_000) { scheduler.accept(0f) { start, _ -> completed += start } }
        // The boundary really happened 120 ms before the grid point: hold the label and start the slot
        // at its first sample, so the first 120 ms of the slot are zeros.
        scheduler.realign(74_880.0)
        assertEquals(15_000L, scheduler.countdownMillis)
        repeat(180_000) { scheduler.accept(0f) { start, _ -> completed += start } }
        assertEquals(listOf(60_000L, 75_000L), completed)
    }

    @Test fun realignIgnoresMoreThanTwoSeconds() {
        val scheduler = SlotScheduler(Ft8Mode.Ft8, 60_000.0)
        repeat(180_000) { scheduler.accept(0f) { _, _ -> } }
        // 2.5 s off the grid is a lost burst or a clock step, not drift: keep the sample-counted edges.
        scheduler.realign(77_500.0)
        assertEquals(15_000L, scheduler.countdownMillis)
        val completed = mutableListOf<Long>()
        repeat(180_000) { scheduler.accept(0f) { start, _ -> completed += start } }
        assertEquals(listOf(75_000L), completed)
    }

    @Test fun realignKeepsADriftingAudioClockWithinASlot() {
        val scheduler = SlotScheduler(Ft8Mode.Ft8, 60_000.0)
        val completed = mutableListOf<Long>()
        var streamMs = 60_000.0
        var worst = 0.0
        repeat(10 * 180_000) {
            scheduler.accept(0f) { start, _ ->
                completed += start
                scheduler.realign(streamMs)
                worst = maxOf(worst, kotlin.math.abs(streamMs - Math.rint(streamMs / 15_000.0) * 15_000.0))
            }
            streamMs += 1.01 / 12.0 // audio clock 1 % fast
        }
        assertEquals((0 until 10).map { 60_000L + 15_000L * it }, completed)
        assertTrue("drift reached $worst ms", worst <= 300.0)
    }
}
