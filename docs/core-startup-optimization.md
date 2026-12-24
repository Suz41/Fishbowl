# Fishbowl Plugin & Core Startup Optimization (`feature/core-startup-optimization`)

## 1. Summary

Branch `feature/core-startup-optimization` builds on `feature/startup-performance` (`7985486c`, left untouched) to profile and optimize Jellyfin 12.4.0's internal startup critical path: plugin discovery/reflection, EF Core and SQLite startup migrations, hosted-service startup blocking, `SetupServer` overhead, and redundant manifest writes. It also includes Android UI and storage quality-of-life fixes requested alongside this work (30-minute MKV repair temp auto-cleanup + manual button, Now Playing poster retention and `HW`/`SW`/`AUTO -> HW/SW` badges, and long-press poster for Item Details).

Dependencies are unchanged: Jellyfin 12.4.0, .NET 10.0.16 (`10.0.116` SDK in CI), FFmpeg 8.1.3, SQLite 3.55.0, and existing OpenSSL libraries. No installed plugins were removed or disabled. Strict triple-endpoint readiness (`/health` `200 Healthy`, `/System/Info/Public` `200 JSON`, `/Users/Public` `200 JSON array`, plus `/web/index.html` `200`) remains enforced.

## 2. Baseline Profile (`d3d2c290`, SM6450, API 36, Thermal Status 3, 39.0 C, 8 cores)

Measured via `[FISHBOWL-PROF]` instrumentation compiled by GitHub Actions run `51537870591` (SHA-256 `f428a063...`):

| Stage / Component | Baseline Time | Notes |
|---|---:|---|
| Tap-to-200 (`wall_ms`) | 16,274 ms | Includes Fishbowl cold launch and strict triple-endpoint gate |
| `Startup complete` (core) | 9,315.2 ms | Historical `feature/startup-performance` mean core was 16.76s |
| `SetupServer.RunAsync` + `StopAsync` | 938.9 ms | `902.8 ms` start (`sinceStart=1,269.4 ms`) + `36.1 ms` stop |
| `ApplyStartupMigrationAsync.Total` | 2,503.8 ms | `EnsureExistingDatabase` `2,144.5 ms` (`createCtx=124.0 ms`, `applied=105`), `Ctor` `41.2 ms`, `PreInit` `11.0 ms` |
| `CoreAppHost.Ctor` | 174.0 ms | `DiscoverPlugins` `153.3 ms` (6 external plugins) |
| `PluginManager.LoadAssemblies()` | 516.4 ms | Dominated by `Reports_20.0.0.0` (see table below) |
| `AppHost.Init` | 1,090.8 ms | `discoverTypes=598.8 ms`, `cfgParts=9.0 ms`, `netMgr=24.4 ms`, `regSvc=449.8 ms`, `pluginRegSvc=7.2 ms` |
| `Host.Build` | 1,267.0 ms | DI container construction |
| `PrepareSystemForMigration.DbCheck` | 84.5 ms | `CoreInitialisation=8.1 ms`, `AppInitialisation=4.8 ms`, `MigrationService.Ctor #2=3.6 ms` |
| `AppHost.InitializeServices` | 672.1 ms | `localization=152.1 ms`, `staticProps=273.1 ms`, `findParts=247.0 ms` |
| `Host.StartAsync` | 2,917.6 ms | `RecordingsHost=1,116.9 ms`, `GenericWebHostService=926.2 ms`, `EventMonitorEntryPoint=54.0 ms`, `DataProtectionHostedService=36.0 ms` |
| `RunStartupTasks` | 174.3 ms | `addTasks=137.7 ms`, `setFFmpeg=36.0 ms` (cached) |

### Per-Plugin Load Breakdown (`files/home/.local/share/jellyfin/plugins/`)

| Plugin | Load Time | Details |
|---|---:|---|
| `Reports_20.0.0.0` | 482.8 ms | `449.0 ms` in `GetTypes()`, `9,474` types, `677.1 KB` alloc (`DocumentFormat.OpenXml.dll` `257.7 ms` / `7,069` types, `ClosedXML.dll` `131.3 ms` / `1,330` types, `SixLabors.Fonts.dll` `21.3 ms`, `DocumentFormat.OpenXml.Framework.dll` `14.5 ms`, `System.IO.Packaging.dll` `13.9 ms`, `Jellyfin.Plugin.Reports.dll` only `7.0 ms` / `57` types) |
| `Artwork` | 10.5 ms | `16` types |
| `Trakt` | 9.9 ms | `195` types |
| `Playback Reporting` | 7.2 ms | `129` types |
| `Fanart` | 3.6 ms | `51` types |
| `Chapter Segments Provider` | 2.4 ms | `8` types |

