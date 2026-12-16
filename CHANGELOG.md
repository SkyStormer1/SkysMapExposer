# Changelog

One section per version, newest first, written from the commits when the version is released.

## 1.12.0

**New**
- **Worldmap live sync:** Streams BlueMap surface terrain spirally around you and applies live BlueMap SSE / `TileStore` updates directly into Xaero's World Map (multiplayer) and JourneyMap, sharing BlueMap fetches and sync radius with Voxy live sync without overwriting recently explored chunks. Controlled on the Experimental settings tab or via `/mapexposer worldmap [on|off]`.

## 1.11.3

**Fixed**
- **Terrain Fill progress & bossbar completion:** Fixed the Terrain Fill progress bar jumping to `100%` (and all tiles marked done) as soon as each BlueMap tile was first touched rather than after all pieces covering that tile finished rebuilding and delivering, and ordered surface/horizon pieces per tile to stop the 16-tile surface cache from thrashing on large fills.
- **Stuck "Stop filling" / bossbar on shutdown or slow targets:** Fixed `TerrainFill.work` failing to mark a job finished when `VoxySyncIndex.save()` threw `RejectedExecutionException` after a session closed, bounded the inter-batch `target.busy()` wait (and skipped it after the final piece), ensured `endedAt` is visible before `finished`, and made `TerrainFill.cancel()` immediately close active BlueMap HTTP requests and interrupt the worker thread.

## 1.11.2

**Progress Bossbar & Voxy Priority / Quality Sync**
- **Detailed transfer progress in bossbar:** Forced updates (Terrain Fill, BlueMap downloads, and manual Prepare/Refresh) now show live tile and data transfer progress (`Tile XX/XX, XX GB / XX GB, XX%`), calibrated continuously from fetched tile sizes.
- **Self-generated voxel priority vs BlueMap age:** Active and recently visited chunks (plus a 2-minute render-flush grace window) keep player-generated voxels protected from older BlueMap tiles, while genuinely newer BlueMap tiles can replace stale voxels even if their quality is lower.
- **Immediate quality upgrade & downgrade:** Switching Voxy fill quality up (`Surface` → `Hybrid`/`3D`) or down (`3D` → `Surface`, or outside the 5,000-block Hybrid core) now immediately upgrades or downgrades all BlueMap-synced chunks with full vertical section clearing so no mixed-quality seams remain.

## 1.11.1

**Voxy Quality & Storage Balance**
- **Hybrid 3D + Horizon mode (new default, VSS-like):** Streams and fills full 3D `.prbm` geometry (real trees, walls, builds, logs/axes, deep cave filtering + surface shell) up to a 5,000-block radius / 400k-chunk budget (~4–6 GB Voxy RocksDB on large worlds) and fills any farther terrain with a cleaner Surface horizon (leaf canopies capped cleanly over grass instead of solid leaf towers).
- **Automatic Surface → 3D upgrade:** Travelling toward areas previously filled at Surface quality automatically upgrades them to full 3D in `VoxyLiveSync` or `TerrainFill`, and live BlueMap SSE events now also push live 3D `.prbm` updates.
- **Full BlueMap option:** Added `Full BlueMap` (`0` blocks / `/mapexposer voxy radius full`) to both **Voxy live sync** and **Fill from BlueMap**, plus distributed `.prbm` sampling and gzip detection in size estimates.
- **Progress bossbar:** Forced updates started from Settings or commands (**Fill from BlueMap**, **Prepare now**, and map downloads) now show live progress in a native top-of-screen Vanilla bossbar.

## 1.11.0

