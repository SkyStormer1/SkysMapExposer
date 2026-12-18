# Review 1.11 (Voxy)

Geprüfter Stand: `3343ae3` (1.11.3), verglichen mit `8d5c350` (`main`). Der Umfang umfasst die vier Commits von 1.11.0 bis 1.11.3, einschließlich Terrain Fill, Voxy Live Sync, Fortschrittsanzeige und Farbänderungen für die Worldmaps.

Die folgenden Befunde sind für 1.12.x vorgesehen.

## P1 – Hohe Priorität

### 1. Neu erkundete Chunks können während eines laufenden Fills überschrieben werden

`VoxyLiveSync.kt:470–510, 557–582, 621–669, 704–731` und `TerrainFill.kt:826–905, 908–938`

Die Prüfung auf geladene Chunks und die Erfassung des Besuchszeitpunkts finden vor HTTP-Download, Wartezeit und Rekonstruktion statt. Die Übergabe an Voxy vertraut später noch auf diese ursprüngliche Entscheidung. Lädt oder verlässt der Spieler inzwischen den Chunk, entfernt das Chunk-Event zwar dessen BlueMap-Eigentümerschaft aus dem Index, der Worker kann den echten Terrainstand anschließend dennoch überschreiben und den Index erneut mit einem BlueMap-Eintrag befüllen.

**Für 1.12.x:** Unmittelbar vor der Übergabe die Dimension, den Ladezustand, die letzte Besuchszeit und den Index erneut abgleichen. Veraltete Entscheidungen invalidieren und reale Chunk-Events gegen die Übergabe koordinieren. Regressionstest mit verzögertem HTTP-Download und einem Chunk-Load/Unload zwischen Planung und Ingest.

### 2. Live Surface Sync baut aus einem veralteten zweiten Cache

`VoxyLiveSync.kt:232–265, 303–306, 684–731`, `LowresSource.kt:50–63` und `SurfaceChunkBuilder.kt:173–202`

Ein SSE-Update lädt ein neues PNG in `tileCache` und berechnet daraus den neuen Hash. `SurfaceChunkBuilder` liest die Geometrie jedoch über `LowresSource`, dessen eigener LRU und `last`-Eintrag weiterhin die alte Kachel liefern können. Dadurch werden alte Blöcke mit dem Hash des neuen Bildes im Sync-Index gespeichert. Bei neu gerenderten Kacheln kann die `rendered`-Filterung zusätzlich den erstmaligen Aufbau verhindern, weil die Kachel erst nach dem Sync-Versuch zum Set hinzugefügt wird.

**Für 1.12.x:** Beide Caches konsistent invalidieren oder einen gemeinsamen Snapshot für Hash und Aufbau verwenden. Neue Kacheln vor Zugriff durch `LowresSource` freigeben. Regressionstest mit zwei PNG-Revisionen an gleicher Position und einer bislang ungerenderten Kachel.

### 3. Abgelehnter Voxy-Ingest wird als erfolgreich gespeichert

`FillTargets.kt:265–306`, `VoxyLiveSync.kt:577–582, 726–731` und `TerrainFill.kt:921–936`

`VoxyTarget.accept` ignoriert das boolesche Ergebnis von `VoxelIngestService.rawIngest`; bei geschlossenem Target gibt es ebenfalls ohne Ergebnis zurück. Beide Aufrufer schreiben trotzdem Hash, Qualität und ggf. Fortschritt. Die Voxy-Bibliothek kann `false` liefern, beispielsweise wenn das Ingesting deaktiviert ist oder die Engine nicht verfügbar ist. Das Rückgabeverhalten wurde im lokal verwendeten Voxy-JAR überprüft. Die Datenbank kann somit unvollständig bleiben, während der Sync-Index vollständige Übernahme behauptet. Live Sync behandelt solche positiven Indexeinträge als vorhanden und überspringt gleichartige Updates.

**Für 1.12.x:** Erfolg für sämtliche erforderlichen Sektionen (einschließlich Löschsektionen) erfassen. Den Index erst nach vollständig angenommener Übergabe aktualisieren, Teilfehler als erneut zu synchronisieren markieren. Test mit Voxy-Target, das eine Sektion ablehnt, und anschließendem Retry.

### 4. 3D-Rebuild kann vorhandene Voxel mit unvollständiger Kachelgeometrie ersetzen

`TerrainFill.kt:1115–1167, 1177–1219`, `VoxyLiveSync.kt:534–581` und `ChunkRebuilder.kt:80–89`

