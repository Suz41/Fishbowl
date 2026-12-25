package com.fishbowl.app.core;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class CrashLoopGuardTest {

    @Test
    public void slidingWindowTripsAfterMaxUnexpectedRestartsEvenIfReadyBriefly() {
        long t0 = 1_700_000_000_000L;
        CrashLoopGuard.Decision d1 = CrashLoopGuard.recordAndEvaluate(
                Collections.emptyList(), t0, 3, 600_000L, 3_000L, 30_000L);
        assertTrue(d1.allowRestart);
        assertEquals(1, d1.attemptsInWindow);
        assertEquals(3_000L, d1.delayMs);

        CrashLoopGuard.Decision d2 = CrashLoopGuard.recordAndEvaluate(
                d1.updatedTimestamps, t0 + 15_000L, 3, 600_000L, 3_000L, 30_000L);
        assertTrue(d2.allowRestart);
        assertEquals(2, d2.attemptsInWindow);
        assertEquals(6_000L, d2.delayMs);

        CrashLoopGuard.Decision d3 = CrashLoopGuard.recordAndEvaluate(
                d2.updatedTimestamps, t0 + 40_000L, 3, 600_000L, 3_000L, 30_000L);
        assertTrue(d3.allowRestart);
        assertEquals(3, d3.attemptsInWindow);
        assertEquals(12_000L, d3.delayMs);

        CrashLoopGuard.Decision d4 = CrashLoopGuard.recordAndEvaluate(
                d3.updatedTimestamps, t0 + 90_000L, 3, 600_000L, 3_000L, 30_000L);
        assertFalse(d4.allowRestart);
        assertEquals(3, d4.attemptsInWindow);

        // Once the 10-minute window expires, hosting recovery is allowed again.
        CrashLoopGuard.Decision afterWindow = CrashLoopGuard.recordAndEvaluate(
                d4.updatedTimestamps, t0 + 700_000L, 3, 600_000L, 3_000L, 30_000L);
        assertTrue(afterWindow.allowRestart);
        assertEquals(1, afterWindow.attemptsInWindow);
        assertEquals(3_000L, afterWindow.delayMs);
    }

    @Test
    public void exponentialBackoffCapsCleanlyAndSustainedUptimeResets() {
        assertEquals(3_000L, CrashLoopGuard.backoffDelayMs(1, 3_000L, 30_000L));
        assertEquals(6_000L, CrashLoopGuard.backoffDelayMs(2, 3_000L, 30_000L));
        assertEquals(12_000L, CrashLoopGuard.backoffDelayMs(3, 3_000L, 30_000L));
        assertEquals(24_000L, CrashLoopGuard.backoffDelayMs(4, 3_000L, 30_000L));
        assertEquals(30_000L, CrashLoopGuard.backoffDelayMs(5, 3_000L, 30_000L));
        assertEquals(30_000L, CrashLoopGuard.backoffDelayMs(50, 3_000L, 30_000L));

        assertFalse(CrashLoopGuard.shouldResetOnSustainedUptime(2_000L, 120_000L));
        assertFalse(CrashLoopGuard.shouldResetOnSustainedUptime(119_999L, 120_000L));
        assertTrue(CrashLoopGuard.shouldResetOnSustainedUptime(120_000L, 120_000L));
        assertTrue(CrashLoopGuard.shouldResetOnSustainedUptime(600_000L, 120_000L));
    }

    @Test
    public void csvRoundTripIgnoresMalformedEntriesAndPrunesStale() {
        List<Long> parsed = CrashLoopGuard.parseTimestamps("1000,bad, ,2000,3000");
        assertEquals(Arrays.asList(1000L, 2000L, 3000L), parsed);
        assertEquals("1000,2000,3000", CrashLoopGuard.serializeTimestamps(parsed));
        assertEquals("", CrashLoopGuard.serializeTimestamps(Collections.emptyList()));
        List<Long> pruned = CrashLoopGuard.pruneWindow(Arrays.asList(1000L, 50_000L, 90_000L), 100_000L, 60_000L);
        assertEquals(Arrays.asList(50_000L, 90_000L), pruned);
    }

    @Test
    public void healthyDatabaseCannotBypassCrashLoopLastResortHeal() {
        assertFalse(com.fishbowl.app.JellyfinController.shouldAttemptLastResortDbHeal(true, true));
        assertTrue(com.fishbowl.app.JellyfinController.shouldAttemptLastResortDbHeal(true, false));
        assertTrue(com.fishbowl.app.JellyfinController.shouldAttemptLastResortDbHeal(false, false));
        assertTrue(com.fishbowl.app.JellyfinController.shouldAttemptLastResortDbHeal(false, true));
    }
}
