# Review 1.11 (Voxy)

Reviewed revision: `3343ae3` (1.11.3), compared against `8d5c350` (`main`). The scope covers the four commits from 1.11.0 through 1.11.3, including terrain fill, Voxy live sync, progress display, and worldmap color changes.

The following findings are targeted for 1.12.x.

## P1 – High Priority

### 1. Newly explored chunks can be overwritten during a running fill

`VoxyLiveSync.kt:470–510, 557–582, 621–669, 704–731` and `TerrainFill.kt:826–905, 908–938`

Loaded-chunk checks and visit-timestamp lookups happen before the HTTP download, wait time, and chunk reconstruction. When handing the chunk off to Voxy later, the code still trusts that initial decision. If the player loads or leaves the chunk in the meantime, the chunk event removes its BlueMap ownership from the index, yet the worker can still overwrite the real terrain state and re-populate the index with a BlueMap entry.

**For 1.12.x:** Re-check dimension, loaded state, last visit time, and index immediately before handoff. Invalidate stale decisions and coordinate real chunk events against handoff. Add a regression test with a delayed HTTP download and a chunk load/unload between planning and ingest.

### 2. Live surface sync builds from a stale second cache

`VoxyLiveSync.kt:232–265, 303–306, 684–731`, `LowresSource.kt:50–63`, and `SurfaceChunkBuilder.kt:173–202`

An SSE update loads a new PNG into `tileCache` and computes the new hash from it. However, `SurfaceChunkBuilder` reads geometry through `LowresSource`, whose own LRU and `last` entry can continue returning the old tile. As a result, old blocks get stored in the sync index with the new image's hash. For newly rendered tiles, the `rendered` filter can additionally prevent initial construction because the tile is only added to the set after the sync attempt.

**For 1.12.x:** Consistently invalidate both caches or use a shared snapshot for hashing and building. Release new tiles before `LowresSource` accesses them. Add a regression test with two PNG revisions at the same coordinate and a previously unrendered tile.

### 3. Rejected Voxy ingest is recorded as successful

`FillTargets.kt:265–306`, `VoxyLiveSync.kt:577–582, 726–731`, and `TerrainFill.kt:921–936`

`VoxyTarget.accept` ignores the boolean return value of `VoxelIngestService.rawIngest`; when the target is closed, it also returns without reporting a result. Both callers still write hash, quality, and progress as if it succeeded. The Voxy library can return `false`, for instance when ingesting is disabled or the engine is unavailable (verified against the local Voxy JAR). The database can therefore remain incomplete while the sync index claims full adoption, causing live sync to treat those positive entries as present and skip identical updates.

**For 1.12.x:** Track success for every required section (including clearing sections). Update the index only after every section is accepted, and mark partial failures for retry. Add a test with a Voxy target that rejects one section followed by a retry.

### 4. 3D rebuild can replace existing voxels with incomplete tile geometry

`TerrainFill.kt:1115–1167, 1177–1219`, `VoxyLiveSync.kt:534–581`, and `ChunkRebuilder.kt:80–89`

A chunk can overlap multiple `.prbm` tiles (for example on an offset hires grid). Failed downloads, HTTP 304 responses, and corrupted tiles are dropped from the geometry list during manual reconstruction. A single remaining tile's timestamp can be enough to trigger replacement. As soon as a chunk is built from the remaining tiles, `replaceExisting` clears existing sections even though part of the intended geometry is missing. Live sync likewise skips missing extra tiles.

**For 1.12.x:** Verify full coverage of all overlapping tiles before replacing, pair valid 304 responses with available cached data, and defer incomplete chunks for retry. Add a test with an offset grid, one current tile, and one failed adjacent tile.

## P2 – Medium Priority

### 5. Voxy receives no live events without a worldmap mod or while viewing another dimension

`MapExposerClient.kt:175–176`, `Session.kt:111–115`, and `BlueMapLiveTiles.kt:41–52`

The single SSE subscription follows `MapMods.adapter?.shownDimension()`. Without Xaero/JourneyMap this dimension is `null` even though Voxy live sync can run standalone. When the worldmap displays a different dimension than the player's current world, Voxy likewise misses events for its own dimension.

**For 1.12.x:** Drive SSE subscriptions from actual consumers and the maps they need. Test both without a worldmap mod and with a worldmap showing another dimension.

### 6. Hybrid mode leaves terrain unfilled at the 3D budget limit and can switch qualities unnecessarily

`VoxyLiveSync.kt:308–327, 461–484, 647–666` and `VoxySyncIndex.kt:61–66`

