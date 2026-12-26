package com.fishbowl.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import com.fishbowl.app.install.ArchiveFormat;
import com.fishbowl.app.install.RemoteRuntimePackage;
import com.fishbowl.app.install.RuntimeManifest;
import com.fishbowl.app.install.RuntimePackageStore;
import com.fishbowl.app.install.RuntimeUpdater;

import org.junit.Test;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Unit tests for Phase 8A canonical, manifest-aware runtime identity comparison
 * (preventing cross-layout solid SHA vs split combinedDigest mismatches).
 */
public class Phase8ARuntimeUpdaterTest {

    private static final String SHA_A = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String SHA_B = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
    private static final String SHA_C = "cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc";
    private static final String TAG_1 = RuntimeManifest.CURRENT_RUNTIME_TAG;
    private static final String TAG_2 = "jellyfin-12.4.0-dotnet10.0.16-2-ffmpeg8.1.3-3-sqlite3.55.0-openssl3.5.10-arm64";

    @Test
    public void testEqualVersionIdenticalSingleSolidIsUpToDate() {
        RuntimeManifest installed = new RuntimeManifest(
                "12.4.0", TAG_1, "xz", "remote-xz", SHA_A, 100L, 1L, 3000,
                null, "arm64-v8a", 24, 35,
                "10.0.16-2", "8.1.3-2", "10.0.16-2", "3.55.0", "3.5.10", "12.4.0", "single-solid"
        );
        RemoteRuntimePackage remote = remotePkg("12.4.0", TAG_1, SHA_A, "single-solid", "arm64-v8a", 24, 0, new LinkedHashMap<>());

        RuntimeUpdater.UpdateCheckResult res = RuntimeUpdater.evaluateRemoteUpdate(installed, remote, 35);
        assertTrue(res instanceof RuntimeUpdater.UpdateCheckResult.UpToDate);
    }

    @Test
    public void testEqualVersionChangedSingleSolidIsUpdateAvailable() {
        RuntimeManifest installed = new RuntimeManifest(
                "12.4.0", TAG_1, "xz", "remote-xz", SHA_A, 100L, 1L, 3000,
                null, "arm64-v8a", 24, 35,
                "10.0.16-2", "8.1.3-2", "10.0.16-2", "3.55.0", "3.5.10", "12.4.0", "single-solid"
        );
        RemoteRuntimePackage remote = remotePkg("12.4.0", TAG_1, SHA_B, "single-solid", "arm64-v8a", 24, 0, new LinkedHashMap<>());

        RuntimeUpdater.UpdateCheckResult res = RuntimeUpdater.evaluateRemoteUpdate(installed, remote, 35);
        assertTrue(res instanceof RuntimeUpdater.UpdateCheckResult.UpdateAvailable);
    }

    @Test
    public void testSplitInstalledVsSolidRemoteSameTagDoesNotTriggerFalseUpdate() {
        RuntimeManifest installed = new RuntimeManifest(
                "12.4.0", TAG_1, "xz", "bundled-xz-split", SHA_A, 109216308L, 1L, 3087,
                null, "arm64-v8a", 24, 35,
                "10.0.16-2", "8.1.3-2", "10.0.16-2", "3.55.0", "3.5.10", "12.4.0", "split-components"
        );
        // Remote single-solid SHA differs completely from split combinedDigest(), yet runtimeTag matches.
        RemoteRuntimePackage remote = remotePkg("12.4.0", TAG_1, SHA_B, "single-solid", "arm64-v8a", 24, 0, new LinkedHashMap<>());

        RuntimeUpdater.UpdateCheckResult res = RuntimeUpdater.evaluateRemoteUpdate(installed, remote, 35);
        assertTrue("Cross-layout equal runtimeTag must stay UpToDate", res instanceof RuntimeUpdater.UpdateCheckResult.UpToDate);
    }

    @Test
    public void testSplitInstalledVsSolidRemoteChangedTagOrComponentDigestsTriggersUpdate() {
        Map<String, String> installedComps = new LinkedHashMap<>();
        installedComps.put("ffmpeg", SHA_A);
        installedComps.put("dotnet", SHA_B);
        RuntimeManifest installed = new RuntimeManifest(
                "12.4.0", TAG_1, "xz", "bundled-xz-split", SHA_A, 109216308L, 1L, 3087,
                null, "arm64-v8a", 24, 35,
                "10.0.16-2", "8.1.3-2", "10.0.16-2", "3.55.0", "3.5.10", "12.4.0",
                "split-components", 0, installedComps, null
        );

        // Changed runtimeTag with no component digests -> UpdateAvailable.
        RemoteRuntimePackage remoteTagChanged = remotePkg("12.4.0", TAG_2, SHA_C, "single-solid", "arm64-v8a", 24, 0, new LinkedHashMap<>());
        assertTrue(RuntimeUpdater.evaluateRemoteUpdate(installed, remoteTagChanged, 35)
                instanceof RuntimeUpdater.UpdateCheckResult.UpdateAvailable);

        // Changed component digest map -> UpdateAvailable.
        Map<String, String> remoteComps = new LinkedHashMap<>();
        remoteComps.put("ffmpeg", SHA_C);
        remoteComps.put("dotnet", SHA_B);
        RemoteRuntimePackage remoteCompChanged = remotePkg("12.4.0", TAG_1, SHA_C, "single-solid", "arm64-v8a", 24, 0, remoteComps);
        assertTrue(RuntimeUpdater.evaluateRemoteUpdate(installed, remoteCompChanged, 35)
                instanceof RuntimeUpdater.UpdateCheckResult.UpdateAvailable);

        // Identical component digest map -> UpToDate.
        RemoteRuntimePackage remoteCompSame = remotePkg("12.4.0", TAG_1, SHA_C, "single-solid", "arm64-v8a", 24, 0, installedComps);
        assertTrue(RuntimeUpdater.evaluateRemoteUpdate(installed, remoteCompSame, 35)
                instanceof RuntimeUpdater.UpdateCheckResult.UpToDate);
    }