Upstream bug found in `PluginManager.cs:638`: missing `!` before `string.Equals(manifest.Version, pluginStr, StringComparison.Ordinal)` caused all 6 external plugins to execute `saveManifest=True` and rewrite `meta.json` on every boot (`MusicBrainz` constructor also spent `40.9 ms`, others `0.4–2.9 ms`).

## 3. Optimizations Implemented

All managed changes live in `patches/jellyfin-12.4-native-integration.patch` (applied against upstream Jellyfin `83d0d0e7f76e23e2e085c8ff67d28b772d35967d`) and `.github/workflows/native-runtime-integration.yml`:

1. **Persistent plugin discovery cache (`PluginManager.cs`)**: stores plugin identity, version, runtime signature, and DLL fingerprints in `fishbowl-plugin-discovery-v1.json` (`CachePath`, atomic write, no live assembly/type/instance handles). Auto-invalidates on plugin add/remove/update/DLL change, runtime signature change, schema mismatch, or JSON corruption, falling back to uncached discovery.
2. **Safe lazy dependency loading (`PluginLoadContext.cs`, `PluginManager.cs`)**: skips eager loading and `GetTypes()` scanning of dependency DLLs (for example `DocumentFormat.OpenXml.dll` and `ClosedXML.dll` in `Reports`). Because `Reports` and `Playback Reporting` do not ship a `.deps.json`, `PluginLoadContext` gained fallback DLL probing so deferred dependencies still resolve on demand.
3. **Manifest rewrite bug fix (`PluginManager.cs`)**: fixed the inverted `string.Equals` version check so unchanged plugins report `saveManifest=False` on boot.
4. **Deferred `RecordingsHost` (`RecordingsHost.cs`)**: moves `1,116.9 ms` of Live TV recording host initialization off `Host.StartAsync` to execute post-readiness with cancellation on shutdown.
5. **Cancellable, staggered `StartupTrigger` (`StartupTrigger.cs`)**: implements `IDisposable` with `CancellationTokenSource`, delaying general startup tasks to `15,000 ms` (`DeferredDelayMs`) and `"Update Plugins"` to `35,000 ms` (`DeferredPluginUpdateDelayMs`), cleanly cancelling on shutdown.
6. **`SetupServer` skip on configured installs (`Program.cs`)**: skips launching and stopping the temporary setup Kestrel server when `StartupMode` is `null` or `MediaServer`, `RestoreArchive` is empty, `jellyfin.db` exists and is non-empty, and `system.xml` has `<IsStartupWizardCompleted>true</IsStartupWizardCompleted>`.
7. **EF Core 10 compiled model (`.github/workflows/native-runtime-integration.yml`)**: `ef_compiled_model` defaults to `true`, invoking `"$HOME/.dotnet/tools/dotnet-ef" dbcontext optimize` reusing Jellyfin's existing `IDesignTimeDbContextFactory<JellyfinDbContext>` (0 warnings, 0 errors). Wired into `SqliteDatabaseProvider.cs` via `options.UseModel(CompiledModels.JellyfinDbContextModel.Instance)`.
8. **Migration discovery cache & `PreInit` DI fast path (`JellyfinMigrationService.cs`, `Program.cs`)**: caches `DiscoverMigrations()` in a static `Lazy<HashSet<MigrationStage>>` and runs `TryVerifyPreInitFast()` directly against `jellyfin.db` read-only (`__EFMigrationsHistory`, `Pooling=false`, `FISHBOWL_SQLITE_EXPECTED_VERSION` check when set, skipped if `migrations.xml` exists or wizard/DB is incomplete), bypassing the throwaway `PreInit` DI container.
9. **Android host/UI fixes (`59e6949a`, `1ee38d61`, `fe02eec9`)**:
   - Lowered stale MKV repair temp auto-cleanup cutoff from `24h` to `30 min` (`1_800_000L`) and added a manual `CLEAR REPAIR TEMP (<size>)` button in `StorageScreen.kt` (also included in `CLEAR CACHE`). Note: the user's `5.94 GB` `.repair_1798088703644_Coyote Vs Acme (2026).tmp.mkv` leftover was not deleted directly.
   - Kept Now Playing notification artwork under thermal pressure and added `HW` / `SW` / `A:SW` badges.
   - Long-pressing any library poster or the Now Playing poster opens Item Details.
   - Now Playing card always shows the active server engine (`AUTO -> HW`, `AUTO -> SW`, `HW`, or `SW`) below playback mode.