**Voxy & Far Terrain**
- **Surface-first far terrain fill (`Surface (fast)`):** Fills Voxy, Bobby and Distant Horizons using BlueMap's 1:1 lowres tiles as a compact surface shell with cliff skirts and water beds instead of downloading tens of gigabytes of 3D `.prbm` meshes (~100–160 MB download and ~1–2.5 GB Voxy RocksDB for a 10,000-block diameter world). Added a **Full map** radius option and a **Fill source** switch (`Surface (fast)` / `3D models (heavy)`).
- **Voxy live sync (client-only):** Streams BlueMap surface terrain spirally around you into Voxy in the background and incrementally updates changed chunks from BlueMap's live SSE tile notifications (debounced and chunk-diffed, never overwriting loaded or explored chunks, with clean shutdown on disconnect). Controlled on the Experimental tab or via `/mapexposer voxy [on|off|radius <blocks>]`.
- **3D download & disk cleanup:** BlueMap 3D `.prbm` and `textures.json` requests now advertise `Accept-Encoding: gzip`, `CoarseScan` skips unrendered void when estimating/filling 3D areas, `ChunkRebuilder` uses a surface shell, and the unbounded `hires/` disk cache was replaced with a small in-memory LRU (existing `hires/` folders are cleaned up automatically).

**Colors on Xaero & JourneyMap**
- **JourneyMap shading:** JourneyMap overlays and imports now use JourneyMap's own `1.0×` base brightness and north/west slope shading instead of Xaero's `+17%` `xaeroLight()`, fixing washed-out colours on JourneyMap.
- **Overlap colour calibration & richer palette:** Downloads into Xaero and JourneyMap learn a bounded Oklab colour alignment from already-explored flat terrain overlap pixels. Expanded `BlockPalette` with missing natural blocks (birch/dark oak/acacia/mangrove/azalea/pale oak leaves & logs, tuff, calcite, dirt path, farmland, packed mud, planks, terracotta tones), made water depth biome-aware, and wired hires biome tints through `DetailedBlueMap`.

## 1.10.3

**New**
- Map Exposer checks GitHub for a newer stable release when Minecraft starts and shows a clickable link in chat when an update is available.

## 1.10.2

**New**
- On joining an unconfigured server, Map Exposer checks the server address for BlueMap. The chat offer shows the host and port. **Connect** links the Overworld, Nether and End maps that BlueMap publishes. **Don't link** dismisses the offer for that server.

**Fixed**
- `/mapexposer setup` opens the settings after chat finishes closing.
- Xaero and JourneyMap mirror player positions from BlueMap on both maps, including nearby sneaking players. Player heads use BlueMap's image when available.
- JourneyMap's minimap keeps showing players in your dimension while the full-screen map shows a different dimension, and follows the separate minimap head size.
- Player heads are cleared when BlueMap stops publishing the player list or the last update expires.

## 1.10.1

**Fixed**
- BlueMap live event streams recover when `settings.json` fails transiently, ignore oversized keepalive comment lines without dropping the next tile update, and invalidate cached 3D sea-floor tiles on `lod 0` events.
- Detailed downloads only stop requesting 3D tiles after consecutive misses when no 3D tiles have been used yet, avoiding false stops across unrendered or ocean gaps.
- Xaero downloads outside ceiling dimensions skip scanning the map view, preventing spurious Nether-inside log messages in the Overworld.
- JourneyMap merges preserve BlueMap pixel ownership flags on already-matching tiles, and `TileStore` visible-refresh bounds expire cleanly after the refresh cooldown.

## 1.10.0

