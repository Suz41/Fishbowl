package com.fishbowl.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.fishbowl.app.devices.QuickConnectCodeExtractor;
import com.fishbowl.app.devices.QuickConnectCodeExtractor.Box;
import com.fishbowl.app.devices.QuickConnectCodeExtractor.Candidate;
import com.fishbowl.app.devices.QuickConnectCodeExtractor.CodeConsensusTracker;
import com.fishbowl.app.devices.QuickConnectCodeExtractor.OcrLine;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;

public class QuickConnectOcrTest {

    @Test
    public void extractBestCandidate_readsExactAndSpacedSixDigitCodes() {
        OcrLine exact = new OcrLine("754588", new Box(420f, 320f, 860f, 410f));
        Candidate c1 = QuickConnectCodeExtractor.extractBestCandidate(Collections.singletonList(exact), 1280, 720);
        assertNotNull(c1);
        assertEquals("754588", c1.getCode());
        assertTrue(c1.getExactDigits());

        OcrLine spaced = new OcrLine("754 588", new Box(400f, 310f, 880f, 410f));
        Candidate c2 = QuickConnectCodeExtractor.extractBestCandidate(Collections.singletonList(spaced), 1280, 720);
        assertNotNull(c2);
        assertEquals("754588", c2.getCode());
        assertTrue(c2.getExactDigits());
    }

    @Test
    public void extractBestCandidate_joinsSplitSiblingFragments() {
        OcrLine left = new OcrLine("754", new Box(430f, 320f, 590f, 405f));
        OcrLine right = new OcrLine("588", new Box(650f, 322f, 810f, 407f));
        Candidate c = QuickConnectCodeExtractor.extractBestCandidate(Arrays.asList(left, right), 1280, 720);
        assertNotNull(c);
        assertEquals("754588", c.getCode());
    }

    @Test
    public void extractBestCandidate_rescuesCommonLookalikesOnlyWhenDigitHeavy() {
        OcrLine glare = new OcrLine("75O 5B8", new Box(430f, 320f, 850f, 400f));
        Candidate c = QuickConnectCodeExtractor.extractBestCandidate(Collections.singletonList(glare), 1280, 720);
        assertNotNull(c);
        assertEquals("750588", c.getCode());
        assertFalse(c.getExactDigits());

        OcrLine word = new OcrLine("SIGNIN", new Box(430f, 320f, 850f, 400f));
        assertNull(QuickConnectCodeExtractor.extractBestCandidate(Collections.singletonList(word), 1280, 720));
    }

    @Test
    public void extractBestCandidate_ignoresNoiseOutsideRoiAndClocksOrIps() {
        OcrLine outsideTop = new OcrLine("123456", new Box(500f, 30f, 760f, 90f));
        OcrLine clock = new OcrLine("12:34", new Box(500f, 320f, 700f, 390f));
        OcrLine ip = new OcrLine("192.168.1.10", new Box(380f, 320f, 880f, 390f));
        OcrLine url = new OcrLine("http://192.168.1.10:8096", new Box(300f, 320f, 960f, 390f));
        OcrLine tooShort = new OcrLine("8096", new Box(500f, 320f, 700f, 390f));
        OcrLine tooLong = new OcrLine("12345678", new Box(450f, 320f, 850f, 390f));

        assertNull(QuickConnectCodeExtractor.extractBestCandidate(
                Arrays.asList(outsideTop, clock, ip, url, tooShort, tooLong),
                1280,
                720
        ));
    }

    @Test
    public void extractBestCandidate_prefersLargeCenteredExactCandidate() {
        OcrLine smallNote = new OcrLine("112233", new Box(220f, 220f, 360f, 248f));
        OcrLine bigTvCode = new OcrLine("987654", new Box(400f, 300f, 880f, 420f));
        Candidate c = QuickConnectCodeExtractor.extractBestCandidate(Arrays.asList(smallNote, bigTvCode), 1280, 720);
        assertNotNull(c);
        assertEquals("987654", c.getCode());
    }

    @Test
    public void consensusTracker_locksOnlyAfterThreeAgreeingFramesWithinWindow() {
        CodeConsensusTracker tracker = new CodeConsensusTracker(3, 2500L);
        Candidate good = new Candidate("754588", true, 120f);
        Candidate typo = new Candidate("754580", false, 95f);

        CodeConsensusTracker.Progress p1 = tracker.submit(good, 1000L);
        assertNotNull(p1);
        assertFalse(p1.getLocked());
        assertEquals(1, p1.getVotes());

        CodeConsensusTracker.Progress pTypo = tracker.submit(typo, 1150L);
        assertNotNull(pTypo);
        assertFalse(pTypo.getLocked());

        CodeConsensusTracker.Progress p2 = tracker.submit(good, 1300L);
        assertNotNull(p2);
        assertFalse(p2.getLocked());
        assertEquals("754588", p2.getCode());
        assertEquals(2, p2.getVotes());

        CodeConsensusTracker.Progress p3 = tracker.submit(good, 1500L);
        assertNotNull(p3);
        assertTrue(p3.getLocked());
        assertEquals("754588", p3.getCode());
        assertEquals(3, p3.getVotes());

        // Old votes expire outside window.
        CodeConsensusTracker.Progress afterExpiry = tracker.submit(good, 5000L);
        assertNotNull(afterExpiry);
        assertFalse(afterExpiry.getLocked());
        assertEquals(1, afterExpiry.getVotes());
    }