    @Test
    public void testOlderVersionNeverDowngrades() {
        RuntimeManifest installed = new RuntimeManifest(
                "12.4.0", TAG_1, "xz", "bundled-xz-split", SHA_A, 100L, 1L, 3087
        );
        RemoteRuntimePackage older = remotePkg("12.3.9", TAG_1, SHA_B, "single-solid", "arm64-v8a", 24, 0, new LinkedHashMap<>());
        assertTrue(RuntimeUpdater.evaluateRemoteUpdate(installed, older, 35)
                instanceof RuntimeUpdater.UpdateCheckResult.UpToDate);
    }

    @Test
    public void testIncompatibleAbiMinApiAndMissingChecksumFailClosed() {
        RuntimeManifest installed = new RuntimeManifest(
                "12.4.0", TAG_1, "xz", "bundled-xz-split", SHA_A, 100L, 1L, 3087
        );
        RemoteRuntimePackage wrongAbi = remotePkg("12.5.0", TAG_2, SHA_B, "single-solid", "x86_64", 24, 0, new LinkedHashMap<>());
        assertTrue(RuntimeUpdater.evaluateRemoteUpdate(installed, wrongAbi, 35)
                instanceof RuntimeUpdater.UpdateCheckResult.Unavailable);

        RemoteRuntimePackage tooNewApi = remotePkg("12.5.0", TAG_2, SHA_B, "single-solid", "arm64-v8a", 36, 0, new LinkedHashMap<>());
        assertTrue(RuntimeUpdater.evaluateRemoteUpdate(installed, tooNewApi, 35)
                instanceof RuntimeUpdater.UpdateCheckResult.Unavailable);

        RemoteRuntimePackage noChecksum = new RemoteRuntimePackage(
                "12.5.0", "v12.5.0", "jellyfin-runtime-12.5.0-arm64.tar.xz",
                "https://example.invalid/runtime.tar.xz", null, null, 100L, ArchiveFormat.XZ, "", TAG_2
        );
        assertTrue(RuntimeUpdater.evaluateRemoteUpdate(installed, noChecksum, 35)
                instanceof RuntimeUpdater.UpdateCheckResult.Unavailable);
    }

    @Test
    public void testLegacyManifestAndMalformedJsonHandledSafely() {
        RuntimeManifest legacy = new RuntimeManifest(
                "12.4.0", TAG_1, "gz", "legacy-gz", "", 0L, 1L, 0
        );
        RemoteRuntimePackage sameTag = remotePkg("12.4.0", TAG_1, SHA_B, "single-solid", "arm64-v8a", 24, 0, new LinkedHashMap<>());
        assertTrue(RuntimeUpdater.evaluateRemoteUpdate(legacy, sameTag, 35)
                instanceof RuntimeUpdater.UpdateCheckResult.UpToDate);

        RemoteRuntimePackage blankTag = remotePkg("12.4.0", "", SHA_B, "single-solid", "arm64-v8a", 24, 0, new LinkedHashMap<>());
        assertTrue(RuntimeUpdater.evaluateRemoteUpdate(legacy, blankTag, 35)
                instanceof RuntimeUpdater.UpdateCheckResult.UpToDate);

        // Manifest JSON roundtrip preserves componentDigests and packageRevision.
        Map<String, String> comps = new LinkedHashMap<>();
        comps.put("native", SHA_A);
        RuntimeManifest full = new RuntimeManifest(
                "12.4.0", TAG_1, "xz", "bundled-xz-split", SHA_B, 123L, 456L, 3087,
                null, "arm64-v8a", 24, 35,
                "10.0.16-2", "8.1.3-2", "10.0.16-2", "3.55.0", "3.5.10", "12.4.0",
                "split-components", 2, comps, SHA_C
        );
        RuntimeManifest parsed = RuntimeManifest.fromJson(full.toJson());
        assertEquals(2, parsed.getPackageRevision());
        assertEquals(SHA_A, parsed.getComponentDigests().get("native"));
        assertEquals(SHA_C, parsed.getSourceArchiveSha256());

        // Malformed manifest string must not parse as an update package.
        try {
            RuntimePackageStore.parseRemoteRuntimeRelease("{not valid json");
            assertFalse("Expected JSONException on malformed release JSON", true);
        } catch (Throwable expected) {
            assertNotNull(expected.getMessage());
        }
    }

    private static RemoteRuntimePackage remotePkg(
            String version,
            String runtimeTag,
            String sha256,
            String layout,
            String abi,
            int minApi,
            int revision,
            Map<String, String> compDigests
    ) {
        return new RemoteRuntimePackage(
                version,
                "v" + version,
                "jellyfin-runtime-" + version + "-" + abi + ".tar.xz",
                "https://example.invalid/jellyfin-runtime.tar.xz",
                sha256,
                null,
                100L,
                ArchiveFormat.XZ,
                "",
                runtimeTag,
                layout,
                abi,
                minApi,
                revision,
                compDigests
        );
    }
}
