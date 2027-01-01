package com.fishbowl.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.fishbowl.app.repair.LibraryFileHealthItem;
import com.fishbowl.app.repair.LibraryHealthStatus;
import com.fishbowl.app.repair.MatroskaSeekHeadInspector;
import com.fishbowl.app.repair.MkvInspectionReport;
import com.fishbowl.app.repair.MkvRepairEngine;
import com.fishbowl.app.repair.MkvRepairOptions;
import com.fishbowl.app.repair.MkvRepairVerification;
import com.fishbowl.app.repair.RemuxMode;
import com.fishbowl.app.repair.StorageCheckResult;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class MkvRepairTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    private static byte[] element(long id, byte[] payload) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        writeId(out, id);
        writeSize(out, payload.length);
        out.write(payload);
        return out.toByteArray();
    }

    private static void writeId(ByteArrayOutputStream out, long id) {
        if (id <= 0xFFL) {
            out.write((int) id);
        } else if (id <= 0xFFFFL) {
            out.write((int) ((id >> 8) & 0xFF));
            out.write((int) (id & 0xFF));
        } else if (id <= 0xFFFFFFL) {
            out.write((int) ((id >> 16) & 0xFF));
            out.write((int) ((id >> 8) & 0xFF));
            out.write((int) (id & 0xFF));
        } else {
            out.write((int) ((id >> 24) & 0xFF));
            out.write((int) ((id >> 16) & 0xFF));
            out.write((int) ((id >> 8) & 0xFF));
            out.write((int) (id & 0xFF));
        }
    }

    private static void writeSize(ByteArrayOutputStream out, int size) {
        // 4-byte EBML VINT size (marker bit 0x10) keeps offsets fixed regardless of small sizes.
        out.write(0x10 | ((size >> 24) & 0x0F));
        out.write((size >> 16) & 0xFF);
        out.write((size >> 8) & 0xFF);
        out.write(size & 0xFF);
    }

    private static byte[] seekEntry(long targetId, long position) throws IOException {
        ByteArrayOutputStream idBytes = new ByteArrayOutputStream();
        writeId(idBytes, targetId);
        byte[] posBytes = new byte[]{
                (byte) ((position >> 24) & 0xFF),
                (byte) ((position >> 16) & 0xFF),
                (byte) ((position >> 8) & 0xFF),
                (byte) (position & 0xFF)
        };
        ByteArrayOutputStream inner = new ByteArrayOutputStream();
        inner.write(element(MatroskaSeekHeadInspector.ID_SEEK_ID, idBytes.toByteArray()));
        inner.write(element(MatroskaSeekHeadInspector.ID_SEEK_POSITION, posBytes));
        return element(MatroskaSeekHeadInspector.ID_SEEK, inner.toByteArray());
    }

    private File writeSyntheticMkv(
            String name,
            boolean includeSeekHead,
            boolean includeCuesRef,
            boolean includeNestedSeekHead,
            boolean corruptCuesOffset
    ) throws IOException {
        byte[] ebmlHeader = element(MatroskaSeekHeadInspector.ID_EBML, new byte[]{0x42, (byte) 0x86, (byte) 0x81, 0x01});
        byte[] info = element(MatroskaSeekHeadInspector.ID_INFO, new byte[]{0x00, 0x01, 0x02});
        byte[] tracks = element(MatroskaSeekHeadInspector.ID_TRACKS, new byte[]{0x00, 0x03, 0x04});
        byte[] cluster = element(MatroskaSeekHeadInspector.ID_CLUSTER, new byte[]{0x00, 0x05, 0x06, 0x07});
        byte[] cues = element(MatroskaSeekHeadInspector.ID_CUES, new byte[]{0x00, 0x08, 0x09});

        ByteArrayOutputStream segPayload = new ByteArrayOutputStream();
        if (includeSeekHead) {
            // Compute fixed SeekHead length using dummy positions first.
            ByteArrayOutputStream dummySh = new ByteArrayOutputStream();
            dummySh.write(seekEntry(MatroskaSeekHeadInspector.ID_INFO, 0L));
            dummySh.write(seekEntry(MatroskaSeekHeadInspector.ID_TRACKS, 0L));
            if (includeCuesRef) {
                dummySh.write(seekEntry(MatroskaSeekHeadInspector.ID_CUES, 0L));
            }
            if (includeNestedSeekHead) {
                dummySh.write(seekEntry(MatroskaSeekHeadInspector.ID_SEEK_HEAD, 0L));
            }
            int shTotalLen = element(MatroskaSeekHeadInspector.ID_SEEK_HEAD, dummySh.toByteArray()).length;
            long infoPos = shTotalLen;
            long tracksPos = infoPos + info.length;
            long cuesPos = tracksPos + tracks.length + cluster.length;
            if (corruptCuesOffset) {
                cuesPos = tracksPos + tracks.length; // Points at Cluster instead of Cues!
            }

            ByteArrayOutputStream realSh = new ByteArrayOutputStream();
            realSh.write(seekEntry(MatroskaSeekHeadInspector.ID_INFO, infoPos));
            realSh.write(seekEntry(MatroskaSeekHeadInspector.ID_TRACKS, tracksPos));
            if (includeCuesRef) {
                realSh.write(seekEntry(MatroskaSeekHeadInspector.ID_CUES, cuesPos));
            }
            if (includeNestedSeekHead) {
                realSh.write(seekEntry(MatroskaSeekHeadInspector.ID_SEEK_HEAD, cuesPos));
            }
            segPayload.write(element(MatroskaSeekHeadInspector.ID_SEEK_HEAD, realSh.toByteArray()));
        }

        segPayload.write(info);
        segPayload.write(tracks);
        segPayload.write(cluster);
        segPayload.write(cues);

        byte[] segment = element(MatroskaSeekHeadInspector.ID_SEGMENT, segPayload.toByteArray());
        File file = tempFolder.newFile(name);
        try (FileOutputStream fos = new FileOutputStream(file)) {
            fos.write(ebmlHeader);
            fos.write(segment);
        }
        return file;
    }

    @Test
    public void seekHeadInspector_healthyMkvPasses() throws Exception {
        File mkv = writeSyntheticMkv("healthy.mkv", true, true, false, false);
        MatroskaSeekHeadInspector.SeekHeadReport report = MatroskaSeekHeadInspector.inspect(mkv);
        assertTrue(report.isMatroska());
        assertTrue(report.getHasSeekHead());
        assertTrue(report.getHasInfoRef());
        assertTrue(report.getHasTracksRef());
        assertTrue(report.getHasCuesRef());
        assertFalse(report.getHasNestedSeekHead());
        assertTrue(report.getCuesOffsetValid());
        assertTrue(report.isHealthy());
        assertTrue(report.getIssues().isEmpty());
    }

    @Test
    public void seekHeadInspector_detectsMissingSeekHead() throws Exception {
        File mkv = writeSyntheticMkv("missing_sh.mkv", false, false, false, false);
        MatroskaSeekHeadInspector.SeekHeadReport report = MatroskaSeekHeadInspector.inspect(mkv);
        assertTrue(report.isMatroska());
        assertFalse(report.getHasSeekHead());
        assertFalse(report.isHealthy());
        assertTrue(report.getIssues().stream().anyMatch(s -> s.toLowerCase().contains("missing")));
    }

    @Test
    public void seekHeadInspector_detectsMissingCuesRef() throws Exception {
        File mkv = writeSyntheticMkv("missing_cues.mkv", true, false, false, false);
        MatroskaSeekHeadInspector.SeekHeadReport report = MatroskaSeekHeadInspector.inspect(mkv);
        assertTrue(report.isMatroska());
        assertFalse(report.getHasCuesRef());
        assertFalse(report.isHealthy());
        assertTrue(report.getIssues().stream().anyMatch(s -> s.contains("Cues")));
    }

    @Test
    public void seekHeadInspector_detectsNestedSeekHeadReference() throws Exception {
        File mkv = writeSyntheticMkv("nested_sh.mkv", true, true, true, false);
        MatroskaSeekHeadInspector.SeekHeadReport report = MatroskaSeekHeadInspector.inspect(mkv);
        assertTrue(report.isMatroska());
        assertTrue(report.getHasNestedSeekHead());
        assertFalse(report.isHealthy());
        assertTrue(report.getIssues().stream().anyMatch(s -> s.contains("another SeekHead")));
    }

    @Test
    public void seekHeadInspector_detectsInvalidCuesOffset() throws Exception {
        File mkv = writeSyntheticMkv("bad_offset.mkv", true, true, false, true);
        MatroskaSeekHeadInspector.SeekHeadReport report = MatroskaSeekHeadInspector.inspect(mkv);
        assertTrue(report.isMatroska());
        assertTrue(report.getHasCuesRef());
        assertFalse(report.getCuesOffsetValid());
        assertFalse(report.isHealthy());
    }

    @Test
    public void seekHeadInspector_rejectsNonMkvFile() throws Exception {
        File nonMkv = tempFolder.newFile("not_mkv.mp4");
        try (FileOutputStream fos = new FileOutputStream(nonMkv)) {
            fos.write("0000ftypisom00000000mp42".getBytes());
        }
        MatroskaSeekHeadInspector.SeekHeadReport report = MatroskaSeekHeadInspector.inspect(nonMkv);
        assertFalse(report.isMatroska());
        assertFalse(report.isHealthy());
    }

    @Test
    public void parseFfprobeJson_extractsMultiAudioSubtitlesAttachmentsAndMetadata() throws Exception {
        String json = "{"
                + "\"format\":{"
                + "\"format_name\":\"matroska,webm\","
                + "\"duration\":\"5400.5\","
                + "\"bit_rate\":\"4200000\","
                + "\"tags\":{\"title\":\"Test Movie\",\"ENCODER\":\"Lavf\"}"
                + "},"
                + "\"streams\":["
                + "{\"index\":0,\"codec_type\":\"video\",\"codec_name\":\"hevc\",\"profile\":\"Main 10\",\"width\":1920,\"height\":1080,\"bits_per_raw_sample\":\"10\",\"disposition\":{\"default\":1}},"
                + "{\"index\":1,\"codec_type\":\"audio\",\"codec_name\":\"eac3\",\"channels\":6,\"channel_layout\":\"5.1\",\"sample_rate\":\"48000\",\"tags\":{\"language\":\"hin\"},\"disposition\":{\"default\":1}},"
                + "{\"index\":2,\"codec_type\":\"audio\",\"codec_name\":\"aac\",\"channels\":2,\"channel_layout\":\"stereo\",\"sample_rate\":\"48000\",\"tags\":{\"language\":\"eng\"}},"
                + "{\"index\":3,\"codec_type\":\"subtitle\",\"codec_name\":\"ass\",\"tags\":{\"language\":\"eng\"},\"disposition\":{\"default\":1}},"
                + "{\"index\":4,\"codec_type\":\"subtitle\",\"codec_name\":\"webvtt\",\"tags\":{\"language\":\"spa\"},\"disposition\":{\"forced\":1}},"
                + "{\"index\":5,\"codec_type\":\"attachment\",\"codec_name\":\"ttf\",\"tags\":{\"filename\":\"Roboto.ttf\",\"mimetype\":\"application/x-truetype-font\"}},"
                + "{\"index\":6,\"codec_type\":\"data\",\"codec_name\":\"bin_data\"}"
                + "],"
                + "\"chapters\":[{\"id\":1},{\"id\":2}]"
                + "}";

        File fake = tempFolder.newFile("sample.mkv");
        MatroskaSeekHeadInspector.SeekHeadReport sh = new MatroskaSeekHeadInspector.SeekHeadReport(
                true, true, 1, true, true, true, false, true, true, true, 40L, 100L, 200L, 300L, Collections.emptyList()
        );
        MkvInspectionReport report = MkvRepairEngine.parseFfprobeJson(
                json, "sample.mkv", fake.getAbsolutePath(), 5_000_000L, sh, Collections.emptyList()
        );

        assertTrue(report.isValid());
        assertEquals(1, report.getVideoStreams().size());
        assertEquals("hevc", report.getVideoStreams().get(0).getCodec());
        assertEquals(2, report.getAudioStreams().size());
        assertEquals(2, report.getSubtitleStreams().size());
        assertEquals("ass", report.getSubtitleStreams().get(0).getCodec());
        assertEquals("webvtt", report.getSubtitleStreams().get(1).getCodec());
        assertEquals(1, report.getAttachmentStreams().size());
        assertEquals("Roboto.ttf", report.getAttachmentStreams().get(0).getAttachmentFileName());
        assertEquals(1, report.getOtherStreams().size());
        assertEquals(2, report.getChapterCount());
        assertEquals("Test Movie", report.getMetadata().get("title"));
        assertTrue(report.getWarnings().stream().anyMatch(w -> w.contains("unsupported")));
    }

    @Test
    public void buildRemuxCommand_usesStreamCopyWithoutReencoding() throws Exception {
        File fake = tempFolder.newFile("big.mkv");
        MatroskaSeekHeadInspector.SeekHeadReport sh = new MatroskaSeekHeadInspector.SeekHeadReport(
                true, true, 1, true, true, false, true, true, true, false, 40L, 100L, 200L, null, Collections.singletonList("nested")
        );
        MkvInspectionReport insp = MkvRepairEngine.parseFfprobeJson(
                "{\"format\":{\"format_name\":\"matroska\",\"duration\":\"100\"},\"streams\":[]}",
                "big.mkv", fake.getAbsolutePath(), 50L * 1024L * 1024L, sh, Collections.emptyList()
        );
        List<String> baseCmd = MkvRepairEngine.buildRemuxCommand("/bin/ffmpeg", "/in.mkv", "/out.mkv", insp, RemuxMode.BASELINE);
        assertTrue(baseCmd.contains("-map"));
        assertTrue(baseCmd.contains("0"));
        assertTrue(baseCmd.contains("-c"));
        assertTrue(baseCmd.contains("copy"));
        assertTrue(baseCmd.contains("-reserve_index_space"));
        assertFalse(baseCmd.contains("libx264"));
        assertFalse(baseCmd.contains("libx265"));

        List<String> cuesCmd = MkvRepairEngine.buildRemuxCommand("/bin/ffmpeg", "/in.mkv", "/out.mkv", insp, RemuxMode.CUES_TO_FRONT);
        assertTrue(cuesCmd.contains("-cues_to_front"));
        assertTrue(cuesCmd.contains("1"));

        List<String> safeCmd = MkvRepairEngine.buildRemuxCommand("/bin/ffmpeg", "/in.mkv", "/out.mkv", insp, RemuxMode.SAFE_GENPTS_SKIP_DATA);
        assertTrue(safeCmd.contains("+genpts"));
        assertTrue(safeCmd.contains("0:v?"));
        assertTrue(safeCmd.contains("0:a?"));
        assertTrue(safeCmd.contains("0:s?"));
        assertTrue(safeCmd.contains("0:t?"));
    }

    @Test
    public void verifyRepair_failsIfSeekHeadStillBrokenOrStreamLost() throws Exception {
        File healthyFile = writeSyntheticMkv("out_ok.mkv", true, true, false, false);
        File brokenFile = writeSyntheticMkv("out_bad.mkv", true, true, true, false);
        MatroskaSeekHeadInspector.SeekHeadReport okSh = MatroskaSeekHeadInspector.inspect(healthyFile);
        MatroskaSeekHeadInspector.SeekHeadReport badSh = MatroskaSeekHeadInspector.inspect(brokenFile);

        String fullJson = "{\"format\":{\"format_name\":\"matroska\",\"duration\":\"120.0\"},\"streams\":["
                + "{\"index\":0,\"codec_type\":\"video\",\"codec_name\":\"h264\"},"
                + "{\"index\":1,\"codec_type\":\"audio\",\"codec_name\":\"aac\"},"
                + "{\"index\":2,\"codec_type\":\"subtitle\",\"codec_name\":\"ass\"},"
                + "{\"index\":3,\"codec_type\":\"attachment\",\"codec_name\":\"ttf\"}"
                + "]}";
        String missingSubJson = "{\"format\":{\"format_name\":\"matroska\",\"duration\":\"120.0\"},\"streams\":["
                + "{\"index\":0,\"codec_type\":\"video\",\"codec_name\":\"h264\"},"
                + "{\"index\":1,\"codec_type\":\"audio\",\"codec_name\":\"aac\"},"
                + "{\"index\":2,\"codec_type\":\"attachment\",\"codec_name\":\"ttf\"}"
                + "]}";

        MkvInspectionReport before = MkvRepairEngine.parseFfprobeJson(fullJson, "movie.mkv", "/in.mkv", 1000L, badSh, Collections.emptyList());
        MkvInspectionReport afterGood = MkvRepairEngine.parseFfprobeJson(fullJson, "movie.mkv", healthyFile.getAbsolutePath(), healthyFile.length(), okSh, Collections.emptyList());
        MkvInspectionReport afterBadSh = MkvRepairEngine.parseFfprobeJson(fullJson, "movie.mkv", brokenFile.getAbsolutePath(), brokenFile.length(), badSh, Collections.emptyList());
        MkvInspectionReport afterLostSub = MkvRepairEngine.parseFfprobeJson(missingSubJson, "movie.mkv", healthyFile.getAbsolutePath(), healthyFile.length(), okSh, Collections.emptyList());

        MkvRepairVerification pass = MkvRepairEngine.verifyRepair(before, afterGood, healthyFile);
        assertTrue(pass.getPassed());
        assertTrue(pass.getSeekHeadHealthy());
        assertTrue(pass.getStreamsPreserved());
        assertNull(pass.getFailureReason());

        MkvRepairVerification failSh = MkvRepairEngine.verifyRepair(before, afterBadSh, brokenFile);
        assertFalse(failSh.getPassed());
        assertNotNull(failSh.getFailureReason());
        assertTrue(failSh.getFailureReason().contains("SeekHead"));

        MkvRepairVerification failSub = MkvRepairEngine.verifyRepair(before, afterLostSub, healthyFile);
        assertFalse(failSub.getPassed());
        assertFalse(failSub.getStreamsPreserved());
    }

    @Test
    public void storageGuardAndUniqueRepairedPathNeverOverwriteOriginal() throws Exception {
        File dir = tempFolder.getRoot();
        StorageCheckResult fail = MkvRepairEngine.checkFreeStorage(dir, Long.MAX_VALUE / 4, false);
        assertFalse(fail.getEnoughSpace());
        assertTrue(fail.getMessage().toLowerCase().contains("insufficient"));

        File orig = tempFolder.newFile("film.mkv");
        File first = MkvRepairEngine.buildUniqueRepairedFile(dir, orig.getName());
        assertEquals("film_repaired.mkv", first.getName());
        assertTrue(first.createNewFile());
        File second = MkvRepairEngine.buildUniqueRepairedFile(dir, orig.getName());
        assertEquals("film_repaired_2.mkv", second.getName());
    }

    @Test
    public void mapFfErrorToFriendlyMessage_hidesRawLogs() {
        assertTrue(MkvRepairEngine.mapFfErrorToFriendlyMessage(1, "No space left on device", false).contains("storage"));
        assertTrue(MkvRepairEngine.mapFfErrorToFriendlyMessage(1, "Invalid data found when processing input", false).contains("corrupted"));
        assertTrue(MkvRepairEngine.mapFfErrorToFriendlyMessage(1, "Permission denied", false).contains("permission"));
        assertTrue(MkvRepairEngine.mapFfErrorToFriendlyMessage(-1, "some raw stuff", true).contains("timed out"));
        String generic = MkvRepairEngine.mapFfErrorToFriendlyMessage(1, "frame=123 fps=45 raw internal dump", false);
        assertFalse(generic.contains("raw internal dump"));
    }

    @Test
    public void remuxProgressTracker_handlesClockFallbackSizeAndMissingDuration() {
        assertNull(MkvRepairEngine.parseOutTimeMicros("N/A"));
        assertNull(MkvRepairEngine.parseOutTimeMicros("-1000"));
        assertEquals(Long.valueOf(5_000_000L), MkvRepairEngine.parseOutTimeMicros("5000000"));
        assertNull(MkvRepairEngine.parseOutTimeClock("N/A"));
        assertNull(MkvRepairEngine.parseOutTimeClock("-00:00:01.000"));
        assertEquals(3661.5, MkvRepairEngine.parseOutTimeClock("01:01:01.500000"), 0.01);

        // Missing duration falls back to total_size / sourceSizeBytes so progress never stalls at 0%.
        MkvRepairEngine.RemuxProgressTracker noDur = new MkvRepairEngine.RemuxProgressTracker(null, 1000L);
        assertNull(noDur.onLine("out_time_us=N/A", 0L));
        assertNull(noDur.onLine("total_size=500", 500L));
        assertNull(noDur.onLine("speed=2.5x", 500L));
        MkvRepairEngine.ProgressSnapshot snap = noDur.onLine("progress=continue", 500L);
        assertNotNull(snap);
        assertEquals(48, snap.getPercent());
        assertTrue(snap.getMessage().contains("48%"));
        assertTrue(snap.getMessage().contains("2.5x"));

        // progress=end moves to 97% finalizing state.
        MkvRepairEngine.ProgressSnapshot endSnap = noDur.onLine("progress=end", 990L);
        assertNotNull(endSnap);
        assertEquals(97, endSnap.getPercent());
        assertTrue(endSnap.getMessage().toLowerCase().contains("index"));

        // Clock-format out_time works when out_time_us is absent/N/A.
        MkvRepairEngine.RemuxProgressTracker clockTracker = new MkvRepairEngine.RemuxProgressTracker(100.0, 0L);
        assertNull(clockTracker.onLine("out_time_us=N/A", 0L));
        assertNull(clockTracker.onLine("out_time=00:00:50.000000", 0L));
        MkvRepairEngine.ProgressSnapshot clockSnap = clockTracker.onLine("progress=continue", 0L);
        assertNotNull(clockSnap);
        assertEquals(48, clockSnap.getPercent());

        // When neither duration nor source size is known, percent is indeterminate (-1) with live byte text.
        MkvRepairEngine.RemuxProgressTracker unknown = new MkvRepairEngine.RemuxProgressTracker(null, 0L);
        MkvRepairEngine.ProgressSnapshot indSnap = unknown.onLine("progress=continue", 10L * 1024L * 1024L);
        assertNotNull(indSnap);
        assertEquals(-1, indSnap.getPercent());
        assertTrue(indSnap.getMessage().contains("10 MB"));
    }

    @Test
    public void classifyLibraryHealth_distinguishesHealthyWarningAndBrokenFiles() throws Exception {
        File empty = tempFolder.newFile("empty.mkv");
        LibraryFileHealthItem emptyItem = MkvRepairEngine.classifyLibraryHealth(
                empty, "mkv", "empty.mkv", "Movies", null, null
        );
        assertEquals(LibraryHealthStatus.BROKEN, emptyItem.getStatus());
        assertFalse(emptyItem.getCanRepairContainer());

        File healthyMkv = writeSyntheticMkv("ok_lib.mkv", true, true, false, false);
        File brokenShMkv = writeSyntheticMkv("bad_sh_lib.mkv", true, false, true, false);
        MatroskaSeekHeadInspector.SeekHeadReport okSh = MatroskaSeekHeadInspector.inspect(healthyMkv);
        MatroskaSeekHeadInspector.SeekHeadReport badSh = MatroskaSeekHeadInspector.inspect(brokenShMkv);

        String okJson = "{\"format\":{\"format_name\":\"matroska,webm\",\"duration\":\"120.0\"},\"streams\":["
                + "{\"index\":0,\"codec_type\":\"video\",\"codec_name\":\"hevc\",\"height\":1080},"
                + "{\"index\":1,\"codec_type\":\"audio\",\"codec_name\":\"eac3\"}"
                + "]}";
        MkvInspectionReport okReport = MkvRepairEngine.parseFfprobeJson(
                okJson, healthyMkv.getName(), healthyMkv.getAbsolutePath(), healthyMkv.length(), okSh, Collections.emptyList()
        );
        LibraryFileHealthItem okItem = MkvRepairEngine.classifyLibraryHealth(
                healthyMkv, "mkv", healthyMkv.getName(), "Movies", okSh, okReport
        );
        assertEquals(LibraryHealthStatus.HEALTHY, okItem.getStatus());
        assertFalse(okItem.getCanRepairContainer());

        MkvInspectionReport badShReport = MkvRepairEngine.parseFfprobeJson(
                okJson, brokenShMkv.getName(), brokenShMkv.getAbsolutePath(), brokenShMkv.length(), badSh, badSh.getIssues()
        );
        LibraryFileHealthItem warnItem = MkvRepairEngine.classifyLibraryHealth(
                brokenShMkv, "mkv", brokenShMkv.getName(), "Movies", badSh, badShReport
        );
        assertEquals(LibraryHealthStatus.WARNING, warnItem.getStatus());
        assertTrue(warnItem.getCanRepairContainer());

        File mp4 = tempFolder.newFile("movie.mp4");
        try (FileOutputStream fos = new FileOutputStream(mp4)) {
            fos.write("0000ftypisom00000000mp42".getBytes());
        }
        MatroskaSeekHeadInspector.SeekHeadReport nonMkvSh = MatroskaSeekHeadInspector.inspect(mp4);
        MkvInspectionReport mp4Report = MkvRepairEngine.parseFfprobeJson(
                "{\"format\":{\"format_name\":\"mp4\",\"duration\":\"60.0\"},\"streams\":["
                        + "{\"index\":0,\"codec_type\":\"video\",\"codec_name\":\"h264\",\"height\":720}]}",
                mp4.getName(), mp4.getAbsolutePath(), mp4.length(), nonMkvSh, Collections.emptyList()
        );
        LibraryFileHealthItem mp4Item = MkvRepairEngine.classifyLibraryHealth(
                mp4, "mp4", mp4.getName(), "Movies", nonMkvSh, mp4Report
        );
        assertEquals(LibraryHealthStatus.HEALTHY, mp4Item.getStatus());
        assertFalse(mp4Item.getCanRepairContainer());

        MkvInspectionReport errReport = new MkvInspectionReport(
                healthyMkv.getName(), healthyMkv.getAbsolutePath(), healthyMkv.length(),
                null, null, null, Collections.emptyMap(),
                Collections.emptyList(), Collections.emptyList(), Collections.emptyList(),
                Collections.emptyList(), Collections.emptyList(), 0, okSh,
                Collections.emptyList(), "File could not be parsed by FFprobe"
        );
        LibraryFileHealthItem brokenItem = MkvRepairEngine.classifyLibraryHealth(
                healthyMkv, "mkv", healthyMkv.getName(), "Movies", okSh, errReport
        );
        assertEquals(LibraryHealthStatus.BROKEN, brokenItem.getStatus());
        assertFalse(brokenItem.getCanRepairContainer());
    }

    @Test
    public void options_buildLosslessSyncTrackMetadataAndScaledReserveSpace() throws Exception {
        assertEquals("200k", MkvRepairEngine.recommendedReserveIndexSpace(100L * 1024 * 1024));
        assertEquals("512k", MkvRepairEngine.recommendedReserveIndexSpace(3L * 1024 * 1024 * 1024));
        assertEquals("1024k", MkvRepairEngine.recommendedReserveIndexSpace(8L * 1024 * 1024 * 1024));
        assertEquals("2048k", MkvRepairEngine.recommendedReserveIndexSpace(20L * 1024 * 1024 * 1024));

        assertEquals("HDR10", MkvRepairEngine.detectHdrFormat("smpte2084", "bt2020", Collections.emptyList()));
        assertEquals("HLG", MkvRepairEngine.detectHdrFormat("arib-std-b67", "bt2020", Collections.emptyList()));
        assertEquals("DV/HDR10", MkvRepairEngine.detectHdrFormat("smpte2084", "bt2020",
                Collections.singletonList("DOVI configuration record")));
        assertEquals("Dolby Vision", MkvRepairEngine.detectHdrFormat("bt709", "bt709",
                Collections.singletonList("DOVI configuration record")));
        assertNull(MkvRepairEngine.detectHdrFormat("bt709", "bt709", Collections.emptyList()));

        File mkv = writeSyntheticMkv("opts.mkv", true, true, false, false);
        MatroskaSeekHeadInspector.SeekHeadReport sh = MatroskaSeekHeadInspector.inspect(mkv);
        String json = "{\"format\":{\"format_name\":\"matroska\",\"duration\":\"120.0\"},\"streams\":["
                + "{\"index\":0,\"codec_type\":\"video\",\"codec_name\":\"hevc\",\"color_transfer\":\"smpte2084\",\"color_primaries\":\"bt2020\"},"
                + "{\"index\":1,\"codec_type\":\"audio\",\"codec_name\":\"eac3\",\"tags\":{\"language\":\"eng\"},\"disposition\":{\"default\":1}},"
                + "{\"index\":2,\"codec_type\":\"audio\",\"codec_name\":\"aac\",\"tags\":{\"language\":\"hin\"}},"
                + "{\"index\":3,\"codec_type\":\"subtitle\",\"codec_name\":\"srt\",\"tags\":{\"language\":\"eng\"},\"disposition\":{\"forced\":1}}"
                + "]}";
        MkvInspectionReport before = MkvRepairEngine.parseFfprobeJson(json, "opts.mkv", mkv.getAbsolutePath(), 4L * 1024 * 1024 * 1024, sh, Collections.emptyList());
        assertEquals("HDR10", before.getVideoStreams().get(0).getHdrFormat());

        MkvRepairOptions opts = new MkvRepairOptions(
                true, true, false, 250,
                new HashSet<>(Arrays.asList(0, 2, 3)),
                2, -1, "Edited Title",
                Collections.singletonMap(2, "Hindi Stereo"),
                Collections.singletonMap(2, "hin")
        );
        List<String> cmd = MkvRepairEngine.buildRemuxCommand("/bin/ffmpeg", "/in.mkv", "/out.mkv", before, RemuxMode.BASELINE, opts);
        assertTrue(cmd.contains("-itsoffset"));
        assertTrue(cmd.contains("0.250"));
        assertTrue(cmd.contains("1:2"));
        assertTrue(cmd.contains("-avoid_negative_ts"));
        assertTrue(cmd.contains("make_zero"));
        assertTrue(cmd.contains("-disposition:a:0"));
        assertTrue(cmd.contains("default"));
        assertTrue(cmd.contains("-disposition:s:0"));
        assertTrue(cmd.contains("forced"));
        assertTrue(cmd.contains("title=Edited Title"));
        assertTrue(cmd.contains("title=Hindi Stereo"));
        assertTrue(cmd.contains("language=hin"));
        assertTrue(cmd.contains("512k"));
        assertTrue(cmd.contains("copy"));

        // Verify intentional track selection passes and warns if HDR transfer drops.
        String afterJson = "{\"format\":{\"format_name\":\"matroska\",\"duration\":\"120.2\",\"tags\":{\"title\":\"Edited Title\"}},\"streams\":["
                + "{\"index\":0,\"codec_type\":\"video\",\"codec_name\":\"hevc\",\"color_transfer\":\"bt709\"},"
                + "{\"index\":1,\"codec_type\":\"audio\",\"codec_name\":\"aac\"},"
                + "{\"index\":2,\"codec_type\":\"subtitle\",\"codec_name\":\"srt\"}"
                + "]}";
        MkvInspectionReport after = MkvRepairEngine.parseFfprobeJson(afterJson, "opts.mkv", mkv.getAbsolutePath(), mkv.length(), sh, Collections.emptyList());
        MkvRepairVerification ver = MkvRepairEngine.verifyRepair(before, after, mkv, opts);
        assertTrue(ver.getPassed());
        assertTrue(ver.getWarnings().stream().anyMatch(w -> w.contains("HDR")));
    }
}