    @Test
    public void extractCodeFromQr_supportsValidPayloadsAndRejectsUnsupportedUrls() {
        assertEquals("754588", QuickConnectCodeExtractor.extractCodeFromQr("754588"));
        assertEquals("754588", QuickConnectCodeExtractor.extractCodeFromQr(" 754 588 "));
        assertEquals("754588", QuickConnectCodeExtractor.extractCodeFromQr("{\"code\":\"754588\"}"));
        assertEquals("754588", QuickConnectCodeExtractor.extractCodeFromQr("http://192.168.1.10:8096/quickconnect?code=754%20588"));
        assertEquals("754588", QuickConnectCodeExtractor.extractCodeFromQr("jellyfin://quickconnect?code=754588&client=tv"));
        assertEquals("754588", QuickConnectCodeExtractor.extractCodeFromQr("quickconnect:754-588"));

        assertNull(QuickConnectCodeExtractor.extractCodeFromQr("https://example.com/welcome"));
        assertNull(QuickConnectCodeExtractor.extractCodeFromQr("hello world"));
        assertNull(QuickConnectCodeExtractor.extractCodeFromQr("   "));
        assertNull(QuickConnectCodeExtractor.extractCodeFromQr(null));
    }

    @Test
    public void computeAutoZoomTarget_zoomsInWhenSmall_zoomsOutWhenLarge_holdsInSweetSpot() {
        Float zoomInFar = QuickConnectCodeExtractor.computeAutoZoomTarget(1.0f, 0.03f, 1.0f, 5.0f);
        assertNotNull(zoomInFar);
        assertTrue(zoomInFar > 1.4f && zoomInFar <= 3.5f);

        Float zoomInMid = QuickConnectCodeExtractor.computeAutoZoomTarget(1.5f, 0.07f, 1.0f, 5.0f);
        assertNotNull(zoomInMid);
        assertTrue(zoomInMid > 1.5f);

        assertNull(QuickConnectCodeExtractor.computeAutoZoomTarget(1.5f, 0.16f, 1.0f, 5.0f));

        Float zoomOut = QuickConnectCodeExtractor.computeAutoZoomTarget(2.5f, 0.45f, 1.0f, 5.0f);
        assertNotNull(zoomOut);
        assertTrue(zoomOut < 2.5f && zoomOut >= 1.0f);

        // Respects maxZoom cap.
        assertNull(QuickConnectCodeExtractor.computeAutoZoomTarget(3.5f, 0.03f, 1.0f, 3.5f));
    }

    @Test
    public void findBestDigitHintHeightRatio_detectsDistantNumericLineAndIgnoresClocks() {
        OcrLine clock = new OcrLine("12:34", new Box(500f, 320f, 700f, 400f));
        OcrLine farCode = new OcrLine("754 58", new Box(580f, 340f, 700f, 376f));
        Float ratio = QuickConnectCodeExtractor.findBestDigitHintHeightRatio(
                Arrays.asList(clock, farCode),
                1280,
                720
        );
        assertNotNull(ratio);
        assertEquals(36f / 720f, ratio, 0.001f);
    }