Ein Chunk kann mehrere `.prbm`-Kacheln überlappen (etwa bei einem versetzten Hires-Raster). Fehlende Downloads, HTTP 304 und beschädigte Kacheln werden bei der manuellen Rekonstruktion aus der Geometrieliste entfernt. Für eine Ersetzung kann der Zeitstempel einer einzelnen anderen Kachel genügen. Sobald aus den verbliebenen Kacheln ein Chunk gebaut wird, löscht `replaceExisting` bestehende Sektionen, obwohl Teile der vorgesehenen Geometrie gar nicht vorliegen. Beim Live Sync werden fehlende Zusatzkacheln ebenfalls übersprungen.

**Für 1.12.x:** Vor einer Ersetzung die vollständige Abdeckung aller überlappenden Kacheln sicherstellen, valide 304-Antworten mit verfügbaren Cache-Daten verbinden und unvollständige Chunks zur erneuten Prüfung zurückstellen. Test mit versetztem Raster, einer aktuellen Kachel und einer fehlgeschlagenen angrenzenden Kachel.

## P2 – Mittlere Priorität

### 5. Voxy erhält ohne Worldmap oder bei fremder Kartendimension keine Live-Events

`MapExposerClient.kt:175–176`, `Session.kt:111–115` und `BlueMapLiveTiles.kt:41–52`

Die einzige SSE-Verbindung richtet sich nach `MapMods.adapter?.shownDimension()`. Ohne Xaero/JourneyMap ist diese Dimension `null`, obwohl Voxy Live Sync unabhängig gestartet werden kann. Zeigt die Worldmap eine andere Dimension als die aktuelle Spielwelt, empfängt Voxy ebenfalls keine Events für seine Dimension.

**Für 1.12.x:** SSE-Abonnements an den tatsächlichen Verbrauchern und ihren benötigten Karten ausrichten. Test ohne Worldmap-Mod sowie bei einer Worldmap, die eine andere Dimension anzeigt.

### 6. Hybrid-Modus lässt am 3D-Limit Terrain unbefüllt und kann unnötig zwischen Qualitäten wechseln

`VoxyLiveSync.kt:308–327, 461–484, 647–666` und `VoxySyncIndex.kt:61–66`

Der initiale Surface-Spiral enthält nur Kacheln außerhalb des Hybrid-Kerns. Sobald 400.000 indizierte 3D-Chunks erreicht sind, überspringt der Hires-Worker neue Chunks. Beim Erkunden weiterer Gebiete bleiben dadurch freie Chunks im neuen Kern ohne Surface-Fallback. Umgekehrt kann ein Lowres-SSE-Update einen leeren Chunk innerhalb des vorgesehenen 3D-Kerns als Surface füllen, obwohl die Hires-Queue bereits abgearbeitet ist. Zusätzlich durchsucht `countHires3d` bei jeder Hires-Kachel unter einem Index-Lock alle Einträge, wodurch die Kosten mit der Weltgröße stark ansteigen.

**Für 1.12.x:** Zielqualität und Budget pro Chunk zentral planen, abgeschnittene 3D-Arbeit als Surface einplanen, bevorzugte Nähe beim Budgetwechsel berücksichtigen und den Hires-Zähler inkrementell pflegen. Test mit künstlich kleinem Budget und Bewegung über dessen initialen Bereich hinaus.

### 7. Nach einem HTTP- oder Dekodierfehler bleibt Live Sync dauerhaft stehen

`VoxyLiveSync.kt:117–120, 232–301, 340–427`

Ein Fehler beim Abrufen oder Dekodieren einer einzelnen Kachel beendet den Worker. Im `catch` wird `job.error` gesetzt, aber `job.stopped` bleibt `false`. Der Tick erkennt den Job weiterhin als aktiv und startet keinen Ersatz. Neue SSE-Ereignisse sammeln sich gegebenenfalls in dessen Warteschlangen, bis der Modus deaktiviert oder die Session/Dimension gewechselt wird.

**Für 1.12.x:** Temporäre Kachelfehler mit begrenztem Backoff erneut versuchen, den beendeten Worker explizit als inaktiv markieren und Ressourcen im `finally` freigeben. Test mit HTTP 503 bzw. ungültigem PNG, gefolgt von einem erfolgreichen HTTP 200.

### 8. Fehlender Änderungszeitpunkt wird bei SSE durch die aktuelle Uhrzeit ersetzt

`VoxySyncIndex.kt:279–285`, `VoxyLiveSync.kt:253, 282` und `BlueMap.kt:205–214, 266–275, 669–677`

Bei fehlendem oder ungültigem `Last-Modified` verwendet `shouldApplyTile` im SSE-Pfad `nowMs` als Änderungstermin. Ein verzögertes Ereignis oder eine noch alte Antwort aus einem HTTP-Cache kann dadurch als neuer als der letzte Spielerbesuch gelten. Der HTTP-Abruf im Voxy-Live-Worker fordert für diese Ereignisse zudem keine explizite Cache-Revalidierung an. Das schwächt die Schutzregel für echte Voxel auch außerhalb der Zwei-Minuten-Frist.

