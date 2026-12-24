package com.recapflow.mm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TimelinePlannerV2Test {
    @Test fun dialogueReservesSixtyMsBeforeNextLockedAnchor() {
        val result = TimelinePlannerV2.plan(AppMode.DUBBING, listOf(
            TimelinePlannerV2.Input(29, 0, 741, 771 * 24, SegmentRole.CHARACTER_DIALOGUE),
            TimelinePlannerV2.Input(30, 741, 2461, 930 * 24, SegmentRole.CHARACTER_DIALOGUE)
        ))
        assertTrue(result.failures.toString(), result.isValid)
        assertEquals(681 * 24, result.placements[0].outputSamples)
        assertEquals(1.1321586, result.placements[0].requiredSpeed, 0.001)
        assertEquals(741L * 24L, result.placements[1].startSample)
        val firstEnd = result.placements[0].startSample + result.placements[0].outputSamples
        assertEquals(60L * 24L, result.placements[1].startSample - firstEnd)
    }

    @Test fun dialogueFailsClosedWhenMoreThanBoundedStretchIsRequired() {
        val result = TimelinePlannerV2.plan(AppMode.DUBBING, listOf(
            TimelinePlannerV2.Input(0, 0, 500, 700 * 24, SegmentRole.CHARACTER_DIALOGUE),
            TimelinePlannerV2.Input(1, 500, 1500, 500 * 24, SegmentRole.CHARACTER_DIALOGUE)
        ))
        assertFalse(result.isValid)
        assertEquals(0, result.failures[0].segmentIndex)
        assertTrue(result.failures[0].requiredSpeed > TimelinePlannerV2.MAX_WSOLA_SPEED)
    }

    @Test fun recapNarrationUsesSequentialTtsDurationRatherThanLockedWhisperWindows() {
        val result = TimelinePlannerV2.plan(AppMode.RECAP, listOf(
            TimelinePlannerV2.Input(0, 0, 500, 771 * 24, SegmentRole.NARRATOR),
            TimelinePlannerV2.Input(1, 500, 1000, 930 * 24, SegmentRole.NARRATOR)
        ))
        assertTrue(result.isValid)
        assertEquals(0L, result.placements[0].startSample)
        assertEquals((771L + 120L) * 24L, result.placements[1].startSample)
        assertFalse(result.placements[0].isSourceAnchored)
    }
}
