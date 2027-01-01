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

    @Test
    public void exitClassificationDistinguishesServerLmkCachedCrashesAndUpdates() {
        assertEquals("os_lmk_kill", CrashLoopGuard.classifyAndroidExitCategory(CrashLoopGuard.EXIT_REASON_LOW_MEMORY, 125));
        assertEquals("os_lmk_kill", CrashLoopGuard.classifyAndroidExitCategory(CrashLoopGuard.EXIT_REASON_LOW_MEMORY, 200));
        assertEquals("os_lmk_kill", CrashLoopGuard.classifyAndroidExitCategory(CrashLoopGuard.EXIT_REASON_LOW_MEMORY, 0));
        assertEquals("os_cached_kill", CrashLoopGuard.classifyAndroidExitCategory(CrashLoopGuard.EXIT_REASON_LOW_MEMORY, 400));
        assertEquals("os_app_crash", CrashLoopGuard.classifyAndroidExitCategory(CrashLoopGuard.EXIT_REASON_CRASH, 100));
        assertEquals("os_app_crash", CrashLoopGuard.classifyAndroidExitCategory(CrashLoopGuard.EXIT_REASON_CRASH_NATIVE, 125));
        assertEquals("os_app_crash", CrashLoopGuard.classifyAndroidExitCategory(CrashLoopGuard.EXIT_REASON_ANR, 125));
        assertEquals("package_update", CrashLoopGuard.classifyAndroidExitCategory(CrashLoopGuard.EXIT_REASON_PACKAGE_UPDATED, 400));
        assertEquals("sticky_unknown", CrashLoopGuard.classifyAndroidExitCategory(-1, -1));

        assertTrue(CrashLoopGuard.shouldIgnoreStickyExitReason(CrashLoopGuard.EXIT_REASON_PACKAGE_UPDATED));
        assertTrue(CrashLoopGuard.shouldIgnoreStickyExitReason(CrashLoopGuard.EXIT_REASON_PACKAGE_STATE_CHANGE));
        assertFalse(CrashLoopGuard.shouldIgnoreStickyExitReason(CrashLoopGuard.EXIT_REASON_LOW_MEMORY));
        assertFalse(CrashLoopGuard.shouldIgnoreStickyExitReason(CrashLoopGuard.EXIT_REASON_CRASH));
        assertFalse(CrashLoopGuard.shouldIgnoreStickyExitReason(CrashLoopGuard.EXIT_REASON_CRASH_NATIVE));
        assertFalse(CrashLoopGuard.shouldIgnoreStickyExitReason(CrashLoopGuard.EXIT_REASON_ANR));
        assertFalse(CrashLoopGuard.shouldIgnoreStickyExitReason(CrashLoopGuard.EXIT_REASON_SIGNALED));
        assertFalse(CrashLoopGuard.shouldIgnoreStickyExitReason(-1));
    }

    @Test
    public void restartEntriesRoundTripAndSanitizeDelimiters() {
        List<CrashLoopGuard.RestartEntry> entries = Arrays.asList(
                new CrashLoopGuard.RestartEntry(1_000L, "os_lmk_kill", "LOW_MEMORY|imp=200;;;bad", 3, 200),
                new CrashLoopGuard.RestartEntry(2_000L, "jellyfin_crash", "exit 137\nline2", 137, -1)
        );
        String raw = CrashLoopGuard.serializeEntries(entries);
        List<CrashLoopGuard.RestartEntry> parsed = CrashLoopGuard.parseEntries(raw);
        assertEquals(2, parsed.size());
        assertEquals("os_lmk_kill", parsed.get(0).category);
        assertEquals(3, parsed.get(0).exitReason);
        assertEquals(200, parsed.get(0).importance);
        assertFalse(parsed.get(0).detail.contains("|"));
        assertFalse(parsed.get(0).detail.contains(";;;"));
        assertEquals("jellyfin_crash", parsed.get(1).category);
        assertFalse(parsed.get(1).detail.contains("\n"));
    }

    @Test
    public void exitRoleClassificationSeparatesWebViewCachedIdleAndServerFgs() {
        assertEquals("webview", com.fishbowl.app.diagnostics.DiagnosticHistory.classifyExitRole(
                "com.google.android.webview:sandboxed_process0:org.chromium.content.app.SandboxedProcessService0:0", 3, 400));
        assertEquals("server_fgs_lmk", com.fishbowl.app.diagnostics.DiagnosticHistory.classifyExitRole("com.fishbowl.app", 3, 200));
        assertEquals("cached_idle_lmk", com.fishbowl.app.diagnostics.DiagnosticHistory.classifyExitRole("com.fishbowl.app", 3, 400));
        assertEquals("app_crash", com.fishbowl.app.diagnostics.DiagnosticHistory.classifyExitRole("com.fishbowl.app", 4, 100));
        assertEquals("apk_update", com.fishbowl.app.diagnostics.DiagnosticHistory.classifyExitRole("com.fishbowl.app", 16, 400));
    }

    @Test
    public void eventRingProtectionFiltersIdleCachedEvictionsWithoutHidingServerEvents() {
        // Idle cached QS/tile kills and WebView exits stay out of events.jsonl when server stopped.
        assertFalse(com.fishbowl.app.diagnostics.DiagnosticHistory.shouldAppendExitToEventRing("com.fishbowl.app", 3, 400, false));
        assertFalse(com.fishbowl.app.diagnostics.DiagnosticHistory.shouldAppendExitToEventRing(
                "com.google.android.webview:sandboxed_process0:org.chromium.content.app.SandboxedProcessService0:0", 3, 400, true));
        // Real server LMKs, crashes, ANRs, updates and exits while stack_active=true stay recorded.
        assertTrue(com.fishbowl.app.diagnostics.DiagnosticHistory.shouldAppendExitToEventRing("com.fishbowl.app", 3, 200, false));
        assertTrue(com.fishbowl.app.diagnostics.DiagnosticHistory.shouldAppendExitToEventRing("com.fishbowl.app", 3, 400, true));
        assertTrue(com.fishbowl.app.diagnostics.DiagnosticHistory.shouldAppendExitToEventRing("com.fishbowl.app", 4, 400, false));
        assertTrue(com.fishbowl.app.diagnostics.DiagnosticHistory.shouldAppendExitToEventRing("com.fishbowl.app", 6, 125, false));
        assertTrue(com.fishbowl.app.diagnostics.DiagnosticHistory.shouldAppendExitToEventRing("com.fishbowl.app", 16, 400, false));

        // Idle app_started events throttle inside 60s when server was stopped, never when active.
        assertFalse(com.fishbowl.app.diagnostics.DiagnosticHistory.shouldThrottleIdleProcessStart(false, 0L, 10_000L));
        assertTrue(com.fishbowl.app.diagnostics.DiagnosticHistory.shouldThrottleIdleProcessStart(false, 10_000L, 40_000L));
        assertFalse(com.fishbowl.app.diagnostics.DiagnosticHistory.shouldThrottleIdleProcessStart(false, 10_000L, 75_000L));
        assertFalse(com.fishbowl.app.diagnostics.DiagnosticHistory.shouldThrottleIdleProcessStart(true, 10_000L, 20_000L));
    }
}