**Für 1.12.x:** Vertrauenswürdige Änderungsnachweise für das Ersetzen eigener Voxel verlangen, SSE-Revisionen mit dem tatsächlichen Payload verbinden und den Cache gezielt revalidieren. Test mit einem alten Payload ohne `Last-Modified`, der nach Ablauf der Besuchsfrist via SSE angefragt wird.

### 9. 3D-Hash hängt von der jeweils auslösenden Kachel ab

`VoxyLiveSync.kt:534–565, 581` und `TerrainFill.kt:1191–1193, 1215–1218`

Der Live-Worker speichert beim Aufbau aus mehreren Hires-Kacheln allein den Hash der primären Kachel, der manuelle Fill hingegen den Hash der Kachel unter der Chunk-Mitte. Dasselbe Chunk-Ergebnis kann daher unterschiedliche Hashes erhalten, je nachdem, welche Kachel die Aktualisierung ausgelöst hat. Änderungen einer Zusatzkachel werden beim Vergleich über den Hash der unveränderten Hauptkachel nicht zwingend erkannt. Bei unverändertem Inhalt können außerdem unnötige Rekonstruktionen ausgelöst werden.

**Für 1.12.x:** Einen einheitlichen Chunk-Hash aus allen überlappenden Kacheln oder der finalen Chunk-Geometrie bestimmen. Test mit zwei überlappenden Kacheln, deren SSE-Ereignisse in wechselnder Reihenfolge eintreffen.

### 10. Bereits synchronisierte Chunks werden ohne SSE nicht erneut geprüft

`VoxyLiveSync.kt:378–416, 496–506, 655–665` und `VoxySyncIndex.kt:243–247`

Die Spirale wird nach Abschluss nur bei Bewegung oder Radiusänderung neu erstellt. Auch dann werden für bereits indizierte Chunks gleicher Qualität `checkContentHash = false` und `isLiveSse = false` übergeben. Wird ein SSE-Event während eines Verbindungsabbruchs oder auf einem BlueMap ohne SSE verpasst, behält Voxy diese Terrainrevision unbefristet. Ein erneuter Start des Workers hilft bei unveränderter Zielqualität ebenfalls nicht.

**Für 1.12.x:** Eine budgetierte, periodische Revalidierung bereits synchronisierter Kacheln und eine Nachprüfung nach SSE-Reconnect vorsehen. Test mit Änderung einer Kachel bei abgeschaltetem SSE, anschließendem Reconnect bzw. Ablauf des Revalidierungsintervalls.

### 11. Full BlueMap hat bei fehlenden Coarse-Daten unterschiedliche stille Fallbacks

`TerrainFill.kt:583–605, 987–1004` und `VoxyLiveSync.kt:220–225, 740–803`

Der manuelle Surface Fill mit Radius `0` liefert bei einem Map-Layout mit nur einem LOD ein leeres Set. Der Live Sync verwendet in diesem Fall dagegen stillschweigend 5.000 Blöcke Radius. Der Nutzer hat "Full BlueMap" gewählt, sieht aber entweder gar keinen Fill oder einen lokal begrenzten. Auch die 4.096-Tile-Abbruchgrenze von `CoarseScan` wird hier nicht an den Nutzer weitergegeben.

**Für 1.12.x:** Bei unbekannter Kartenausdehnung eine einheitliche Ermittlung bzw. einen klar gekennzeichneten begrenzten Fallback verwenden. Test mit einem LOD, einer begrenzten Coarse-Suche und Radius `0`.

## Validierung

- `git diff --check 8d5c350...3343ae3` erfolgreich.
- `gradlew.bat :26.2:build :26.3:build --stacktrace --console=plain` erfolgreich (inklusive Kotlin-Kompilierung, ktlint und JUnit).
- Je Minecraft-Version 212 JUnit-Testfälle, davon 206 erfolgreich, 6 übersprungen, 0 Fehler und 0 Fehlschläge.
- Die Befunde beruhen auf Codepfaden und den lokal vorhandenen Abhängigkeiten. Die beschriebenen Live-Sync-, Konkurrenz- und Mod-Integrationsfälle wurden nicht in einem laufenden Minecraft-Client reproduziert. Die vorhandenen Tests prüfen unter anderem Hashes, Sync-Policy, Index-Persistenz, HTTP-Zeitstempel und Fortschrittsberechnung, decken die genannten Integrationsfälle jedoch nicht ab.
