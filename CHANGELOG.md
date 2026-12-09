# Changelog

One section per version, newest first, written from the commits when the version is released.

## Unreleased

**Minecraft 26.4**
- A jar for Minecraft 26.4 (Fabric Loader 0.20.0 or newer, Xaero's World Map 1.47.3 or newer). JourneyMap and Cloth Config have no 26.4 builds yet, so on 26.4 the settings screen and JourneyMap support wait for them.
- 26.4 no longer blurs biome borders: a block shows its 4-block cell's biome. Biome borders on JourneyMap stay in 4-block steps on 26.4, as the game's own now are.
- 26.4's new **ice caves** lie underground, so the biome guide, which reads BlueMap's picture from above, needed nothing new for them.

**Settings screen**
- The settings screen is built with **Cloth Config**, which is now needed beside the mod (as Fabric API is). Map Exposer's own screen code is gone, and its jar is about a tenth smaller than 1.10.0's (1.95 MB, from 2.14 MB).
- Six tabs instead of four: **Map**, **Players & pings**, **Servers**, **Tiles**, **Chat** and **Experimental**, with groups that fold away (Marker sizes, Map bar, Pings, one per server, Far terrain from BlueMap) and a search box.
- Every setting has its own **Reset**. A box with something wrong in it turns red and holds **Save & Quit** back until it is fixed; **Cancel** asks first if anything was changed.
- On a small screen or a big GUI scale, the switches, sliders and boxes narrow so they no longer cover the names of their settings.
- Every server is listed at once, each in its own group, rather than clicked through one at a time.
- On the screen now, where before they were only in the settings file: the map bar's rows, size and biggest panel size; how far markers show on the minimap; preparing speed; how often tiles on screen are checked and markers read again; video memory for tiles; and the tile cache limit.
- New settings: **Ping volume**, **Ping length**, and switches for **Clickable positions** in chat, **Progress above the hotbar** and **Ask to set up servers**, with **Ask again** for the servers you turned down.
- **Ping sound** and the ping key's double press moved from Experimental to the Pings group.
- **Find maps** no longer runs on its own when a server is shown: press it after typing the BlueMap address. The Map tab's **Reset to defaults** gave way to each setting's own Reset.

## 1.10.0

**New**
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