    @Test
    public void visibleBounds_proportionalZoom_anchorHint_andHuntSweep_workAccurately() {
        QuickConnectCodeExtractor.VisibleBounds b =
                QuickConnectCodeExtractor.computeVisibleBounds(980, 574, 1080, 1920);
        assertTrue(b.getTopFrac() > 0.30f && b.getBottomFrac() < 0.70f);
        assertEquals(1.0f, b.getRightFrac() - b.getLeftFrac(), 0.01f);
        assertTrue(b.getVisibleHeightPx() > 600f && b.getVisibleHeightPx() < 660f);

        // Small OCR code inside visible band (8% of viewfinder height) -> crisp jump in.
        Float zIn = QuickConnectCodeExtractor.computeProportionalZoomTarget(1.0f, 0.08f, 1.0f, 5.0f, false);
        assertNotNull(zIn);
        assertTrue(zIn >= 2.0f && zIn <= 2.9f);

        // Small QR code inside visible band (18% of viewfinder height) -> zooms toward QR sweet spot.
        Float zQr = QuickConnectCodeExtractor.computeProportionalZoomTarget(1.0f, 0.18f, 1.0f, 5.0f, true);
        assertNotNull(zQr);
        assertTrue(zQr >= 2.0f && zQr <= 2.9f);

        // Inside sweet spot -> holds steady.
        assertNull(QuickConnectCodeExtractor.computeProportionalZoomTarget(2.5f, 0.25f, 1.0f, 5.0f, false));
        assertNull(QuickConnectCodeExtractor.computeProportionalZoomTarget(2.5f, 0.50f, 1.0f, 5.0f, true));

        // Too large -> zooms out gently.
        Float zOut = QuickConnectCodeExtractor.computeProportionalZoomTarget(3.0f, 0.65f, 1.0f, 5.0f, false);
        assertNotNull(zOut);
        assertTrue(zOut < 3.0f && zOut >= 1.8f);

        // Anchor text detected when distant digits aren't readable yet.
        OcrLine anchor = new OcrLine("Quick Connect", new Box(260f, 920f, 820f, 970f));
        QuickConnectCodeExtractor.ZoomHint hint =
                QuickConnectCodeExtractor.findAutoZoomHint(Collections.singletonList(anchor), 1080, 1920, b);
        assertNotNull(hint);
        assertEquals(QuickConnectCodeExtractor.ZoomHintKind.ANCHOR_TEXT, hint.getKind());

        // Line outside visible band (e.g. y=250 in 1920-tall frame) is ignored.
        OcrLine outside = new OcrLine("Quick Connect", new Box(260f, 200f, 820f, 250f));
        assertNull(QuickConnectCodeExtractor.findAutoZoomHint(Collections.singletonList(outside), 1080, 1920, b));

        // Hunt sweep cycles 1.0 -> 2.0 -> 3.0 -> 4.0 -> 1.0 cleanly.
        assertEquals(2.0f, QuickConnectCodeExtractor.nextHuntZoomRatio(1.0f, 1.0f, 5.0f), 0.01f);
        assertEquals(3.0f, QuickConnectCodeExtractor.nextHuntZoomRatio(2.0f, 1.0f, 5.0f), 0.01f);
        assertEquals(4.0f, QuickConnectCodeExtractor.nextHuntZoomRatio(3.0f, 1.0f, 5.0f), 0.01f);
        assertEquals(1.0f, QuickConnectCodeExtractor.nextHuntZoomRatio(4.0f, 1.0f, 5.0f), 0.01f);
    }

    @Test
    public void extractBestCandidate_handlesLabeledLookalikesMultiChunkSplitsAndNoiseOnSameLine() {
        OcrLine labeled = new OcrLine("Code: 754 5B8", new Box(360f, 320f, 920f, 410f));
        Candidate c1 = QuickConnectCodeExtractor.extractBestCandidate(Collections.singletonList(labeled), 1280, 720);
        assertNotNull(c1);
        assertEquals("754588", c1.getCode());
        assertFalse(c1.getExactDigits());

        OcrLine symbols = new OcrLine("754 $88", new Box(400f, 320f, 880f, 410f));
        Candidate cSym = QuickConnectCodeExtractor.extractBestCandidate(Collections.singletonList(symbols), 1280, 720);
        assertNotNull(cSym);
        assertEquals("754588", cSym.getCode());
        assertFalse(cSym.getExactDigits());

        OcrLine nines = new OcrLine("754 5q8", new Box(400f, 320f, 880f, 410f));
        Candidate cNine = QuickConnectCodeExtractor.extractBestCandidate(Collections.singletonList(nines), 1280, 720);
        assertNotNull(cNine);
        assertEquals("754598", cNine.getCode());

        OcrLine clockAndCode = new OcrLine("12:34 754·588", new Box(360f, 320f, 920f, 410f));
        Candidate cClock = QuickConnectCodeExtractor.extractBestCandidate(Collections.singletonList(clockAndCode), 1280, 720);
        assertNotNull(cClock);
        assertEquals("754588", cClock.getCode());
        assertTrue(cClock.getExactDigits());

        // Rejects 7-digit spaced sequence so "123 456 7" never locks as "123456".
        OcrLine sevenSpaced = new OcrLine("123 456 7", new Box(360f, 320f, 920f, 410f));
        assertNull(QuickConnectCodeExtractor.extractBestCandidate(Collections.singletonList(sevenSpaced), 1280, 720));

        // Joins 3 and 6 split OCR lines on the same row.
        OcrLine p1 = new OcrLine("75", new Box(380f, 320f, 460f, 405f));
        OcrLine p2 = new OcrLine("45", new Box(520f, 322f, 600f, 407f));
        OcrLine p3 = new OcrLine("88", new Box(660f, 321f, 740f, 406f));
        Candidate cChain = QuickConnectCodeExtractor.extractBestCandidate(Arrays.asList(p1, p2, p3), 1280, 720);
        assertNotNull(cChain);
        assertEquals("754588", cChain.getCode());
        assertTrue(cChain.getExactDigits());

        // Joins glare chunk "5B8" with "754".
        OcrLine g1 = new OcrLine("754", new Box(420f, 320f, 580f, 405f));
        OcrLine g2 = new OcrLine("5B8", new Box(640f, 322f, 800f, 407f));
        Candidate cGlareJoin = QuickConnectCodeExtractor.extractBestCandidate(Arrays.asList(g1, g2), 1280, 720);
        assertNotNull(cGlareJoin);
        assertEquals("754588", cGlareJoin.getCode());
        assertFalse(cGlareJoin.getExactDigits());
    }

