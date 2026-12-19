# Upstream-Analyse & Integrationsplan für Sky's Map Exposer v1.12.1

Erstellt am: 2026-12-19  
Lokaler Stand (Fork): `SkyExit/SkysMapExposer`, Branch `v1.12-livesync`, Commit `f7d1835` (`mod_version=1.12.0`)  
Originalrepo (Upstream): `https://github.com/SkyStormer1/SkysMapExposer`

---

## 1. Ausgangslage & Branch-Übersicht

Beide Repositories haben sich nach dem gemeinsamen Merge-Punkt (`1cc94e4` / `8d5c350`, v1.10.3) parallel weiterentwickelt:

| Branch / Stand | Commit | Umfang | Inhalt |
|---|---|---|---|
| **Fork `v1.12-livesync`** | `f7d1835` | 8 Commits seit `8d5c350` | v1.11.0–v1.11.3 (`Surface`/`Hybrid`/`3D` Terrain Fill, `VoxyLiveSync`, `ProgressBossBar`, JourneyMap 1.0× Shading, Oklab `ColorCalibration`, erweiterte `BlockPalette`, Gzip & LRU statt `hires/`-Cache), v1.12.0 (`WorldMapLiveSync` für Xaero & JourneyMap), `review-1.11.md` (11 Befunde). |
| **Upstream `origin/main`** | `21372cc` (`v1.11.0-beta.1`) | 50 Commits seit `3ab149d` | Cloth Config Settings Screen, Sky's Map Sync Hooks, Hintergrund-Biomschätzung (`BiomeGrids`), pipelined Far-Terrain-Fill & schnellere Downloads, Merge von SkyExit PR #5 (`1cc94e4`). |
| **Upstream `origin/merge-live-sync`** | `ee66d02` (PR #7) | +4 Audit-Commits auf `fd34d8f` | No-blink Live-Tile-Updates, SSE Rate-Limiting (10s/Tile, max 8/s), `DetailedBlueMap` `FailurePause` Backoff (30s–5m), strikte Wasser-Erkennung, Find-it Subdomain-Filter, Update-Check MC-Versionsprüfung. |
| **Upstream `origin/clean-ups`** | `ac88a39` (inkl. `origin/leftovers`) | +111 Commits auf `ee66d02` | Feature-basierte Paketstruktur (`backups/`, `biomes/`, `bluemap/`, `download/`, `gui/`, `overlay/`, `pins/`, `sharing/`, `terrain/`, `tiles/`, `waypoints/`, `xaero/`, `journeymap/`), Kanten-Relighting (`TileFile` v3, keine 500-Block-Nähte), verzögertes Schließen ersetzter Texturen (0.5s), Player-List ohne Blur-Freeze, Singleplayer-Ordner pro Welt (`singleplayer/worlds/<world>`), Xaero/JourneyMap-Parität, DH-Soft-Cache-Fix, Entfernung des obsoleten Map-Sync-0.6-Hooks (Map Sync 0.7), >100 Review-Fixes, strenge Vertragstests (`TranslationKeysTest`, `CommandsDocTest`, `SettingsScreenNamesTest`, `ktlint`). |
| **Upstream `origin/mc26.4`** | `54faa3b` | 2 Commits (vor `clean-ups`) | Minecraft 26.4 Port (Gradle 9.9, Loom 1.19, Cloth Config/Mod Menu/DH/Litematica für 26.4). |

### Architekturentscheidung für v1.12.1

**Basis:** `upstream/clean-ups` (`ac88a39`) wird als strukturelle Basis übernommen, da es:
1. ein Superset von `origin/main`, `origin/merge-live-sync` und `origin/leftovers` darstellt,
2. die gesamte Codebasis in wartbare Feature-Pakete ordnet und über 100 Review-Bugs behebt,
3. harte Qualitäts- und Konsistenztests erzwingt (`TranslationKeysTest`, `CommandsDocTest`, `SettingsScreenNamesTest`, `ktlint`).

Auf dieser Basis werden sämtliche einzigartigen Features unseres Forks (v1.11.0–v1.12.0) als **Best-of-Both-Hybride** portiert und dabei alle **11 Befunde aus [review-1.11.md](file:///c:/Users/laurin/Desktop/CodingStuff/Minecraft/SkysMapExposer/review-1.11.md)** direkt behoben.  
`origin/mc26.4` wird bewusst **nicht** in v1.12.1 gemischt, da es vor `clean-ups` abgezweigt ist und ein größeres Build-Toolchain-Upgrade (Gradle 9.9 / Loom 1.19) erfordert — das ist ein sauberer eigener Schritt für **v1.13**.

---

## 2. Feature-für-Feature-Bewertung

| # | Feature / Bereich | Priorität | Bessere Implementierung | Entscheidung für v1.12.1 |
|---|---|---|---|---|
| 1 | **Einstellungs-UI (Cloth Config vs. eigene `ConfigScreen`)** | Muss | **Hybrid** (Upstream-Basis) | Upstream Cloth Config (6 Tabs, Suchfeld, Reset pro Option, Validierung, responsive, ehemals versteckte Einstellungen jetzt sichtbar) + Fork-Einstellungen im Experimental-Tab (`Fill source`, `Full BlueMap`, `Voxy live sync`, `Worldmap live sync`, `Live sync radius`, Live-Statuszeilen). *Hinweis: Neue Pflichtabhängigkeit `cloth-config` in `fabric.mod.json`.* |
| 2 | **Far Terrain Fill (`TerrainFill`, `FillTargets`, `ChunkRebuilder`)** | Muss | **Hybrid** | Upstream-Pipelining (3 parallele Downloads, parallele Builder-Threads, `SharedTiles`-Retry, `FillTarget.prepare` off-thread, DH-Soft-Cache-Fix, Bobby-Level-Check, `DownloadCheck.roomOnDrive`, `FillTarget.finished()`) + Fork-Modi (`Hybrid 3D + Horizon`, `Surface (fast)`, `3D models (heavy)`, `Full BlueMap`), Gzip + In-Memory-LRU statt unbegrenztem `hires/`-Disk-Cache, 2-Min-Grace-Priorität, sofortiges Qualitäts-Upgrade/-Downgrade mit Section-Clearing, Deep-Cave-Filter & Log-Achsen, Bossbar-Transferfortschritt, sauberes Cancel/Shutdown. |
| 3 | **Voxy Live Sync & Worldmap Live Sync** | Muss | **Fork + Hybrid-Integration** | Einzigartiges Kernfeature des Forks (`VoxyLiveSync`, `VoxySyncIndex`, `SurfaceChunkBuilder`, `WorldMapLivePatch`, `XaeroLiveSync`, `JourneyMapLiveSync`). Jetzt gespeist über Upstreams Single-Decode-Callback `TileStore.lowresArrived` (kein doppeltes PNG-Dekodieren) + Behebung aller 11 P1/P2-Befunde aus `review-1.11.md`. |
| 4 | **Fortschrittsanzeige (`ProgressBossBar` + Hotbar)** | Sollte | **Hybrid** | Fork-Vanilla-Bossbar mit dynamischer Transfer-Schätzung (`Tile XX/XX, XX GB / XX GB, XX%`) für erzwungene Updates (Terrain Fill, Downloads, manuelles Prepare & Refresh All) + Upstreams konfigurierbarer Hotbar-Fortschritt (`progressBar`) und eigener `MapRefresh`-Job. |
| 5 | **BlueMap Overlay, `TileStore`, Kanten-Relighting & Live-SSE** | Muss | **Hybrid** | Upstream-Kanten-Relighting (`TilePixels.Rim`/`Edges` — keine 500-Block-Nähte mehr), No-Blink-Texturwechsel (0.5s verzögertes Schließen), SSE-Rate-Limit (10s/Tile, max 8/s), Missed-Event-Catch-up, Per-Tile-Locks, Single-Decode, Untrusted-Server-Limits + Fork-JourneyMap-1.0×-Shading (`TileFile` v4 mit `shading`-Byte), `modifiedAtMs`/`serverClockOffsetMs`, `Accept-Encoding: gzip` mit striktem Byte-Limit, `noCache`-Header für SSE-Revalidierung, Byte-Zähler für `MapPrep`. |
| 6 | **Farben, Shading & Block-Matching** | Muss | **Hybrid** | Upstream-Performance (inkrementelle Xaero-Palette ohne 17–25ms-Start-Stall, paralleles Biom-Voting für 2× schnellere Downloads, off-thread JourneyMap-Open-Region-Edits) + Fork-Qualität (JourneyMap `1.0×` + Nord/West-Slope-Shading, Oklab-`ColorCalibration`, erweiterte `BlockPalette` inkl. Pale Oak, biomabhängige Wassertiefe). |
| 7 | **Detailed Downloads (`DetailedBlueMap`, `HiresSurface`)** | Muss | **Hybrid** | Upstream-`FailurePause` (30s–5m Backoff statt dauerhaftem Fallback), strikte Wasser-Erkennung (`FloorColumns.hiresOf` — gemoddete Water Wheels sind Land), `ThreadLocal`-Buffer-Wiederverwendung + Fork-Hires-Biomtints (`tint`/`tintKind`), `BiomePicker`-Anbindung und ausgewogenere Helligkeit/AO. |
| 8 | **Hintergrund-Biomschätzung („Biomes where you have never been“)** | Muss | **Upstream** | Komplett fehlend im Fork. Ermöglicht Biom-Highlight und Mauszeiger-Biom (`(guessed)`) inkl. Far-Coarse-Tint über unerforschter BlueMap, gespeichert in `biome-guesses` ohne Verunreinigung von Map-Dateien/Backups. |
| 9 | **Sky's Map Sync 0.7 Integration** | Sollte | **Upstream** | Saubere Fabric-Object-Share-Integration (BlueMap-Dimensionen + Map-Sync-Freunde auf Karte/Liste/Lock-on; obsoleter 0.6-Map-Hook entfernt). |
| 10 | **Spielerköpfe, Pins, Waypoints & Rainbow Go-To** | Muss | **Upstream** | Echte Spielposition in der Nähe (ersetzt Radar, kein Doppel-Zeichnen), sanftes Gleiten in der Ferne, echte Skins vor Steve, JM-Rainbow-Go-To, dimensionenübergreifendes Waypoint-Speichern, Player-List ohne Blur-Freeze. |
| 11 | **Auto-Setup („Find it“) & Update-Checker** | Muss | **Upstream** | Fragt vor dem Scannen, Host-Subdomain-Filter, Spielerlisten-Verifikation (Warnung bei fremdem Shared-Hosting-Port), abschaltbarer Update-Check mit MC-Versions-Asset-Prüfung. |
| 12 | **Xaero/JourneyMap-Parität & Speicherplatz-Checks** | Muss | **Upstream** | Einheitliche Menüs, Job-Abschlussmeldungen, `[Undo]`, `Clear past border` ohne BlueMap auf JourneyMap, getrennte Fehlerbehandlung, `DownloadCheck.roomOnDrive` für Downloads, Terrain-Dateien und Far Terrain Fill. |
| 13 | **Singleplayer-Ordner pro Welt** | Muss | **Upstream** | `skysmapexposer/singleplayer/worlds/<world>` verhindert Kollisionen zwischen verschiedenen Singleplayer-Welten. |
| 14 | **Code-Architektur, Sicherheit & Vertragstests** | Muss | **Upstream** | Feature-Pakete, Untrusted-Server-Caps, `TranslationKeysTest`, `CommandsDocTest`, `SettingsScreenNamesTest`, `ktlint`, >100 Review-Fixes. |
| 15 | **GitHub Actions CI/Release (`.github/workflows/build.yml`)** | Sollte | **Hybrid** | Upstream SHA-gepinnte Actions + `--prerelease`-Erkennung + Fork `workflow_dispatch` und flaches `dist/*.jar`-Release-Staging. |
| 16 | **Minecraft 26.4 Branch (`origin/mc26.4`)** | Zurückgestellt | **Später (v1.13)** | Vor `clean-ups` abgezweigt, erfordert Gradle 9.9 & Loom 1.19. |

---

## 3. Detailanalyse ausgewählter Entscheidungen

### Cloth Config Pflichtabhängigkeit
Upstream ersetzt die eigene `ConfigScreen` komplett durch Cloth Config. Dadurch verschwinden tausende Zeilen schwer zu wartender UI-Code, die JAR wird kleiner und die Benutzerfreundlichkeit (Suche, per-Option-Reset, Validierung, responsive Layouts, alle bisher JSON-only-Einstellungen) steigt erheblich. Der einzige Trade-off ist, dass Spieler künftig `cloth-config` installiert haben müssen — für beide Entwickler (und im Hinblick auf spätere Upstream-PRs/Merges) ist das der deutlich bessere Weg.

### Single-Decode TileStore-Brücke für Live Sync
Im Fork v1.12.0 hat `TileStore` das rohe PNG an `VoxyLiveSync.onRawLowresTile` übergeben, wo es erneut per `ImageIO.read` dekodiert wurde. Durch den neuen Callback `TileStore.lowresArrived(key, tileSize, source: IntArray, modifiedAtMs)` erhält `VoxyLiveSync` direkt das bereits dekodierte `source`-Pixelarray aus Upstreams Single-Decode-Pipeline — halber CPU- und Speicherverbrauch pro Live-Tile.

### TileFile v4 (Shading + Kanten-Relighting)
Upstream führte `TileFile.VERSION = 3` für die gespeicherten Nachbar-Kanten (`Rim`/`Edges`) ein. Unser Fork braucht zusätzlich die `shading`-ID (`XAERO` vs. `JOURNEYMAP`), damit JourneyMap das natürlichere `1.0×`-Shading mit Nord/West-Slope behält. Durch `TileFile.VERSION = 4` werden ältere v2/v3-Cache-Dateien sauber als `OutOfDate` erkannt und ohne Fehler neu gebaut.

### Gzip mit strikter Untrusted-Grenze
Unser Fork fügte `Accept-Encoding: gzip` für BlueMap-Requests (insbesondere `.prbm` und `textures.json`) hinzu. Kombiniert mit Upstreams Security-Härtung (`bodyLimit`, `JSON_LIMIT`, `MAX_TILE_BYTES`) wird die Dekompression strikt größenbegrenzt, sodass auch ein feindlicher oder defekter Server keine Gzip-Bombe einschleusen kann.

---

## 4. Behebung aller 11 Befunde aus `review-1.11.md`

| Befund | Priorität | Lösung in v1.12.1 |
|---|---|---|
| **#1** Neu erkundete Chunks während Fill überschrieben | P1 | Unmittelbar vor `accept` / Worldmap-Write Re-Validierung von Dimension, Ladezustand (`hasChunk`), aktuellem `visitSeenMs` (2-Min-Grace) und Sync-Index in `TerrainFill`, `VoxyLiveSync`, `XaeroLiveSync` und `JourneyMapLiveSync`. |
| **#2** Dual-Cache im Live Surface Sync | P1 | `LowresSource.invalidate(tx, tz)` bei frischen SSE-/Shared-Updates und sofortige Freigabe neu gemeldeter Kacheln vor Zugriff durch `LowresSource` (kein alter Cache-Hit mit neuem Hash). |
| **#3** Abgelehnter Voxy-Ingest als erfolgreich gespeichert | P1 | `VoxyTarget.accept(...)` prüft `closed` sowie das boolesche Ergebnis jedes `VoxelIngestService.rawIngest(...)` (inkl. Löschsektionen) und liefert `Boolean`. Index wird nur bei `true` aktualisiert. |
| **#4** 3D-Rebuild ersetzt mit unvollständigen Kacheln | P1 | Vor `replaceExisting = true` wird geprüft, dass alle den Chunk überlappenden `.prbm`-Kacheln vorliegen (inkl. gültiger Cache-Nutzung bei HTTP 304). Unvollständige Chunks werden übersprungen statt teilgelöscht. |
| **#5** Keine Live-Events ohne Worldmap / bei fremder Dimension | P2 | Zweites `BlueMapLiveTiles`-Abonnement (`playerLiveTiles`) in `Session` für die Spielerdimension, falls keine Worldmap vorhanden ist oder sie eine andere BlueMap-Map zeigt. |
| **#6** Hybrid-Limit lässt Terrain leer & O(n)-Scan | P2 | `VoxySyncIndex` pflegt `hires3dCounts` inkrementell in O(1). Bei erreichtem 3D-Chunk-Budget (`400k`) plant `VoxyLiveSync` Chunks im Hybrid-Kern sauber als Surface-Fallback ein. |
| **#7** Live Sync bleibt nach HTTP-/Decode-Fehler stehen | P2 | Per-Tile-Fehler in `VoxyLiveSync.work()` werden abgefangen und mit begrenztem Backoff (2s–30s) weiterverarbeitet; `finally` setzt `job.stopped = true`. |
| **#8** Fehlendes `Last-Modified` durch `nowMs` ersetzt | P2 | `VoxySyncPolicy` und `WorldMapSyncPolicy` erfinden über spielerbesuchten Chunks (`visitSeenMs > 0L`) kein `nowMs` mehr. SSE-Requests senden `Cache-Control: no-cache` (`noCache = true`). |
| **#9** 3D-Hash hängt von auslösender Kachel ab | P2 | `VoxySyncIndex.combineHashes24(...)` berechnet einen deterministischen Hash über alle überlappenden `.prbm`-Kacheln in sortierter `(tx, tz)`-Reihenfolge. |
| **#10** Bereits synchronisierte Chunks ohne SSE nie geprüft | P2 | `VoxyLiveSync.onLiveEventsMissed(map)` (verdrahtet an `BlueMapLiveTiles.missed`) + budgetierte periodische Revalidierung (`REVALIDATE_INTERVAL_MS = 15 min`) für synchronisierte Kacheln. |
| **#11** Unterschiedliche stille Fallbacks bei `Full BlueMap` | P2 | Einheitliche `Full BlueMap`-Auflösung in `TerrainFill` und `VoxyLiveSync`: bei `lodCount <= 1` oder begrenztem `CoarseScan` (4096 Tiles) konsistenter `HYBRID_3D_RADIUS`-Fallback (5.000 Blöcke) mit klarem Nutzerhinweis. |

---

## 5. Nächste Schritte

1. `upstream/clean-ups` (`ac88a39`) in den Working Tree holen (`HEAD` `f7d1835` bleibt unangetastet als Referenz für alle Fork-Quellen).
2. Infrastruktur-Hybride (`BlueMap`, `BlueMapPicture`, `TilePixels`, `TileFile` v4, `TileStore`, `VisitLog`, `ProgressBossBar`, `MapPrep`, `MapRefresh`, `RegionJob`) einbauen.
3. Farben, Downloads & Detailed 3D (`ColorCalibration`, `BlockPalette`, `BlockGuesser`, `HiresSurface`, `BiomePicker`, `DetailedBlueMap`, `XaeroPalette`, `XaeroWriter`, `JourneyMapEdits`) integrieren.
4. `ChunkRebuilder`, `SurfaceChunkBuilder`, `FillTargets`, `VoxySyncIndex`, `TerrainFill`, `WorldMapLivePatch`, `XaeroLiveSync`, `JourneyMapLiveSync` und `VoxyLiveSync` inklusive aller 11 `review-1.11.md`-Fixes portieren.
5. `Config`, Cloth Config `SettingsScreen`, `Session`, `MapExposerClient`, Adapter, `Commands`, `.github/workflows/build.yml`, Sprachdateien (`en_us.json` / `de_de.json`), `README.md` und `CHANGELOG.md` aktualisieren.
6. Unit- & Regressionstests (`ColorCalibrationTest`, `VoxySyncTest` + neue Tests) ergänzen und `:26.2:build` sowie `:26.3:build` vollständig grün bauen.
