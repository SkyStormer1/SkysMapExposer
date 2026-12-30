# Changelog

One section per version, newest first, written from the commits when the version is released.

## 1.13.0

- **A server's worlds are kept apart**, for servers with several behind one address, such as a lobby and a survival world. Where you were, whose land is where, undo and BlueMap are each world's own, as your map mod tells the worlds apart: Xaero's by its Map Selection, JourneyMap by its world id, if it has one. The first world you are in after updating keeps everything you have now, so on a server with one world nothing changes.
- **Each world can have a BlueMap of its own.** In a world you have not set one for, none is used, and a line in chat asks once: the same BlueMap, set one up, or not in this world. The **Servers** tab has a group for each world.
- **Live sync does the same for Bobby and Distant Horizons as for Voxy.** It adds new land around you by itself, 3D nearby and flat further out, and of land you explored it changes only what BlueMap shows differently: caves, ores, chests and the rest underground stay as you saw them. Before, it only updated what this mod had filled in there. Your own map keeps such land as you saw it, and Bobby's chunk from before is kept with the other copies.
- Undo and redo only take back changes to the world you are in, and restoring a copy of another world is refused.
- Where Bobby, Voxy or Distant Horizons keeps several worlds in one place, as on Minecraft 26.4 or where two worlds have the same seed, only the main world's land is filled in there, and what Bobby shows of another world stays off your map.
- With Xaero's Map Selection on Manual, nothing is written into the map until you have picked one.
- When you leave a world during a download, chat says that it stopped.
- A download into Xaero's map no longer gives up on a region ("Xaero could not save it") while the game is slowed down in the background, as with Dynamic FPS: Xaero is given that much longer. Undo, live sync, backups and saving a terrain file wait for it the same way.
- A terrain fill no longer waits a minute for each flat tile BlueMap refuses, such as with a 403: it goes on and tries again later, as it already did for 3D tiles.
- Far less often a crash in Voxy ("biome is null") during a far terrain fill, live sync or land from the server: Voxy can crash when several new biomes reach it at once, so it is told of them one at a time first.
- A terrain fill no longer builds chunks with a hole where a 3D tile could not be had: they stay empty, so running the fill again fills them.
- A terrain fill waits while you change server or world, instead of counting the land it could not look at as done.
- A disk error no longer switches JourneyMap's chunk cache, or its night, topo and biome maps of downloaded land, off until you restart.
- On JourneyMap, an error while a download or live sync writes (such as running out of memory) no longer leaves it stuck as busy until you leave the server: that area is skipped, or tried again.
- `/mapexposer clear`, **Clear** on the right-click menu and `/mapexposer backup` on JourneyMap work on the layer its map shows, as on Xaero's: in the Nether's caves that is the caves, not the roof. The question says so. Undo works there too.
- **Minimap marker size** and **Minimap marker range** work on JourneyMap's minimap: only markers near you, smaller with distance.
- If you leave, or the game closes, during an undo on JourneyMap's map, its night, topo and biome maps, lamps and biomes are put right too the next time you join.
- Biomes from a download or a friend's map stay off JourneyMap's map where the land itself was cancelled or skipped, and go with an undo on a server without a BlueMap too.
- Many areas saved at once by JourneyMap no longer make the game stutter while this mod waits for them.
- On a network with several worlds, live sync and saving a terrain file on Xaero's map stop at once when Xaero turns to another world's map. Live sync could go on into the wrong world's map, and a file could have some of each.
- Xaero no longer keeps regions in memory, and saves them again for nothing, that live sync looked at but did not need.
- What this mod remembers of your map is saved again the next time if a full or locked drive kept it from being saved.
- A far terrain mod of a version this one does not fit no longer closes the game from the settings, and one chunk Bobby can't read no longer ends its part of a fill.
- Markers show on a BlueMap that keeps its live data in another place, and stay when it does not answer for a moment.
- Players you locked on to are not forgotten when their file can't be read: it is copied aside.
- The marker list no longer starts its tooltips again each second as you walk, and the mouse wheel turns the pages of **Edit menu**.
- **A tile BlueMap fails to send costs a download only its region.** It is tried again after the others, and named at the end if it still fails. It ended the whole download before.
- Land from the server no longer stays black on a second map: after changing between Xaero's World Map and JourneyMap, or in another of a network's worlds.
- Land from the server is kept up to date again on a server whose clock was ahead once.
- If the game closes part way through an undo or a restore, you are told the next time you join, with a button that takes that part back.
- The end of a big undo no longer freezes the game for a moment.
- If you leave during a download into Xaero's map, the area it was at still counts as BlueMap's and is kept up to date.
- Shares and pings from before no longer carry over when a network moves you to another of its servers.
- An error in one part of this mod's work each tick is logged and no longer closes the game.
- Lamps kept for JourneyMap's night map are not lost when their file can't be read for a moment.
- Live sync no longer asks for a damaged tile every two seconds, but waits longer each time.
- **Live sync pauses while less than 1 GB is free on your drive**, and carries on once more than 1.25 GB is. The warning about a full drive now also comes in single player and on servers that send no land.
- An error in Voxy no longer stops live sync for your map, Bobby and Distant Horizons. Voxy is tried again, after a while longer each time, and gets what it missed.
- A terrain fill waits for Distant Horizons should it fall far behind, as it throws chunks away when its line is full.
- A **Hybrid (3D near + flat far)** fill keeps its 3D terrain at the edge, where it wrote flat terrain over a strip up to 64 blocks wide.
- A **Hybrid (3D near + flat far)** fill no longer leaves the middle empty once there are 400,000 chunks of 3D terrain: the rest is filled from the flat map.
- A 3D terrain fill no longer downloads tiles over land you explored if your BlueMap gives them no date, as it could not use them.
- A download is no longer refused for want of room for backups you chose not to make.
- In the Nether, land from the server no longer stays black on some layers where this mod had let go of its copy. It is asked for again when you are back there.
- When the server refuses the message that tells a friend you trust them, as when you are muted, it is sent again later. It counted as sent, so their pings never came.
- **Preparing the map stops at the tile cache's limit.** On a big map it deleted tiles and downloaded them again each time you joined.
- A BlueMap that does not answer is asked for one tile now and then, not for every tile on screen each minute, and players stay on the map while its tiles are slow.
- A live sync check downloads each flat tile once, not twice. And several changes in one place that fail for Bobby or Distant Horizons no longer make it wait an hour.
- On JourneyMap, on a network with several worlds, one world's lamps, night, topo and biome maps are no longer mixed up with another's, nor its "(guessed)" biomes.
- Biomes of 3D terrain are guessed from flowing water too, not only from still water.
- Land you build over water no longer keeps the old sea floor on the map, with **Sea floor detail** on.
- The sea floor's downloads use the processor less.
- Xaero's full-screen map runs smoother over BlueMap's terrain: what is drawn where is worked out faster.
- **The panels on the map fit their text at every size and GUI scale.** Letters could lose a line, such as the bottom of a g, when a panel was not at exactly full size. Text is now drawn at the nearest size that is sharp, buttons are made to fit it, and a wider panel makes its buttons wider.
- **On JourneyMap's minimap, players you have locked on to and pings are kept at the edge** while they are off it, as on Xaero's.
- JourneyMap's own buttons no longer light up, or show their tooltip, under the bar and **Find markers**.
- On a network with several worlds, an old **[Clear]** button in chat no longer clears another world's map, and choosing another backup keeps the cave layer the clear was for.
- **On JourneyMap a ping has its flashing beam**, on the full-screen map and the minimap, as on Xaero's.
- On JourneyMap's full-screen map a small turning ring shows where a BlueMap tile is still on its way, as on Xaero's.
- In the Nether's caves on JourneyMap, land from the server goes onto the layer the minimap shows as you climb or go down. It stayed on the old one until you opened the full-screen map.
- A chunk the server changes just after you left it is asked for again. It could stay as it was until you moved on.
- Far terrain and live sync no longer guess a biome your version of Minecraft does not have.
- A marker's icon that did not download is tried again after a minute, not only when you rejoin.
- The marker list keeps its tooltips with your own waypoints on it too, and long distances are no longer cut off as you walk.
- Saving a terrain file from JourneyMap says how many chunks could not be read. They were left out without a word.
- On JourneyMap, the **Servers** tab of the settings says what is drawn, as with Xaero's map. On Xaero's, `/mapexposer` no longer shows the last server's line after you leave.
- A settings file that can't be read is copied aside once, not at every start.
- Putting a new address first for a server no longer makes its undo history and tiles look gone.
- On a server without a BlueMap that sends its players, the player list lets you lock on to them, and the map menu offers the list.
- **Backups take far less room.** Only regions with land you were in, or that a friend explored, are copied before something changes them. A region with only land from BlueMap, the server or Bobby is not: undoing clears what was added there, so you can download it again, and says how many regions are put back and how many cleared. Land you visited since is never cleared. Land from a map file that your friend had not explored, or from an older file, is not copied: you are told before something goes over it, and by the undo, that you have to add the file again.
- **Back up before edits** (Storage tab): **Explored land**, as described above, **All land** or **None**. Chat says what is backed up before a download, a clear or a friend's map file, and has buttons to choose otherwise for that one. With None it can't be undone. Live sync and land from the server always copy at least explored land.
- **Backup size limit** (Storage tab), 1 GB for each server at first. The oldest copies go first, and nothing is kept back from that, not even the newest undo or a copy you made yourself. Copies you have from before this version are only deleted once you said so in chat. If a job's own copies may be more than the limit, it asks before it starts.
- Around where you stood at a download, a ring of BlueMap's land no longer stays on your map when the server's land comes, and an undo takes off the parts of a download you only passed by before your map drew them.
- When a clear or a friend's map asks before it goes over your limit for backups, the buttons and answers say what it does, no longer "Download".
- `/mapexposer backups` and `/mapexposer restore` work without a map mod too, for the chunks kept from Bobby.
- In the settings, the texts on the sliders are no longer cut off, in German too.
- An undo copies all it changes first, so **Redo** brings back downloaded land too, on both maps. Land from the server also goes over a download that was undone and redone. **[Undo]** and **[Redo]** only show when there is something to put back.
- Live sync and land from the server copy a region again only if land you visited there changed since the last copy, not each time you join. Once their copies reach the limit, they leave land you or a friend explored alone until you join again, and say so.
- Land you explored gets newer copies from the server in Distant Horizons right away, not only after you rejoin.
- JourneyMap no longer keeps a dark outline where a BlueMap download ended once the server's land is there. Outlines from before go too.
- On a server with several worlds behind one address, land you explored in Voxy and Distant Horizons is no longer replaced because the same place in another world was filled by this mod or the server. Not on 26.4, where worlds can't be told apart.
- The black ring around the chunks the game has loaded is filled in on your map while you stand still, with **Sync world map files** on or while the server sends land for your maps.
- After a crash of the game, the mod still knows which land you visited: it is noted every 20 seconds now, not every 5 minutes.
- Before land from the server first changes a chunk you visited in **Bobby**, that chunk is kept. `/mapexposer backups` lists those copies, and `/mapexposer restore <name>` puts them back, only into the world they are from.
- **Map files say which chunks were explored** and which came from BlueMap, the server or another friend. A file says when it was saved, but not when you were where. Land you were in counts as explored even if you downloaded over it later. Land your friend explored counts as explored for your backups too. Land this mod has no record of, such as what you explored before you had it, is marked as explored. Older versions of this mod still open these files, and files from older versions count as not explored.
- **The settings have new tabs**: Servers, Live Map, Players, Downloads, Far Terrain, Storage and Chat. Every setting is now where you would look for it, and what you had set stays. The Experimental tab is gone: what is not finished yet says "(experimental)" after its name instead. Many tooltips are shorter.
- New in the settings: **Target LOD mods**, one row with a tick for Bobby, Voxy and Distant Horizons; which source is in use right now for far terrain, your map, biomes and players, and why if it is not the server; **Use server data on my maps** for every server you have set up; and how much room your disk has left.
- **Receive server terrain** (Far Terrain tab): on servers with Voxy Server Side (also called LOD Server Support), the server's real land goes into Bobby, Voxy and Distant Horizons, as far as the server sends it. You don't need that mod yourself. Land you explored is only updated by something newer, and ores and chests the server hides stay as you saw them. It warns you when your disk gets full, and stops below 1 GB. **Request distance** is a slider, and shows how far the server sends.
- **Land from the server is on after you update**, and also goes on your map. Turn it off on the Far Terrain tab, or keep it off your maps for one server on the Servers tab.
- Where a server does not want its land on maps, or you turned that off for the server, Xaero's World Map and JourneyMap leave out the land from the server that Bobby shows. Land the game itself loads around you is mapped as always.
- Live sync into your map tries a region again if it could not be written the first time: because the map was busy with it, a copy could not be made, or a download was running. Those changes used to be lost until BlueMap changed there again.
- The server's land goes onto your map too, on Xaero's World Map and JourneyMap, as far as the server sends it, on servers with or without a BlueMap and with or without a far terrain mod. Each region of your map is copied first, so it can be undone. Land you explored is only updated by a newer copy, a friend's land too, and BlueMap's land is replaced. Outside the Nether only the surface is written.
- **In the Nether the server's land goes on the layer your map shows**, on Xaero's World Map and JourneyMap, drawn the way each map draws the caves you walk through. As you climb or pick another height, that layer is drawn too. The roof is only drawn while your map shows it. For this the server's chunks of the Nether are kept in this mod's folder: about 100 MB for 64 chunks around you, and never more than 256 MB, after which the furthest are deleted.
- Where the server sends its land, BlueMap fills and live sync leave that area alone, and carry on a few chunks before it ends. If the server stops sending, BlueMap covers it again within a few minutes. It only updates land from the server where BlueMap has drawn something newer, and leaves it as it is where that can't be told.
- **Players from the server**: on servers with Voxy Server Side, players in your dimension are shown where the server has them, as far as it sends them, also without a BlueMap. That goes for both maps and their minimaps, the player list and lock on. Everyone else still comes from BlueMap or Sky's Map Sync. Someone hidden on BlueMap may show if the server sends them. They also show where the server's land stays off your maps: that is only about land. If the server sends no players, BlueMap is used, and the settings say so.
- New setting **Share my position** (Players tab), on at first: such a server may show others where you are. Turn it off to ask the server not to.
- **Far player movement** has a third choice, **Jump**: each position is shown exactly as it comes in, with no gliding and no guessing ahead.
- Where the server's land is on your map, its real biomes take the place of the guessed ones, and "(guessed)" goes away. An undo brings the mark back. A biome your version of Minecraft does not have is never named as another one: Xaero's map names none there, and what would be plains is marked "(guessed)".
- **One tick for each far terrain mod.** The switches for Bobby, Voxy and Distant Horizons now go for everything this mod saves there: land from the server, the BlueMap fill and live sync. Live sync has one switch for all of them, **Sync far-terrain mods**. Your old choices carry over: a mod is ticked if you had its fill or its live sync on. So live sync may now start for more mods than before: if you had it on for one, it runs for every mod that is ticked. Untick a mod to stop that. `/mapexposer voxy on` says which mods it is on for.
- For Distant Horizons this works for ground filled from this version on. For older ground it can't be told whether it came from BlueMap or from you, so it is left alone. In Bobby, ground filled by an older version is updated from its next change on: what changed before you first turn this on is not looked for.
- Land downloaded into JourneyMap looks like ground you explored, at every quality: JourneyMap paints the downloaded blocks itself, so the shading no longer changes where your own map ends. Water looks as before. Live sync into JourneyMap does the same. **JourneyMap style** (Downloads tab) can keep BlueMap's own shading instead (**BlueMap flat**), or for Detailed add cast shadows and warm lamplight at night (**BlueMap shaded**).
- JourneyMap's **Topo** and **Biome** maps follow downloads, live sync, clears and undos of the day map. Topo no longer shows downloaded forests as the bottom of the world, and both end where BlueMap's land does.
- JourneyMap's **Biome** map shows the biomes guessed from BlueMap's colours where it has nothing. They are never saved into JourneyMap's files, and give way to the real ones as you explore.
- Biomes from a friend's map file are marked "(guessed)" until you go there, on both maps, on servers with a BlueMap.
- Highlighted biomes have the colours of JourneyMap's Biome map, any you changed in JourneyMap included.
- New download quality **Detailed water**: the 3D tiles for water only, and Standard for everything else. It reads only the 3D tiles that have water in them.
- **Detailed** and **Detailed water** downloads show seagrass and kelp on the sea floor of Xaero's map. **Detailed** downloads use the 3D tiles' own grass, leaf and water colours to correct a wrongly guessed biome, which left yellow or pale patches in forests, on both maps.
- **Find markers**, a panel under the bar on Xaero's and JourneyMap's full-screen maps: search BlueMap's markers and your waypoints by any part of a name, and show only some types (shops, banners, other markers, waypoints, temporary ones, deaths), colors, waypoint sets, those near you, or those you have not saved yet. The rest are left off the map, and off the minimap unless you turn that off. **List** shows what matches with **Go to**, **Save** and **Copy**.
- The right-click menu of a marker has **Show only** for its color and for its type.
- The bar's **Set** button is now called **Settings**.
- Light blue and light gray banners keep their color when saved as waypoints on servers whose icons are named without an underscore.
- **Voxy live sync** updates ground you explored too when it changes on BlueMap, also on servers whose BlueMap gives no dates (its own web server never does), and finds what changed while you were offline soon after you join. It waits ten minutes after your last visit, as BlueMap can be behind. Tiles the open map downloads are no longer left out when many come at once. What BlueMap can't show from above, such as a change under a roof made while you were offline, is not found.
- Over ground you explored, only blocks BlueMap shows differently are changed in Voxy: caves, spawners, chests and all else out of sight stay as you saw them.
- Voxy live sync no longer downloads all its 3D tiles again every 15 minutes, only those where the flat map changed.
- With Bobby installed, filling far terrain and Voxy live sync no longer leave out the ring between what the server sends and your own render distance.
- With **Voxy Server Side** installed, chunks the server sends go into Voxy as they are, and your own ores, chests and the like stay where the server hides them.
- Leaving while Voxy is still taking in far terrain no longer leaves holes there for good: what it had not taken in is given again next time.
- Where you were is remembered on every server now, also those without a BlueMap, so setting one up later knows which land you explored.
- An undo on JourneyMap's map takes back what it changed on its night, topo and biome maps only in the world the copy came from.
- The game no longer waits for Distant Horizons' database during a far terrain fill.
- Land written into JourneyMap just as you leave or change dimension is no longer taken for land you explored.
- With little memory left, changing dimension no longer keeps the old world in memory.
- Where a dimension is set to a BlueMap map the server does not have any more, friends from Sky's Map Sync are shown there again: on the map, in the player list and to lock on to (both players need this version). If the map looks renamed, chat says which one to choose instead. Nothing changes while BlueMap is only down or not answering.
- Live sync no longer starts over at every tick while Voxy is switched off.
- **The settings are easier to find your way in**: each tab says what it is for, its settings are in groups, and many have clearer names. Their tooltips show under the row, not over its slider or switch.
- **All of the settings are in German too.**
- An undo that stops part way can be taken back whole: what it had cleared by then goes back too.
- A copy of your map that failed no longer counts towards the size limit for backups.
- A friend's cave map on Xaero's map no longer takes the notes off the surface above it.
- On JourneyMap's map, a click where this mod's two panels overlap goes to the one in front.
- Thank you to [SkyExit](https://github.com/SkyExit) for the last six, in [pull request #20](https://github.com/SkyStormer1/SkysMapExposer/pull/20).
- On JourneyMap's map, the area you are in no longer keeps a dark patch after a download, undo or live sync until you rejoin.
- On JourneyMap, picked biomes and the guesses on its biome map no longer go away for a moment as you zoom or drag past 16 regions on screen.
- When BlueMap changes one spot, live sync for Bobby and Distant Horizons leaves the server's own land beside it alone.
- The question before a big download says how much it takes with the backup you just chose.
- Smaller faults: a flat tile Voxy would not take is looked at again; land Voxy still had in line is given again when a network moves you to another world; "Map ready" also counts the tiles BlueMap did not give when the cache is full; the marker list's total and a player's name are kept up to date; and players you lock are saved again after you deleted a damaged file of them.
- After an undo on JourneyMap, chat no longer says that part of the map may not have stayed as it was put back, when it had: JourneyMap was only drawing the chunks around you again.
- A map file from a friend with Xaero's no longer leaves small holes on JourneyMap where grass, flowers or crops grow.
- Land that friends share through Sky's Map Sync counts as theirs, not as land you explored.
- Live sync for Bobby and Distant Horizons, and the land from the server on your map, are built on the live sync [SkyExit](https://github.com/SkyExit) made in [pull request #8](https://github.com/SkyStormer1/SkysMapExposer/pull/8). Much of his code has moved to files of its own in this version; it is his all the same.
- In the settings, a text box in a folding group keeps taking what you type after you click it a second time.
- A panel on the map keeps the number of lines you gave it when you drag its lower edge, or dock it, while its list is short.
- On JourneyMap, the rings over tiles on their way move along while you drag the map.
- Waypoints and coordinates shared in chat are written just as Xaero's Minimap writes them, so players on the Diorama map can add them too, names with a `-` in them come through right on JourneyMap, and a waypoint of another mod's dimension arrives in that dimension.

## 1.12.4

Fixes only: nothing new, and no settings changed.

- **In a copied or moved game folder, undo, redo and restore change the map you are playing with.** They wrote into the folder the copy was made in: that map got older land, and yours stayed as it was. If a copy belongs to a map that is not in this game folder, you are told so and nothing is changed.
- Undo and backups on Xaero's map always have your newest exploring in them. Up to the last minute of it could be missing, and undoing a download over land you had only just explored could take that land away.
- Undoing a download into Xaero's map while you stand in it no longer comes undone itself: Xaero saved the download over the restored map within two minutes. What was put back now also shows around you at once.
- Leaving the server right after an undo on Xaero's map no longer brings part of the undone download back. If you close the game that quickly, it is put right when you join again. Anything you explored after the undo is left alone.
- Undoing a big change on Xaero's map is much faster: about two minutes less for 2,000 regions.
- Undo on JourneyMap's map holds now when JourneyMap saves the undone picture over it, and keeps what you explored meanwhile. If it can't be made to hold, you are told.
- Land you had just explored on JourneyMap's map can no longer be lost to live sync or a download. JourneyMap lets go of an area half a minute after it last used it and only saves it a moment later. What was written there in between took the place of your land. It now waits until JourneyMap has saved it.
- An undo on JourneyMap's map is saved right away, and holds if you leave or close the game right after it: what JourneyMap saved over it is put right, at the latest when you join again. Anything you explored since stays.
- Undo finds a download you left the server during.
- If you leave the server before an undo, redo or restore is done, you are told the next time you join, with a button to try again.
- If the game crashes during a download, clear, friend's map, restore, undo or redo, undo takes back that one, not the change before it.
- `/mapexposer clear` finds land you explored in the last minute too, on both maps, and so does `/mapexposer backup` on JourneyMap. Before the map had saved it, a clear said there was nothing to clear.
- Where Xaero is too slow to save your newest exploring first, a download or clear leaves that region alone and says so, so undo can always give everything back.
- When Xaero can't save a region (a full drive, a file in use), a download or clear no longer says it is done: it names that region as not saved, and live sync tries it again. A copy is never taken of a file that is missing your newest exploring.
- On networks with several worlds behind one address, putting a copy back no longer mixes one world's map into another's.
- A download into JourneyMap keeps what JourneyMap draws in the same region while it is being written.
- JourneyMap: leaving no longer deletes the waypoints you saved from markers, or that were shared with you.
- JourneyMap on 26.3 and 26.4: blocks read from its cache are no longer taken for air, which left saved terrain files empty.
- A file of this mod's that can't be read (your visits, a friend's biomes) is copied aside, never saved over as if it were empty, and chunks in JourneyMap's cache that can't be read are left alone.
- Saving this server's settings or `/mapexposer reload` while a fill or a download runs no longer loses the record of whose ground is whose. The last few minutes of it are also saved if the game closes or drops a connection in an unusual way.
- **Save terrain file** on Xaero's map always saves the dimension you asked about. After the question for a big area it could save the one you were standing in.
- A map file, ping or shared waypoint that names a dimension in a way that leads to another folder is turned away.
- Filling **Bobby** no longer writes over land you explored in another Minecraft version. Bobby does not load such chunks until you upgrade them, and the fill took that for nothing saved there. Filling **Distant Horizons** leaves places alone that Distant Horizons fails to read. Neither writes over land you walk through while the fill runs.
- Live sync no longer starts over many times a second, filling the log, when BlueMap cannot be read: it waits 2 seconds, then 30.
- The game no longer freezes for a few seconds now and then with the full map open and the sea floor shown, after zooming out or moving the map a lot, nor waits for the sea floor's downloads.
- JourneyMap zoomed far out no longer stutters: this mod sorted every region on screen 20 times a second.
- When Minecraft runs low on memory during a far terrain fill, chat says so once, when the fill ends, instead of again and again while it runs. Live sync says it at most once each time you play. The bar at the top still shows when they are paused.

## 1.12.3

- Fixed severe frame drops on the **Experimental** settings tab when Voxy or Worldmap live sync had many synced chunks: `VoxySyncIndex.count` is now maintained incrementally in O(1) without locking on the render thread, `VoxyLiveSync` warms sync indexes off the client thread and avoids eager counts while starting, and settings `StatusEntry` rows cache their text across repeated per-frame layout queries.

## 1.12.2

- Minecraft 26.4 works as in 1.11.0. Voxy has no 26.4 version yet, so filling Voxy and Voxy live sync are for 26.2 and 26.3 only.
- On 26.4, terrain filled from BlueMap's flat tiles gets its biomes at every block too, as the 3D tiles' does.
- On 26.4, the map's buttons keep drawing if hiding their tooltips under a panel fails. Thank you to [SkyExit](https://github.com/SkyExit) (in [pull request #8](https://github.com/SkyStormer1/SkysMapExposer/pull/8)).
- **Fill distance**, for filling far terrain (it was **Around you**), is a slider: all the way right fills everything BlueMap has mapped.
- **Progress bar at the top** (Chat tab) turns the bar at the top of the screen off.
- **Worldmap live sync** replaces ground that came from BlueMap, by live sync or a download made with 1.11.0 or later, and leaves ground you explored or got from a friend alone, unless **Prefer BlueMap over Explored**, its own switch under Live sync, is on. Each region is copied before live sync first changes it, and undoing a download or adding a friend's map is no longer written over.
- **Memory**: the far terrain fill and live sync slow down and warn you in chat when Minecraft gets close to running out of memory, pause when it is almost out, and carry on by themselves. The fill and Worldmap live sync take turns.
- The far terrain fill works outward from where you are now, not from where you started it, and tries skipped tiles again up to three times. Live sync tries tiles it missed again too.
- Zoomed out, parts of the map that live sync or a download had not reached yet show BlueMap instead of black holes. While the map is open, the mod looks once at each region of your map in view to find them, nearest the middle first.
- The 3D pictures of Detailed downloads are shaded as in 1.11.0.
- Live map updates retain existing map pixels until complete replacement data is available, leave unchanged tiles in place, and avoid Xaero full-region refreshes (black flashes/spots) during incremental saves.
- `XaeroLiveSync` skips reloading already-mapped regions for fill-empty-only updates, and `XaeroWriter` no longer allocates pooled tiles when skipping partial or unchanged chunks.
- Fixed periodic BlueMap revalidation, discovery after moving or reconnecting, and Voxy sync across tile boundaries. Incomplete 3D or surface data cannot erase existing Voxy terrain.
- Voxy ingests replacement terrain before clearing obsolete sections, coordinates writes with chunk visits, and persists the loss of BlueMap ownership.
- The far-terrain fill uses the selected source from the settings screen immediately. Detailed downloads keep the original world's registry.

## 1.12.1

Merged upstream `clean-ups` (`ac88a39`, including 1.11.0) with the fork's 1.11–1.12 features as hybrids, and fixed all 11 bugs a review of the code found.

**Merged from upstream (`clean-ups` / 1.11.0)**
- New Cloth Config settings screen (`cloth-config` is now required) with six tabs, collapsible groups, search, per-setting Reset, validation, and unsaved-changes confirmation.
- Reorganized package structure (`bluemap`, `biomes`, `download`, `gui`, `journeymap`, `overlay`, `terrain`, `tiles`, `xaero`) and full i18n coverage (`TranslationKeysTest`, `CommandsDocTest`, `SettingsScreenNamesTest`, `ktlintCheck`).
- Single-owner `RegionJob` coordination, `FloorColumns.hiresOf` sea-floor handling, `FailurePause` resilience for detailed 3D downloads, and upstream `texture.plainWater` fix (modded blocks like water wheels stay land).
- Upgraded Gradle/Loom (`1.16.3`) and Fabric/Cloth Config compatibility for Minecraft 26.2 and 26.3.

**Fork features preserved & improved as hybrids**
- **Far terrain fill (`TerrainFill`)**: Combined upstream's pipelined `SharedTiles`, `FillTransferTracker`, `DownloadCheck.room`, `orderSurfacePiecesByTile`, `FillTarget.finished()`, and `BobbyTarget`/`DhTarget` with `HYBRID` / `SURFACE` / `DETAILED_3D` fill sources, **Full BlueMap** radius (`0`), `SurfaceDiscovery`, `ChunkRebuilder` deep-cave filtering, and `ProgressBossBar` integration.
- **Voxy & Worldmap Live-Sync (`VoxyLiveSync`, `XaeroLiveSync`, `JourneyMapLiveSync`)**: Added continuous SSE-driven syncing with per-tile exponential backoff, periodic 15-minute revalidation, missed SSE catch-up, zero-double-decode bridge via `TileStore.lowresArrived`, and a dedicated second `playerLiveTiles` subscription around the player.
- **More blocks to match with**: Downloads into Xaero's map choose from about twice as many blocks, so red and brown mushrooms, pale oak trees and buildings come out closer to BlueMap. Colours, hill shading and water depth stay as they were in 1.11.0. Block list by [SkyExit](https://github.com/SkyExit) (in [pull request #8](https://github.com/SkyStormer1/SkysMapExposer/pull/8)) and [SkyStormer1](https://github.com/SkyStormer1).
- **Native Bossbar (`ProgressBossBar`)**: Shows live progress, tile counts, transfer speed, and ETA for manual prepare/refresh, world/region downloads, and terrain fills (never for automatic background preparation).
- **Networking & timestamps**: `Accept-Encoding: gzip` on `fetchHires`/`textureColours`, `Cache-Control: no-cache` revalidation support, `Last-Modified` server clock-offset tracking (`serverClockOffsetMs`), and `VisitLog.lastSeenMillis`.
- **CI workflow**: Hybrid `.github/workflows/build.yml` keeping upstream SHA-pinned actions and `--prerelease` draft release detection while adding `workflow_dispatch` and flat `dist/*.jar` artifact staging.

**Bug fixes from a review of the code**
- P1 #1: `XaeroLiveSync` and `JourneyMapLiveSync` re-validate freshly explored/loaded chunks right before writing (`freshOrLoaded` / `skipChunks`).
- P1 #2–#4: Fixed `VoxyLiveSync` SSE/index lifecycle, `VoxyTarget.accept(...)` checking every `VoxelIngestService.rawIngest` boolean including clearing sections, and clean `close()`/shutdown coordination.
- P2 #5: Dedicated `playerLiveTiles` SSE subscription tracks player surroundings independently of the world map camera.
- P2 #6: Incremental O(1) `hires3dCounts` tracking in `VoxySyncIndex`.
- P2 #7: Per-tile backoff and guaranteed `job.stopped = true` cleanup on `VoxyLiveSync` workers.
- P2 #8: Missing `Last-Modified` never fabricates `nowMs` over player-visited chunks in `VoxySyncPolicy` or `WorldMapSyncPolicy`.
- P2 #9: Order-independent `VoxySyncIndex.combineHashes24`.
- P2 #10: Periodic 15-minute revalidation and missed SSE event catch-up in `VoxyLiveSync`.
- P2 #11: Shared `TerrainFill.discoverSurfaceTiles` used by both `TerrainFill` and `VoxyLiveSync`.

## 1.11.0

**Minecraft 26.4**
- Minecraft 26.4 is supported, beside 26.2 and 26.3: a jar for 26.4 (Fabric Loader 0.20.0, Fabric API 0.169.4, Xaero's World Map 1.47.5 and Cloth Config 26.4.173 or newer). JourneyMap support on 26.4 is built for JourneyMap 26.4-6.0.12, the far terrain fill for Bobby 5.2.18 and Distant Horizons 3.4.1.
- Voxy has no 26.4 build yet, so filling Voxy is for 26.2 and 26.3 only until it does; on 26.4 the far terrain fill leaves Voxy out.
- JourneyMap for 26.4 keeps a biome per block in its chunk cache, as 26.4 itself does; the biome guide and highlight read that, and areas downloaded or shared into JourneyMap's cache get their biomes at every block. The far terrain fill's chunks for Bobby and Distant Horizons get theirs the same way.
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

**Sky's Map Sync**
- Map Exposer tells Sky's Map Sync (Fabric object share) which dimensions this server's BlueMap maps, so Map Sync shows nobody BlueMap hides there.
- Map Sync's friends are drawn, listed and can be locked on to like BlueMap's players, also on a server with no BlueMap.

**Biomes where you have never been**
- In the overworld, the biome highlight and the biome under the mouse now work over BlueMap's terrain where you have never been, on Xaero's and JourneyMap's maps: the biomes are guessed from BlueMap's colours, by the same guide as a download, a region at a time in the background as you look (a fraction of a second each), nearest the middle of the map first. Xaero's line under the mouse names such a biome "(guessed)".
- Guesses fill in only where your map has no biome, explored or guessed by a download. They are kept in this mod's folder for the server, never written into Xaero's or JourneyMap's map, and so never sent by Map Sync or put in a shared map file. The Guess biomes setting (formerly Downloads guess biomes) switches them off along with a download's guesses.

**Faster, smoother**
- Far terrain from BlueMap (Bobby, Voxy, Distant Horizons) is several times faster and no longer drags the frame rate: the next pieces are downloaded and rebuilt on background threads while the mods take the one before, neighbouring pieces share their 3D tiles instead of reading them again, and rebuilding makes far less garbage. Measured on a 256-block fill (1,081 chunks): 33 s before, 5 s now, with the game at 120 fps throughout instead of dropping to 50.
- Xaero downloads copy each region aside on a thread of their own, and a map file is opened off the game thread. Their start no longer stalls a frame: the block colours read from Xaero's textures are worked out a few each tick rather than all at once (the first tick of a download: 17–25 ms before, under 9 ms now).
- JourneyMap downloads from BlueMap take about half the time (20 regions: 10–12 s before, 5–6 s now): guessing the biomes, which was most of the work, is shared among a few background threads, for Xaero's downloads too. A region JourneyMap has open (the one you stand in) is now changed and backed up off the game thread, which used to stall a frame for about 35 ms; the game thread only hands JourneyMap the finished picture, about 2 ms.

**Single player**
- Each single-player world keeps its own tiles, visits and copies, in `skysmapexposer/singleplayer/worlds/<world folder>`. Those from before this version stay in `skysmapexposer/singleplayer/`, are no longer used, and `/mapexposer backups` does not list their copies.

**From SkyExit's pull request (live BlueMap updates and more)**
Thank you to [SkyExit](https://github.com/SkyExit) for [pull request #5](https://github.com/SkyStormer1/SkysMapExposer/pull/5), which brought everything in this group, reworked here and there to fit this release.
- BlueMap terrain on Xaero's maps and JourneyMap refreshes when BlueMap renders new tiles, including on Folia. Live updates use BlueMap 5.23 or newer with tile notifications enabled. Scheduled checks still run when notifications are unavailable.
- **Prefer BlueMap terrain** shows BlueMap over recently explored areas too, on both maps. Off by default.
- **Download quality** for permanent downloads into Xaero and JourneyMap. **Standard** uses the flat tiles. **Detailed** also reads 3D tiles for surface colours, lighting and water depth where available, using more bandwidth and time. Areas with missing or unreadable 3D tiles use Standard.
- `/mapexposer refresh all` refreshes the whole BlueMap overlay for the server in the background with the map preparation limits. `/mapexposer refresh cancel` stops it. Preparing the map waits while it runs and carries on afterwards; each has its own Stop.
- Map Exposer checks GitHub for a newer stable release when Minecraft starts and shows a clickable link in chat when an update is available. **Tell me about updates** on the Chat tab turns it off.
- On joining a server that isn't set up, one line in chat (once a game): **[Find it]** looks for the server's BlueMap, **[Set up]** opens the settings, **[Not this server]** stops the line. Find it tries the links the server sends for the pause menu, ports next to the game port, `map.` and `bluemap.` web addresses and `/map/` paths, then ports 8100 and 8123, and never an address on your own computer or home network unless the server is there too. **[Connect]** saves what it found, maps and all.
- **Find it** also tries the ports beside the game port on the address the game is connected to, when the server's name only sends the game on (an SRV record) rather than leading there itself. Joined by IP address, it looks for `map.` and `bluemap.` beside the name the server's owner gave that address, when there is one that leads back to the same address and looks like a game server's name (`mc.`, `play.` ...); a hosting company's name for its machines is never used, so its site is never asked.
- `/mapexposer setup` opens the settings after chat finishes closing.
- Players' heads on both maps, Xaero and JourneyMap: BlueMap's image when it has one. Near you a head moves with the game's own position for that player, as fast as the radar, and takes the radar's place, so nobody is drawn twice. Players BlueMap and Map Sync don't list keep the radar's icon. **Minimap players** is now on or off (Out of range became All).
- JourneyMap's minimap keeps showing players in your dimension while the full-screen map shows a different dimension, and follows the separate minimap head size.
- Player heads are cleared when BlueMap stops publishing the player list or the last update expires.
- Far-away heads move smoothly between BlueMap's or Map Sync's updates instead of in bursts: along the player's exact path, at their speed, stopping where they stopped and turning where they turned, a couple of seconds behind (as BlueMap's own web map). Experimental → Far players' heads → Up to date instead keeps them where the player most likely is now, running on a little past a stop or a turn before easing back. With either, how late BlueMap's updates are is measured while the player is near you, so a head carries on from where the game last had them when they leave your range and never slides back; it eases over, rather than jumping, as they leave or come back into range, so chasing someone at the edge of your range no longer makes it jump forward and back. Opening the map again after a player walked off shows them where they are, not where they were. Changing dimension or teleporting still jumps. The head floating over a player you locked on to moves the same way, instead of jumping to each update when they are out of range.
- BlueMap is asked for its players every second rather than every two, as its own web map does, so a far head overshoots less when someone stops; and only while a map shows heads (the full-screen map, or a minimap with heads on), rather than all session.
- JourneyMap draws heads at their exact position rather than a whole block at a time, so someone running diagonally no longer moves in a staircase.
- Live updates: after the connection to BlueMap drops and comes back, or when BlueMap sends more changes at once than are taken, what is on screen is checked again (at most once in 30 seconds, like **Refresh**), so changes made meanwhile are not missed until the next routine check. BlueMap being down is not taken for a dropped connection.
- A tile with a live update waiting is checked at once when its saved copy is shown, rather than 10 seconds later.
- Preparing the map waits when BlueMap stops answering (after 5 failures in a row, 30 seconds, then longer each time, up to 5 minutes) instead of failing through every tile left, and carries on when it answers again. "Map ready" says how many tiles BlueMap did not give.
- The sea floor no longer loses a change BlueMap reports while that 3D tile is being downloaded.
- Zoomed far out, a BlueMap with a tile size that is not a multiple of its zoom steps no longer leaves out tiles that have something in them.
- BlueMap live event streams recover when `settings.json` fails transiently, ignore oversized keepalive comment lines without dropping the next tile update, and invalidate cached 3D sea-floor tiles on `lod 0` events.
- Detailed downloads only stop requesting 3D tiles after consecutive misses when no 3D tiles have been used yet, avoiding false stops across unrendered or ocean gaps.
- Xaero downloads outside ceiling dimensions skip scanning the map view, preventing spurious Nether-inside log messages in the Overworld.
- JourneyMap merges preserve BlueMap pixel ownership flags on already-matching tiles, and `TileStore` visible-refresh bounds expire cleanly after the refresh cooldown.
- **Refresh** and `/mapexposer refresh` download the tiles in view at the current zoom, including when zoomed far out.
- JourneyMap redraws terrain when a BlueMap picture changes, even when it covers the same area as before.
- A German translation of the setup line, the update notice and the minimap players setting.
- GitHub builds pin each action to an exact version, and tagged releases are drafted for review.
- The mod's icon shows in Mod Menu again: it was 254 by 256 pixels, and Mod Menu only takes a square icon.
- JourneyMap's biome highlight no longer flickers zoomed out over a big world: the regions on screen are kept, where before reading the ones around them pushed them out to be read again.
- Guessed biomes no longer all vanish once more than 512 regions were looked at: the ones not on screen are let go of instead, those with no guesses first.
- Biomes are guessed over the whole map in the background after joining, not only where you zoomed in, and guesses made before show at any zoom.
- JourneyMap's line under the mouse says "(guessed)" after a guessed biome, as Xaero's map does.
- JourneyMap's biome highlight tints the whole map zoomed far out: past the 1,024 regions nearest the middle, regions are kept at a cell per 16 blocks, so up to 8,192 more fit. Before, only the nearest were tinted, and the last zoom's leftover tint, drawn over the new one, hid it.
- JourneyMap's biome highlight is lighter on the game with many regions on screen: their files are looked at a few a tick, new guesses are found in memory, and a square is made again at most every second and a half while its regions come in.
- Xaero's biome highlight tints guessed biomes zoomed far out too: where Xaero has a region file but has not loaded it, it waited for Xaero's own biomes, which it never loads that far out, and left those regions bare. Regions past the nearest 1,024 get their guesses at a cell per 16 blocks, as on JourneyMap, for the tint and the line under the mouse.
- JourneyMap's line under the mouse names a guessed biome in regions far from the middle of the map too, where it named none.
- The sea floor no longer downloads the same 3D tile twice at once, which made Windows refuse one of the two writes (an AccessDeniedException in the log); a file someone is reading just then is tried again a few times. A tile whose water turned to land no longer keeps its old sea floor drawn over the land.
- Saving the settings kept only the Overworld's, Nether's and End's maps and terrain switches, dropping other mods' dimensions, and restarted the session when a season start set with `now` was left as shown.
- Setting a server up from the chat starts with Nether terrain off, as the settings screen does. **Ask again** asks about servers turned down on the next join in the same game, not only after a restart.
- Biome guesses: a restarting BlueMap, which answers "not found" for every tile, no longer passes for an empty map and wipes good guesses for good.
- Biomes are guessed only where BlueMap has something and your map has nothing. The background guessing after joining skips regions your map has a file for, and those past the world border (BlueMap's drawn border, else the game's); zoomed out, Xaero's regions are guessed only if its own map of them has gaps. A guess is made once, and again only where BlueMap had nothing when it was made: building changes BlueMap's picture, not the biomes.
- Land BlueMap renders while you play is guessed as soon as BlueMap is done with it, far off screen too, rather than on your next join: the mod keeps an index of the tiles BlueMap has, grown from its live updates and from the tile pictures it fetches (zoomed in or out, live updates or not), and guesses under a tile new to it, or at the edge of BlueMap's map, once BlueMap has stopped saving it for a minute. Rebuilt land changes nothing, and nothing is kept for empty land, so a world with no border costs no more.
- A region you have explored only partly, guessed while BlueMap had nothing over the rest, is guessed again as soon as BlueMap's picture of that part reaches the map, rather than on your next join.
- Before a download from BlueMap writes anything into Xaero's map or JourneyMap, it works out how much it may take on the drive, from what downloaded regions take (measured after each download on your own computer; your explored land holds more and is not counted, but its copy made before writing is). A large area picked or typed in counts only the regions BlueMap has anything in, and one typed as the whole world finds the world rather than saying BlueMap has nothing there. It asks in chat first, with that size and the room left, when the map has no world border, when BlueMap's map goes on further than it looked, when it is over 1 GB, or when it would leave the drive close to full. It does not start when it would leave the drive nearly full, and it stops if the drive fills up while it writes. Filling Bobby, Voxy or Distant Horizons from BlueMap now checks the drive's room too.
- The settings' **Stop download** button stops only a download from BlueMap; while a clear, an import, a restore or a whole-map copy holds the map it says so instead. A server address given to two server entries is pointed out, as only the first is ever used. A save that cannot write the settings file says so in chat.
- A tile that BlueMap updates live no longer blinks on Xaero's maps: the old picture stays until the new one is ready to draw.
- Live updates download a tile again at most once in 10 seconds, and start at most 8 downloads a second, so a busy area doesn't send a stream of requests to the server.
- Detailed downloads that hit 3 failures in a row use Standard for 30 seconds, then try again (waiting longer each time, up to 5 minutes), rather than staying on Standard for the rest of the download.
- Detailed downloads count only water as water again: a modded block with "water" in its name (such as a water wheel) is land.
- Find it only looks for `map.` and `bluemap.` beside the server's own name when that name starts the way owners name a server on their own domain: `play.`, `mc.`, `minecraft.`, `join.`, `smp.`, `java.`, `hub.`, `lobby.` or `survival.` (a number after it, such as `mc2.`, is fine in a name you type). A server on a host's address (`myserver.somehost.net`, `srv1.somehost.net`) no longer has the host's own website asked.
- Find it checks the BlueMap it found against that map's own player list: if it lists players but not you (on shared hosting, the port next door may be another customer's server), it says so and asks you to check it in your browser before linking. Not checked while you are invisible, spectating or sneaking, when BlueMap may leave you off its list anyway.
- JourneyMap's line under the mouse on another dimension's map reads the biomes as the last tick left them, not while the map is changing them, which could blank it for a moment.
- The update notice isn't shown if Tell me about updates was turned off after the game started, or if the new version has no jar for your Minecraft version.
- A region's copy made before a download or clear writes into it goes in whole or not at all, so a copy cut short (the game killed, the drive full) is never kept as the original.
- Far terrain fill: a 3D tile BlueMap failed to give is asked for again by the next piece, rather than leaving the same hole in every piece that uses it.
- JourneyMap: a region it holds open and will not take BlueMap's picture for is listed as kept open, rather than left out without a word.
- Biome guesses of land BlueMap renders while you play fetch each tile once, not once per region under it, and stop after 5 failed tries rather than trying every minute all session.
- The sea floor no longer downloads a 3D tile a second time when asked for just as the first download ends. A sea floor turned off and on again draws no old floor where BlueMap changed meanwhile.
- Downloads, clears and added terrain files end the same way on Xaero's map and JourneyMap: one line in chat with the time taken, the chunks changed (new and updated, or cleared) and the regions they are in, the regions skipped, and **[Undo]** when anything was changed (one that changed nothing offers none, and leaves what you could redo alone; one that only skipped regions no longer says your map already matches). The same line stays on the map's status line for 20 seconds, or a minute if it failed. The jobs have the same names on both maps (Download from BlueMap, Adding X's map, Clearing ...), and how far they have got shows above the hotbar at the same moments, also while finding the regions or waiting for your answer; a pause is said there once, not every 2 seconds.
- JourneyMap: a region whose copy or file cannot be written is listed as skipped with the reason, as on Xaero's map, rather than left out without a word. An error while writing stops the job instead of the game, once the regions being written are done. Stopping an edit stops it after the region it is on, as on Xaero's map, rather than after the few lined up behind it. BlueMap having nothing in the area picked is said before anything starts.
- Xaero's map: a region of a terrain file that cannot be read is listed as skipped with the reason, as on JourneyMap, rather than counted in a note.
- On both maps, Download and Clear wait while a restore, a whole-map copy or another job holds the map: greyed out with the reason on Xaero's map, left out of JourneyMap's menu, and the settings' Download button and `/mapexposer season set` say what holds it.
- JourneyMap: **Clear past border…** is offered, and `/mapexposer clear border` works, on a server without BlueMap too, as on Xaero's map (the game's world border, or one given by hand).
- Clearing asks the same question on Xaero's map and JourneyMap.
- JourneyMap: saving a terrain file says how far it has got above the hotbar and on the map's line, and its result stays on the map's line for a while, as on Xaero's map.
- **Stop saving** says one line, the same on both maps and from `/mapexposer terrain cancel`: the file is dropped at once, with nothing more said later.
- `/mapexposer backup`, `restore`, `undo` and `redo` refused while the map is busy say what holds it (a job, a restore or a copy), in the same words on both maps.
- `/mapexposer backup` reads the same on both maps: "Copying 40 regions of the Overworld…" as it starts, then "Copied 40 regions of the Overworld as …".
- JourneyMap: Download BlueMap… and Clear … from the right-click menu of another dimension's map work on that dimension, as on Xaero's map. The download went into your own dimension, and the clear's button always refused, as the map goes back to your dimension when it closes for chat.
- JourneyMap: a shared waypoint sent without a height goes in at sea level, as JourneyMap's other waypoints with no known height do, rather than at whatever height the sender's map had stored.
- Why nothing of BlueMap is drawn (in `/mapexposer` and the settings) is worded the same on Xaero's map and JourneyMap. JourneyMap no longer tells you to switch to the cave map while it is still checking whether a Nether map shows the roof or the inside.
- The note that caves hide BlueMap's terrain no longer shows on Xaero's map in a dimension BlueMap does not map, as on JourneyMap.
- JourneyMap: an error drawing BlueMap's terrain or the biome tint is told once in chat and listed in `/mapexposer`, as on Xaero's map, and turns off BlueMap's pictures on JourneyMap's maps until you rejoin; with Xaero's map installed too, Xaero's keep theirs.
- The map's right-click menu, and a marker's or player's, are the same on both maps: Highlight <biome> and Clear biome highlights are on Xaero's menu too, the line at the top of Xaero's map lists the biomes highlighted, and `/mapexposer biome` works on both.
- Share waypoints… opens the picker on both maps, even with no waypoints where you are (it goes on to the other dimensions), and is greyed out on Xaero's map, left out on JourneyMap's, while a share is sending.
- Lock on works on Xaero's map without a BlueMap server, for Sky's Map Sync's players, as on JourneyMap.
- Save as waypoint and Set temporary waypoint on a marker save into the marker's own dimension from anywhere, on both maps; Xaero's no longer asks you to go there first.
- Go to from the player list on JourneyMap zooms in and outlines the player's head in a moving rainbow, as on Xaero's map.
- The map bar on JourneyMap lists the biomes your game version does not know, as on Xaero's map.
- Xaero's map: an error drawing the biome tint is told once in chat and listed in `/mapexposer`, as on JourneyMap, and turns off only the map it happened on until you rejoin, instead of quietly clearing your picked biomes.
- A tile cache Clear that could not delete everything keeps its reason on the settings line instead of having it replaced by the size, and the line of highlighted biomes at the top of the map is cut to fit ("and 3 more") rather than running off the screen.
- Biomes are guessed in the overworld while your map is in cave mode too; they waited until you left cave mode.
- A map in a server's setup that its BlueMap does not have (such as an End map BlueMap never drew) is left out and named, rather than stopping every map from being prepared.
- Biomes on screen are guessed several times faster over the internet: the BlueMap tiles a region needs are loaded at once, not one after another.
- The sea floor gives up on a 3D tile too big to download for the rest of the session, and says so once, rather than downloading it again every two minutes.
- Far terrain fill: the size it shows counts only the 3D tiles over land BlueMap has drawn, priced from tiles spread over the whole area rather than the big ones by your builds (a 4,000-block fill once said 242 GB). BlueMap's 3D tiles are no longer kept on disk for a week: a few thousand blocks of them come to several GB, more than Bobby, Voxy or Distant Horizons keep of the same land. The old week's tiles are deleted when you join. A fill stops by itself if the drive fills.
- A biome a download guessed is now marked "(guessed)" on both maps, Xaero's and JourneyMap's, until you go there yourself, also where it put in Plains, Ocean or the like for want of a guess. It was written into the map like a biome you had seen and named as one. Areas downloaded before this version stay unmarked. A download's biomes are still passed on by Map Sync and shared map files as they are; a shared map file's biomes take the mark off where it writes. The terrain fill's chunks in Bobby are marked too (their biomes are guessed the same way), and a chunk Bobby shows from its store no longer counts as you having been there. The fill no longer writes into Bobby where you have been, so your map keeps the biomes you saw; Bobby fills in those chunks the next time you go there.
- BlueMap's 3D tiles and texture list are asked for gzipped, as BlueMap keeps them: a server or proxy that unpacked them sent about ten times the bytes, for the sea floor, Detailed downloads and far terrain fill.
- Far terrain fill: if BlueMap stops answering part way (a restart, a dropped connection), the fill waits up to a minute for it, then carries on; if it does not come back, the fill stops and says to run it again (a fill skips what is already filled). Tiles that could not be read say to run the fill again too.
- Far terrain fill: if BlueMap cannot be reached when you check, the button says so and asks again next time, rather than saying the map has no 3D terrain until you rejoin.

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