    @Test
    public void fastExactConsensus_locksInTwoCleanReads_holdsForThreeOnLookalikesOrConflicts() {
        CodeConsensusTracker tracker = new CodeConsensusTracker(3, 3500L, 2, 1200L);
        Candidate exact = new Candidate("754588", true, 120f);
        Candidate glare = new Candidate("754588", false, 95f);
        Candidate conflict = new Candidate("754580", true, 110f);

        assertFalse(tracker.submit(exact, 1000L).getLocked());
        CodeConsensusTracker.Progress locked = tracker.submit(exact, 1300L);
        assertNotNull(locked);
        assertTrue(locked.getLocked());
        assertEquals(2, locked.getVotes());

        // Any lookalike vote requires 3 votes.
        tracker.reset();
        assertFalse(tracker.submit(exact, 2000L).getLocked());
        assertFalse(tracker.submit(glare, 2300L).getLocked());
        assertTrue(tracker.submit(exact, 2600L).getLocked());

        // Recent conflicting vote holds until 3 agreeing votes arrive.
        tracker.reset();
        assertFalse(tracker.submit(exact, 3000L).getLocked());
        assertFalse(tracker.submit(conflict, 3200L).getLocked());
        assertFalse(tracker.submit(exact, 3500L).getLocked());
        assertTrue(tracker.submit(exact, 3800L).getLocked());
    }

    @Test
    public void cropRectBounds_rawCropMapping_anchorZoom_andGentleHunt_areGeometricallyExact() {
        // 1920x1080 sensor rotated 90 deg CW -> rotated frame 1080x1920.
        QuickConnectCodeExtractor.VisibleBounds vb =
                QuickConnectCodeExtractor.computeVisibleBoundsFromCropRect(0, 200, 1920, 880, 1920, 1080, 90);
        assertEquals(200f / 1080f, vb.getLeftFrac(), 0.005f);
        assertEquals(880f / 1080f, vb.getRightFrac(), 0.005f);
        assertEquals(0f, vb.getTopFrac(), 0.005f);
        assertEquals(1f, vb.getBottomFrac(), 0.005f);

        // Inverse mapping for 90 deg CW maps left-of-rotated-frame band to bottom-of-raw-buffer.
        QuickConnectCodeExtractor.RawCropRect raw =
                QuickConnectCodeExtractor.mapRotatedFractionsToRawRect(0.0f, 0.4f, 0.2f, 0.6f, 1920, 1080, 90);
        assertEquals(768, raw.getLeft());
        assertEquals(1152, raw.getRight());
        assertEquals(864, raw.getTop());
        assertEquals(1080, raw.getBottom());

        // Close anchor text holds zoom steady; distant anchor text zooms gently (never jumps to 2.4X).
        assertNull(QuickConnectCodeExtractor.computeAnchorZoomTarget(1.0f, 0.09f, 1.0f, 4.0f));
        Float gentle = QuickConnectCodeExtractor.computeAnchorZoomTarget(1.0f, 0.04f, 1.0f, 4.0f);
        assertNotNull(gentle);
        assertTrue(gentle > 1.2f && gentle <= 1.85f);

        // Gentle hunt cycles 1.0 -> 1.8 -> 2.6 -> 1.0.
        assertEquals(1.8f, QuickConnectCodeExtractor.nextGentleHuntZoomRatio(1.0f, 1.0f, 5.0f), 0.01f);
        assertEquals(2.6f, QuickConnectCodeExtractor.nextGentleHuntZoomRatio(1.8f, 1.0f, 5.0f), 0.01f);
        assertEquals(1.0f, QuickConnectCodeExtractor.nextGentleHuntZoomRatio(2.6f, 1.0f, 5.0f), 0.01f);

        // Labeled QR payload is supported while unrelated text stays rejected.
        assertEquals("754588", QuickConnectCodeExtractor.extractCodeFromQr("Quick Connect: 754 588"));
        assertEquals("754588", QuickConnectCodeExtractor.extractCodeFromQr("code=754588"));
        assertNull(QuickConnectCodeExtractor.extractCodeFromQr("Welcome to Jellyfin"));
    }
}