The initial surface spiral includes only tiles outside the hybrid core. Once 400,000 indexed 3D chunks are reached, the hires worker skips new chunks. Exploring farther leaves free chunks inside the new core without a surface fallback. Conversely, a lowres SSE update can fill an empty chunk inside the intended 3D core as surface even if the hires queue has already finished. In addition, `countHires3d` scans every entry under the index lock on every hires tile, making its cost grow linearly with world size.

**For 1.12.x:** Plan target quality and budget per chunk centrally, schedule capped 3D work as surface fallback, account for proximity when switching budget tiers, and maintain the hires counter incrementally. Add a test with a small synthetic budget and movement past its initial range.

### 7. Live sync stops permanently after an HTTP or decode error

`VoxyLiveSync.kt:117–120, 232–301, 340–427`

A failure while fetching or decoding a single tile terminates the worker. The `catch` block sets `job.error`, but `job.stopped` stays `false`. The tick keeps treating the job as active and never spawns a replacement. New SSE events can queue up until the mode is toggled off or the session/dimension changes.

**For 1.12.x:** Retry transient tile errors with bounded backoff, explicitly mark exited workers as inactive, and release resources in `finally`. Add a test with HTTP 503 or an invalid PNG followed by HTTP 200.

### 8. Missing modification timestamp is replaced by current wall-clock time on SSE

`VoxySyncIndex.kt:279–285`, `VoxyLiveSync.kt:253, 282`, and `BlueMap.kt:205–214, 266–275, 669–677`

When `Last-Modified` is missing or invalid, `shouldApplyTile` uses `nowMs` as the modification time on the SSE path. A delayed event or stale HTTP cache response can therefore appear newer than the player's last visit. Moreover, HTTP fetches in the Voxy live worker do not request explicit cache revalidation for these events. This weakens the protection rule for real voxels even outside the two-minute grace period.

**For 1.12.x:** Require trustworthy modification evidence before replacing player voxels, bind SSE revisions to the actual payload, and explicitly revalidate the cache. Add a test with an old payload lacking `Last-Modified` requested via SSE after the visit grace expires.

### 9. 3D hash depends on whichever tile triggered the update

`VoxyLiveSync.kt:534–565, 581` and `TerrainFill.kt:1191–1193, 1215–1218`

When building from multiple hires tiles, the live worker stores only the primary tile's hash, whereas manual fill stores the hash of the tile under the chunk center. The same chunk result can thus receive different hashes depending on which tile triggered the update. Changes in an adjacent tile may be missed when compared against an unchanged primary tile hash, and identical content may trigger unnecessary rebuilds.

**For 1.12.x:** Compute a unified chunk hash across all overlapping tiles or from the final chunk geometry. Add a test with two overlapping tiles whose SSE events arrive in alternating order.

### 10. Already-synced chunks are never rechecked without SSE

`VoxyLiveSync.kt:378–416, 496–506, 655–665` and `VoxySyncIndex.kt:243–247`

The spiral is rebuilt after completion only on movement or radius change, and even then already-indexed chunks of the same quality receive `checkContentHash = false` and `isLiveSse = false`. If an SSE event is missed during a disconnect or on a BlueMap server without SSE, Voxy retains that stale revision indefinitely. Restarting the worker with unchanged target quality does not recover it either.

**For 1.12.x:** Add budgeted periodic revalidation of already-synced tiles and a follow-up check after SSE reconnect. Add a test modifying a tile while SSE is disconnected, then reconnecting or advancing past the revalidation interval.

### 11. Full BlueMap has inconsistent silent fallbacks when coarse data is missing

`TerrainFill.kt:583–605, 987–1004` and `VoxyLiveSync.kt:220–225, 740–803`

Manual surface fill with radius `0` returns an empty set for a map layout with only one LOD. Live sync silently falls back to a 5,000-block radius in the same situation. The user selected "Full BlueMap" yet gets either nothing at all or a locally capped fill. The 4,096-tile cutoff in `CoarseScan` is also not surfaced to the user.

**For 1.12.x:** Use a single shared resolution helper or clearly communicated bounded fallback when map bounds cannot be determined. Add tests for single-LOD layouts, capped coarse scans, and radius `0`.

## Validation

- `git diff --check 8d5c350...3343ae3` passed.
- `gradlew.bat :26.2:build :26.3:build --stacktrace --console=plain` passed (including Kotlin compilation, ktlint, and JUnit).
- 212 JUnit tests per Minecraft version: 206 passed, 6 skipped, 0 errors, 0 failures.
- Findings are based on code paths and locally resolved dependencies. The described live-sync, concurrency, and mod-integration scenarios were not reproduced in a running Minecraft client. Existing tests cover hashes, sync policy, index persistence, HTTP timestamps, and progress calculation, but do not yet cover those integration cases.