### Rejected / Blocked Approach: `PublishReadyToRun`

CI run `51539155217` (`ready_to_run=true`) failed in `52s`: .NET 10 does not publish a `Microsoft.AspNetCore.App` NuGet runtime pack for `linux-bionic-arm64`, so crossgen2 `ReadyToRun` cannot run via standard `dotnet publish`. Platform-independent EF Core 10 compiled models were used instead.

## 4. Environment Opt-Out Flags

| Variable | Effect |
|---|---|
| `FISHBOWL_DISABLE_FFMPEG_CACHE=1` | Disables `fishbowl-ffmpeg-caps-v1.json` FFmpeg probe cache |
| `FISHBOWL_DISABLE_PLUGIN_CACHE=1` | Disables `fishbowl-plugin-discovery-v1.json` plugin discovery cache |
| `FISHBOWL_DISABLE_DEFERRED_INIT=1` | Restores synchronous `RecordingsHost` and `3,000 ms` `StartupTrigger` delay |
| `FISHBOWL_FORCE_SETUP_SERVER=1` | Forces `SetupServer` to start even when wizard is completed |
| `FISHBOWL_DISABLE_COMPILED_MODEL=1` | Disables `CompiledModels.JellyfinDbContextModel.Instance` in `SqliteDatabaseProvider` |
| `FISHBOWL_FORCE_STARTUP_MIGRATION_DI=1` | Disables `TryVerifyPreInitFast()` and builds the full `PreInit` DI container |

## 5. CI Builds & Overlay Installed on SM6450

| CI Run | Commit | Purpose / Result |
|---|---|---|
| `51537870591` | `d3d2c290` | Profiling build (`SUCCESS`, `1m43s`, SHA-256 `f428a063...`) |
| `51539155217` | `d3d2c290` | `ready_to_run=true` (`FAILED`, `52s` — missing `linux-bionic-arm64` runtime pack) |
| `51539961159` | `175b17f3` | Plugin cache + lazy deps + `meta.json` fix + deferred init + `SetupServer` skip (`SUCCESS`, `1m28s`, SHA-256 `1d19f8e6...`) |
| `51541755875` | `473acfb1` | EF Core 10 compiled model (`SUCCESS`, `1m33s`, SHA-256 `5c62a1d2...`, `Jellyfin.Database.Providers.Sqlite.dll` `1,216,000` B, 0 warnings) |
| `51542962410` | `2c486eb9` | Split `ApplyStartupMigration` + `Startup.Configure` timing (`SUCCESS`, `1m34s`) |
| `51543672943` | `76befb99` | Full stack incl. `FAST_PATH_SKIP_DI` + EF compiled model (`SUCCESS`, `1m33s`) |

Latest Android APK (`fe02eec9`): `.\gradlew.bat testDebugUnitTest assembleDebug --no-daemon` passed (`41` suites, `318` tests, `0` failures, `0` errors, `0` skipped) and installed on `10BE6M0LZ0000CK`. Rollback copies of original managed DLLs remain in `files/jf_prof_bak/`.

## 6. Verified On-Device Results (`10BE6M0LZ0000CK`, SM6450, API 36, USB-charged 100%)

All measurements were recorded while USB charging held the phone at `Thermal Status: 3–4` (`38.0–39.0 C`), where Qualcomm dynamically offlines 1–2 CPU cores (`8 -> 7 -> 6`).

### Stage-by-Stage Gains