**New**
- BlueMap terrain on Xaero's maps and JourneyMap refreshes when BlueMap renders new tiles, including on Folia. Live updates use BlueMap 5.23 or newer with tile notifications enabled. Scheduled checks still run when notifications are unavailable.
- **Prefer BlueMap terrain** shows BlueMap over recently explored areas too, on both maps. Off by default.
- **Download quality** for permanent downloads into Xaero and JourneyMap. **Standard** uses the flat tiles. **Detailed** also reads 3D tiles for surface colours, lighting and water depth where available, using more bandwidth and time. Areas with missing or unreadable 3D tiles use Standard.
- `/mapexposer refresh all` refreshes the whole BlueMap overlay for the server in the background with the map preparation limits. `/mapexposer refresh cancel` stops it.
- Undo and redo for every change to your map, on both maps: `/mapexposer undo` and `/mapexposer redo`, with an **[Undo]** button after each download, clear, restore and shared map.
- A cap for each server's tile cache on disk (`tileCacheMb` in the settings file, 2048 MB by default, 0 for none); past it, the tiles changed longest ago go when you join.
- JourneyMap downloads and clears show how they are going on the action bar when the map is closed, as Xaero's do.
- `/mapexposer` says which optional hooks did not apply, the same way on both maps.
- Every line the mod shows (settings, map bar, chat lines and buttons, command answers, menus, errors) is in `assets/skysmapexposer/lang/en_us.json`, so the mod can be translated; English reads as before. A translation may word any line as it likes, and the map bar, settings tabs and menu editor follow a change of language without a restart.
- Pings and shared waypoints get **[Temp waypoint]** and **[Go to]** buttons in chat: a temporary waypoint on the spot, in that dimension's waypoints wherever you are, or the map opened there, as the player list's Go to does. On both maps.
- Pings only go to players who trust you back: trusting someone sends them a short note saying so (untrusting, one taking it back), so a player without the mod never gets a ping, only that one note if you trust them. Players on an earlier 1.10.0 or older get no pings until they update.

**Smoother**
- JourneyMap downloads, shared maps and clears write their region files off the game thread (20 to 50 ms a region before).
- JourneyMap's terrain and biome pictures go up a few a tick within a time limit, as Xaero's do each frame.
- Whole-map copies, restores, undo and redo copy their files off the game thread on both maps, so a big map never freezes the game.
- Xaero's map puts terrain up within a time limit each frame (4 ms on the world map, 1 ms on the minimap) rather than a count that fell to one below 40 fps.
- The busy check that pauses map preparing reads Minecraft's own frame time, so a game held to a low frame rate, or slowed while you are away, no longer counts as busy; it now works on JourneyMap too.
- Fewer lists and lines made every frame (map bar biomes, map pins, status lines).

**Fixed**
- **Refresh** and `/mapexposer refresh` download the tiles in view at the current zoom, including when zoomed far out.
- JourneyMap redraws terrain when a BlueMap picture changes, even when it covers the same area as before.
- Zoomed out, land BlueMap draws during your visit now shows without rejoining.
- JourneyMap no longer leaves a thin strip without terrain at the left or top edge of the screen.
- A BlueMap server that stalls part way through a reply no longer holds one of the six request places until you leave.
- Leaving a world while tiles load no longer logs each as failed, or deletes a saved tile read at that moment.
- Undo and redo go on past a change whose copy was deleted.
- JourneyMap keeps a download's copies when every region was new, so undo can remove them.
- Shared positions and Copy coordinates never carry a made-up height.
- A whole-map copy and a download, clear or restore wait for each other, so a copy is always of one moment.
- While a restore or a whole-map copy holds Xaero's map, starting a download, `/mapexposer` and `download cancel` say so, rather than that a download is running or was stopped.
- A sea floor download cancelled on purpose (`reload`, saving the settings, leaving) is no longer logged as failed.

**Safer to update**
- If an update to Xaero's World Map renames something Map Exposer reaches into, the game still starts and only that feature goes.
- Asks for Fabric Loader 0.18.4 (26.2) or 0.19.3 (26.3) and any Fabric Language Kotlin on Kotlin 2.4, what the mod really needs, instead of the newest.

**README**
- Real screenshots of 1.10.0: Xaero's map with the bar and picked biomes, the whole world in its border, BlueMap filling in an old map, JourneyMap, the right-click menus with what the mod adds marked, the menu editor, the settings tabs, the player list, a locked-on player and a ping.
- The settings table goes tab by tab and has every setting; new sections on the right-click menu and on translating; undo and redo in what the mod does; the Fabric Loader versions the jars really ask for.

**For developers**
- GitHub Actions builds both versions and runs the tests on every push; ktlint checks the code.
- The README's Commands table is checked by a test against the code.
- Translation keys are named for what each line says; tests keep English out of the code, key names tidy, and decisions from reading a translated line back.
- Copy commands (BackupCommands), the settings screen's address helpers (ServerFields) and JourneyMap's terrain pictures (TerrainPicture) in files of their own.
