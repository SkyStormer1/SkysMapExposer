# Upstream Analysis & Integration Plan for Sky's Map Exposer v1.12.1

Created: 2026-12-19  
Local state (fork): `SkyExit/SkysMapExposer`, branch `v1.12-livesync`, commit `f7d1835` (`mod_version=1.12.0`)  
Original repository (upstream): `https://github.com/SkyStormer1/SkysMapExposer`

---

## 1. Starting Point & Branch Overview

Both repositories diverged in parallel after the common merge point (`1cc94e4` / `8d5c350`, v1.10.3):

| Branch / State | Commit | Scope | Contents |
|---|---|---|---|
| **Fork `v1.12-livesync`** | `f7d1835` | 8 commits since `8d5c350` | v1.11.0–v1.11.3 (`Surface`/`Hybrid`/`3D` terrain fill, `VoxyLiveSync`, `ProgressBossBar`, JourneyMap 1.0× shading, Oklab `ColorCalibration`, extended `BlockPalette`, gzip & LRU instead of `hires/` disk cache), v1.12.0 (`WorldMapLiveSync` for Xaero & JourneyMap), `review-1.11.md` (11 findings). |
| **Upstream `origin/main`** | `21372cc` (`v1.11.0-beta.1`) | 50 commits since `3ab149d` | Cloth Config settings screen, Sky's Map Sync hooks, background biome guessing (`BiomeGrids`), pipelined far-terrain fill & faster downloads, merge of SkyExit PR #5 (`1cc94e4`). |
| **Upstream `origin/merge-live-sync`** | `ee66d02` (PR #7) | +4 audit commits on `fd34d8f` | No-blink live tile updates, SSE rate limiting (10s/tile, max 8/s), `DetailedBlueMap` `FailurePause` backoff (30s–5m), strict water detection, Find-it subdomain filter, update-check MC version check. |
| **Upstream `origin/clean-ups`** | `ac88a39` (incl. `origin/leftovers`) | +111 commits on `ee66d02` | Feature-based package layout (`backups/`, `biomes/`, `bluemap/`, `download/`, `gui/`, `overlay/`, `pins/`, `sharing/`, `terrain/`, `tiles/`, `waypoints/`, `xaero/`, `journeymap/`), edge relighting (`TileFile` v3, no 500-block seams), deferred closing of replaced textures (0.5s), player list without blur freeze, singleplayer folder per world (`singleplayer/worlds/<world>`), Xaero/JourneyMap parity, DH soft-cache fix, removal of obsolete Map Sync 0.6 hook (Map Sync 0.7), >100 review fixes, strict contract tests (`TranslationKeysTest`, `CommandsDocTest`, `SettingsScreenNamesTest`, `ktlint`). |
| **Upstream `origin/mc26.4`** | `54faa3b` | 2 commits (branched before `clean-ups`) | Minecraft 26.4 port (Gradle 9.9, Loom 1.19, Cloth Config/Mod Menu/DH/Litematica for 26.4). |

### Architecture Decision for v1.12.1

**Base:** `upstream/clean-ups` (`ac88a39`) is adopted as the structural base because it:
1. is a superset of `origin/main`, `origin/merge-live-sync`, and `origin/leftovers`,
2. organizes the entire codebase into maintainable feature packages and fixes over 100 review bugs,
3. enforces strict quality and consistency tests (`TranslationKeysTest`, `CommandsDocTest`, `SettingsScreenNamesTest`, `ktlint`).

All unique features from this fork (v1.11.0–v1.12.0) are ported onto that base as **best-of-both hybrids**, directly resolving all **11 findings from [review-1.11.md](review-1.11.md)**.  
`origin/mc26.4` was intentionally **deferred** from v1.12.1 because it branched before `clean-ups` and requires a major build toolchain upgrade (Gradle 9.9 / Loom 1.19).

---

## 2. Feature-by-Feature Evaluation

| # | Feature / Area | Priority | Stronger Implementation | Decision for v1.12.1 |
|---|---|---|---|---|
| 1 | **Settings UI (Cloth Config vs. custom `ConfigScreen`)** | Must | **Hybrid** (upstream base) | Upstream Cloth Config (6 tabs, search box, per-option reset, validation, responsive layout, formerly hidden options now visible) + fork options on the Experimental tab (`Fill source`, `Full BlueMap`, `Voxy live sync`, `Worldmap live sync`, `Live sync radius`, live status lines). *Note: new required dependency `cloth-config` in `fabric.mod.json`.* |
| 2 | **Far Terrain Fill (`TerrainFill`, `FillTargets`, `ChunkRebuilder`)** | Must | **Hybrid** | Upstream pipelining (3 parallel downloads, parallel builder threads, `SharedTiles` retry, off-thread `FillTarget.prepare`, DH soft-cache fix, Bobby level check, `DownloadCheck.roomOnDrive`, `FillTarget.finished()`) + fork modes (`Hybrid 3D + Horizon`, `Surface (fast)`, `3D models (heavy)`, `Full BlueMap`), gzip + in-memory LRU instead of unbounded `hires/` disk cache, 2-minute grace priority, immediate quality upgrade/downgrade with section clearing, deep-cave filter & log axes, bossbar transfer progress, clean cancel/shutdown. |
| 3 | **Voxy Live Sync & Worldmap Live Sync** | Must | **Fork + hybrid integration** | Unique core feature of this fork (`VoxyLiveSync`, `VoxySyncIndex`, `SurfaceChunkBuilder`, `WorldMapLivePatch`, `XaeroLiveSync`, `JourneyMapLiveSync`). Now fed via upstream's single-decode callback `TileStore.lowresArrived` (no duplicate PNG decoding) + fixes for all 11 P1/P2 findings from `review-1.11.md`. |
| 4 | **Progress Display (`ProgressBossBar` + hotbar)** | Should | **Hybrid** | Fork vanilla bossbar with dynamic transfer estimation (`Tile XX/XX, XX GB / XX GB, XX%`) for explicit updates (terrain fill, downloads, manual prepare & refresh all) + upstream configurable hotbar progress (`progressBar`) and dedicated `MapRefresh` job. |
| 5 | **BlueMap Overlay, `TileStore`, Edge Relighting & Live SSE** | Must | **Hybrid** | Upstream edge relighting (`TilePixels.Rim`/`Edges` — no more 500-block seams), no-blink texture swaps (0.5s deferred close), SSE rate limiting (10s/tile, max 8/s), missed-event catch-up, per-tile locks, single decode, untrusted-server caps + fork JourneyMap 1.0× shading (`TileFile` v4 with `shading` byte), `modifiedAtMs`/`serverClockOffsetMs`, `Accept-Encoding: gzip` with strict byte limit, `noCache` header for SSE revalidation, byte counter for `MapPrep`. |
| 6 | **Colors, Shading & Block Matching** | Must | **Hybrid** | Upstream performance (incremental Xaero palette without 17–25ms start stall, parallel biome voting for 2× faster downloads, off-thread JourneyMap open-region edits) + fork quality (JourneyMap `1.0×` + north/west slope shading, Oklab `ColorCalibration`, extended `BlockPalette` incl. Pale Oak, biome-aware water depth). |
| 7 | **Detailed Downloads (`DetailedBlueMap`, `HiresSurface`)** | Must | **Hybrid** | Upstream `FailurePause` (30s–5m backoff instead of permanent fallback), strict water detection (`FloorColumns.hiresOf` — modded water wheels stay land), `ThreadLocal` buffer reuse + fork hires biome tints (`tint`/`tintKind`), `BiomePicker` integration, and balanced brightness/AO. |
| 8 | **Background Biome Guessing ("Biomes where you have never been")** | Must | **Upstream** | Previously missing in the fork. Enables biome highlight and cursor biome readout (`(guessed)`) incl. far coarse tint over unexplored BlueMap terrain, stored in `biome-guesses` without polluting map files or backups. |
| 9 | **Sky's Map Sync 0.7 Integration** | Should | **Upstream** | Clean Fabric object-share integration (BlueMap dimensions + Map Sync friends on map/list/lock-on; obsolete 0.6 map hook removed). |
| 10 | **Player Heads, Pins, Waypoints & Rainbow Go-To** | Must | **Upstream** | Real player positions nearby (replaces radar, no double drawing), smooth gliding at range, real skins before Steve, JM rainbow Go-To, cross-dimension waypoint saving, player list without blur freeze. |
| 11 | **Auto-Setup ("Find it") & Update Checker** | Must | **Upstream** | Asks before scanning, host subdomain filter, player-list verification (warns on foreign shared-hosting ports), toggleable update check verifying MC-version jar assets. |
| 12 | **Xaero/JourneyMap Parity & Disk-Space Checks** | Must | **Upstream** | Consistent menus, job completion messages, `[Undo]`, `Clear past border` without BlueMap on JourneyMap, isolated error handling, `DownloadCheck.roomOnDrive` for downloads, terrain files, and far-terrain fill. |
| 13 | **Singleplayer Folder per World** | Must | **Upstream** | `skysmapexposer/singleplayer/worlds/<world>` prevents collisions between separate singleplayer worlds. |
| 14 | **Code Architecture, Safety & Contract Tests** | Must | **Upstream** | Feature packages, untrusted-server caps, `TranslationKeysTest`, `CommandsDocTest`, `SettingsScreenNamesTest`, `ktlint`, >100 review fixes. |
| 15 | **GitHub Actions CI/Release (`.github/workflows/build.yml`)** | Should | **Hybrid** | Upstream SHA-pinned actions + `--prerelease` detection + fork `workflow_dispatch` and flat `dist/*.jar` release staging. |
| 16 | **Minecraft 26.4 Branch (`origin/mc26.4`)** | Deferred | **Later** | Branched before `clean-ups`, requires Gradle 9.9 & Loom 1.19. |

---

## 3. Detailed Analysis of Key Decisions

### Required Cloth Config Dependency
Upstream replaces the custom `ConfigScreen` entirely with Cloth Config. This removes thousands of lines of hard-to-maintain UI code, shrinks the JAR, and significantly improves usability (search, per-option reset, validation, responsive layouts, all previously JSON-only options). The only trade-off is requiring players to install `cloth-config` — a clear win for both developers and future upstream PRs/merges.

### Single-Decode `TileStore` Bridge for Live Sync
In fork v1.12.0, `TileStore` passed raw PNG bytes to `VoxyLiveSync.onRawLowresTile`, where they were decoded a second time via `ImageIO.read`. With the new callback `TileStore.lowresArrived(key, tileSize, source: IntArray, modifiedAtMs)`, `VoxyLiveSync` directly receives the already-decoded `source` pixel array from upstream's single-decode pipeline, halving CPU and memory usage per live tile.

### `TileFile` v4 (Shading + Edge Relighting)
Upstream introduced `TileFile.VERSION = 3` for stored neighbor edges (`Rim`/`Edges`). This fork also needs the `shading` ID (`XAERO` vs. `JOURNEYMAP`) so JourneyMap keeps the more natural `1.0×` north/west slope shading. Bumping to `TileFile.VERSION = 4` cleanly invalidates older v2/v3 cache files as `OutOfDate` and rebuilds them without errors.

### Gzip with Strict Untrusted-Server Limits
This fork added `Accept-Encoding: gzip` for BlueMap requests (notably `.prbm` and `textures.json`). Combined with upstream's security hardening (`bodyLimit`, `JSON_LIMIT`, `MAX_TILE_BYTES`), decompression is strictly size-bounded so a malicious or broken server cannot deliver a gzip bomb.

---

## 4. Resolution of All 11 Findings from `review-1.11.md`

| Finding | Priority | Fix in v1.12.1 |
|---|---|---|
| **#1** Newly explored chunks overwritten during fill | P1 | Re-validate dimension, loaded state (`hasChunk`), current `visitSeenMs` (2-minute grace), and sync index immediately before `accept` / worldmap write in `TerrainFill`, `VoxyLiveSync`, `XaeroLiveSync`, and `JourneyMapLiveSync`. |
| **#2** Dual cache in live surface sync | P1 | `LowresSource.invalidate(tx, tz)` on fresh SSE/shared updates and immediate release of newly reported tiles before `LowresSource` reads them (no stale cache hit paired with a new hash). |
| **#3** Rejected Voxy ingest recorded as successful | P1 | `VoxyTarget.accept(...)` checks `closed` and the boolean result of every `VoxelIngestService.rawIngest(...)` call (including clearing sections) and returns `Boolean`. Index updates only on `true`. |
| **#4** 3D rebuild replaces with incomplete tiles | P1 | Before `replaceExisting = true`, verify every overlapping `.prbm` tile is present (including valid cache reuse on HTTP 304). Incomplete chunks are skipped rather than partially cleared. |
| **#5** No live events without worldmap or in another dimension | P2 | Second `BlueMapLiveTiles` subscription (`playerLiveTiles`) in `Session` for the player's dimension when no worldmap is present or it shows a different BlueMap map. |
| **#6** Hybrid limit leaves terrain empty & O(n) scan | P2 | `VoxySyncIndex` maintains `hires3dCounts` incrementally in O(1). Once the 3D chunk budget (`400k`) is hit, `VoxyLiveSync` schedules chunks in the hybrid core as surface fallback. |
| **#7** Live sync stalls after HTTP/decode error | P2 | Per-tile errors in `VoxyLiveSync.work()` are caught with bounded backoff (2s–30s); `finally` sets `job.stopped = true`. |
| **#8** Missing `Last-Modified` replaced with `nowMs` | P2 | `VoxySyncPolicy` and `WorldMapSyncPolicy` never fabricate `nowMs` over player-visited chunks (`visitSeenMs > 0L`). SSE revalidation requests send `Cache-Control: no-cache` (`noCache = true`). |
| **#9** 3D hash depends on triggering tile | P2 | `VoxySyncIndex.combineHashes24(...)` computes a deterministic hash over all overlapping `.prbm` tiles in sorted `(tx, tz)` order. |
| **#10** Already-synced chunks never rechecked without SSE | P2 | `VoxyLiveSync.onLiveEventsMissed(map)` (wired to `BlueMapLiveTiles.missed`) + budgeted periodic revalidation (`REVALIDATE_INTERVAL_MS = 15 min`) for synced tiles. |
| **#11** Inconsistent silent fallbacks for `Full BlueMap` | P2 | Unified `Full BlueMap` resolution in `TerrainFill` and `VoxyLiveSync`: on `lodCount <= 1` or capped `CoarseScan` (4,096 tiles), consistent `HYBRID_3D_RADIUS` fallback (5,000 blocks) with a clear user notice. |

---

## 5. Next Steps

1. Bring `upstream/clean-ups` (`ac88a39`) into the working tree (`HEAD` `f7d1835` remains untouched as reference for all fork sources).
2. Integrate infrastructure hybrids (`BlueMap`, `BlueMapPicture`, `TilePixels`, `TileFile` v4, `TileStore`, `VisitLog`, `ProgressBossBar`, `MapPrep`, `MapRefresh`, `RegionJob`).
3. Integrate colors, downloads & detailed 3D (`ColorCalibration`, `BlockPalette`, `BlockGuesser`, `HiresSurface`, `BiomePicker`, `DetailedBlueMap`, `XaeroPalette`, `XaeroWriter`, `JourneyMapEdits`).
4. Port `ChunkRebuilder`, `SurfaceChunkBuilder`, `FillTargets`, `VoxySyncIndex`, `TerrainFill`, `WorldMapLivePatch`, `XaeroLiveSync`, `JourneyMapLiveSync`, and `VoxyLiveSync` including all 11 `review-1.11.md` fixes.
5. Update `Config`, Cloth Config `SettingsScreen`, `Session`, `MapExposerClient`, adapters, `Commands`, `.github/workflows/build.yml`, language files (`en_us.json` / `de_de.json`), `README.md`, and `CHANGELOG.md`.
6. Add unit & regression tests (`ColorCalibrationTest`, `VoxySyncTest`, and additional suites) and build `:26.2:build` and `:26.3:build` cleanly.