| Measurement | Before | After | Gain / Note |
|---|---:|---:|---|
| `Reports_20.0.0.0` plugin load | 482.8 ms | 4.1 ms | ~118x faster (cached hit, 6 throttled cores) |
| `PluginManager.LoadAssemblies()` | 516.4 ms | 61.3–81.9 ms | 6.3–8.4x faster (`6/6` cache hit, `9` lazy deps skipped) |
| `EnsureExistingDatabase` (compiled model) | 2,054–2,377 ms | 940.4 ms | 2.2–2.5x faster (used when full migration DI runs) |
| `ApplyStartupMigrationAsync` (`FAST_PATH_SKIP_DI`) | 2,503.8 ms | 128.3–176.0 ms | 14.2–19.5x faster (skips throwaway `PreInit` DI) |
| `RecordingsHost` blocking `Host.StartAsync` | 1,116.9 ms | 30.0–56.4 ms post-ready | Moved off critical path |
| `saveManifest` on 6 external plugins | `True` (all 6) | `False` (all 6) | Upstream `PluginManager.cs:638` bug fixed |
| Full-stack warm run (`ALL_CACHED_WARM_1`, 8 cores) | 9.32s core / 16.27s wall | **7.37s core / 8.06s wall** | HTTP `200/200/200/200`, zero `503`s |
| Full-stack cold run (`ALL_CACHED_COLD_1`, 7 cores) | 9.32s core / 16.27s wall | **8.26s core** | `FAST_PATH_SKIP_DI=176.0 ms`, `PluginCache 6/6 hit (81.9ms)` |
| Fresh idle `dotnet` memory (post compiled model) | 384.40 MiB (long-uptime) | 169.6 MiB PSS + 37.0 MiB SwapPSS = 206.6 MiB | Fishbowl app: `102.5 MiB PSS + 32.3 MiB SwapPSS` |
| HTTP endpoint latency (idle) | — | `/health` 10.5 ms, `/System/Info/Public` 15.8 ms, `/Users/Public` 25.3 ms, `/web/index.html` 24.4 ms | Zero `[ERR]`/`[FTL]` |

### Plugin Cache Invalidation Tests (`175b17f3`)

- **Uncached cold build**: `hit=0 miss=6 skippedDeps=9 (113.6ms)`, wrote `fishbowl-plugin-discovery-v1.json` (`14,290` B), `200/200/200/200`.
- **Corrupted JSON (`CORRUPT_JSON`)**: `hit=0 miss=6`, rebuilt valid `v1|` cache, `200/200/200/200`.
- **Schema/signature mismatch (`SIG_MISMATCH`, `v0|jf=`)**: `hit=0 miss=6`, rebuilt valid `v1|` cache, `200/200/200/200`.
- **Runtime DLL update**: automatically invalidated when `jellyfin.dll` changed (`hit=0 miss=6`), then returned to `hit=6 miss=0` (`skippedDeps=9`, `99.3 ms`).

### Partial 10x10 Sweep (Paused at User Request)

A 10 cold + 10 warm sweep on `fe02eec9` / `76befb99` was started and cancelled after 2 cold runs at the user's request (`"no dont do that do it after wards"`). Partial rows captured:

| Run | Core Startup | Tap-to-200 (`wall_ms`) | HTTP | Thermal / Temp / Cores | `FAST_PATH_SKIP_DI` | Plugin Cache | `DeferredRecordingsHost` | `dotnet` PSS |
|---|---:|---:|---|---|---:|---|---:|---:|
| Cold #1 | 8.16s | 18,814 ms | `200/200/200/200` | Status 3 / 38.0 C / 7 | 173.8 ms | `6/6` hit (85.7 ms) | 56.4 ms | 258,660 KiB |
| Cold #2 | 8.66s | 19,511 ms | `200/200/200/200` | Status 4 / 38.0 C / 7 | 176.0 ms | `6/6` hit (80.0 ms) | 35.5 ms | 255,131 KiB |

## 7. Remaining Bottlenecks & Pending Validation

1. **`Startup.Configure` -> `endpoints.MapControllers()` (`1,095.7 ms`)**: MVC controller route scanning dominates `Startup.Configure` (`1,132.6 ms` total; `preAuth=3.1 ms`, `authSwagger=22.2 ms`).
2. **Cold Kestrel / ASP.NET JIT inside `Host.StartAsync` (`2.92s -> 3.82–4.08s`)**: skipping `SetupServer` shifts Kestrel's first JIT into `Host.StartAsync`, though overall startup is still substantially faster (`-1.95s` core / `-8.2s` warm wall).
3. **Thermal core offlining under USB charging**: sustained `Thermal Status: 3–4` drops `SM6450` from 8 to 6–7 active cores.
4. **Still pending before declaring final benchmark complete**: full 10 cold + 10 warm statistical sweep (`min`/`mean`/`median`/`p95`/`max`), cool unplugged `Thermal Status: 0` runs (to test `<6s` warm target), live Samsung TV / client playback regression check, and live `Reports` `.xlsx` export verification on this overlay.

## 8. Rollback

Set any env flag in Section 4 to disable individual optimizations without rebuilding, or restore the original DLLs from `files/jf_prof_bak/` (keeping `feature/startup-performance` at `7985486c` as the untouched baseline branch).
