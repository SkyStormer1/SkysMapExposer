<p align="center"><img src="src/main/resources/assets/skysmapexposer/icon.png" width="128" alt="Sky's Map Exposer icon"></p>

<h1 align="center">BlueMap Unlocked: Sky's Map Exposer</h1>

<p align="center">
A client-side Fabric mod for Minecraft 26.2, 26.3 and 26.4 that brings a server's <b>BlueMap</b> into
<b>Xaero's World Map</b>, <b>Xaero's Minimap</b> or <b>JourneyMap</b>, and more.
</p>

<p align="center">
  <a href="https://github.com/SkyStormer1/SkysMapExposer/releases/latest">
    <img alt="Download the latest version"
         src="https://img.shields.io/github/v/release/SkyStormer1/SkysMapExposer?style=for-the-badge&label=%E2%AC%87%20DOWNLOAD&labelColor=1f6feb&color=2ea043">
  </a>
</p>

<p align="center">
  <img alt="Minecraft 26.2, 26.3 and 26.4" src="https://img.shields.io/badge/Minecraft-26.2%20%7C%2026.3%20%7C%2026.4-blue?style=flat-square">
  <img alt="Fabric" src="https://img.shields.io/badge/Loader-Fabric-lightgrey?style=flat-square">
  <a href="LICENSE"><img alt="MIT licence" src="https://img.shields.io/badge/Licence-MIT-green?style=flat-square"></a>
  <a href="https://github.com/SkyStormer1/SkysMapExposer/releases"><img alt="Downloads" src="https://img.shields.io/github/downloads/SkyStormer1/SkysMapExposer/total?style=flat-square&label=downloads"></a>
</p>

![Xaero's World Map on its own, with black unexplored areas, next to the same map with Sky's Map Exposer: the gaps filled from BlueMap, a red world border, shop and banner markers, a hover label and a player's head](docs/world-map.png)

<sub>An unofficial, fan-made mod. Not made by, endorsed by or affiliated with the BlueMap, Xaero's Minimap / World Map or JourneyMap projects.</sub>

## What it does

- **Fills in your map.** Anywhere your map is blank shows BlueMap's terrain instead, including the
  gaps inside areas you explored. So does any part you haven't seen for a while (7 days by
  default) if BlueMap has a newer picture, and anything mapped before a date you choose, for a map
  left over from a previous season. While BlueMap's detailed pictures download, a blurry one
  from BlueMap's coarser tiles stands in, with a small spinner, so nothing waits on a blank map.
- **Finds biomes.** Search for a biome in the bar on the world map and click it: every place your
  map recorded it is tinted in the colour JourneyMap's biome map gives it, on the minimap too if you
  like, and in the overworld places you have never been are tinted by a guess from BlueMap's colours. Pick several to see them
  side by side.
- **Shows the world border and zones.** BlueMap's outlines are drawn on both maps in their own
  colours, and update when the server changes them.
- **Shows BlueMap's markers.** Shops, banners and the like appear as icons on the world map and
  minimap only, never floating in the world. Hover one for its name. Right-click it on the world
  map and choose **Save as waypoint** to turn it into an ordinary, permanent Xaero waypoint, or
  **Set temporary waypoint** for one that goes when you leave. With
  [Sky's Map Shapes](https://github.com/SkyStormer1/SkysMapShapes) installed, **Add shape here**
  draws a shape centred on it. The **Markers** switch in the bar on the world map hides or shows them all in one click.
- **Shows other players** on the world map and minimap of the dimension they are in, with their
  face. BlueMap knows where everyone is, so they stay on your minimap after they walk out of your
  render distance and Xaero's own radar loses them.
- **Locks on to a player.** Right-click someone and choose **Lock on**: their pin follows them
  wherever they go, and their head floats over them in the world like a waypoint, until you unlock
  them. The head hides itself the moment you can actually see the player.
- **Lists everyone online.** **List** in the bar on the world map opens a screen with search,
  distance and coordinates, a **Go to** that jumps the map to anyone, and **Lock**.
- **Copies coordinates.** Right-click anywhere on the world map, or any marker or player, and
  choose **Copy coordinates**. The dimension comes with them.
- **Keeps up live.** The BlueMap terrain you see refreshes as BlueMap finishes rendering changes,
  on Xaero's maps and JourneyMap. This uses BlueMap's web server on Folia and other platforms with
  `sse-enabled: true` in `webserver.conf`, the default since BlueMap 5.23. Scheduled checks still
  cover older versions, static sites and lost connections. By default, visible detail tiles up close
  come due for a check every 15 minutes. Whole downloads are spread out from day three to day four
  and a half. Markers are checked every 30 seconds, and players
  every second while a map shows their heads.
  [BlueMap 5.23 introduced live tile notifications](https://github.com/BlueMap-Minecraft/BlueMap/releases/tag/v5.23).
- **Downloads BlueMap into your own map, if you ask it to.** Write BlueMap's terrain into Xaero's
  map for good, so it stays after the mod is removed and shows everywhere Xaero's map does. See
  [Downloading into your own map](#downloading-into-your-own-map).
- **Shares your map with friends.** Send another player who has the mod some of your waypoints by
  private message, or save a piece of your map to a file they drop onto their game. See [Sharing with other players](#sharing-with-other-players).
- **Fills far terrain for Bobby, Voxy and Distant Horizons.** One button rebuilds the land around
  you from BlueMap's 3D map and hands it to whichever of them you have, so the far view isn't
  patchy where you've never been. See [Far terrain from BlueMap](#far-terrain-from-bluemap).
- **Clears out old map.** Take your map from a previous season, or everything past the world
  border, off your map in one go, with a backup to undo it. See
  [Seasons and clearing your map](#seasons-and-clearing-your-map).
- **Undoes any change to your map.** Every download, clear, restore and map shared with you ends
  with an **[Undo]** button in chat, and `/mapexposer undo` and `/mapexposer redo` step back and
  forward through them one at a time, as in any editor. See [Backups](#downloading-into-your-own-map).

Your own map is only changed when you download into it, clear part of it, add a friend's map file, turn on
**Sync world map files**, or play on a server that sends its own land (**Receive server terrain**, on by default). If none of that happened, remove the mod and Xaero's map is exactly as it
was, and wherever you go, Xaero maps the area again and your own map takes over from BlueMap.

<p align="center"><img src="docs/backfill.png" width="560" alt="One island on Xaero's World Map, labelled: the top part, where Xaero's map is blank or old, is BlueMap's backfill, and the bottom part, inside a red line, is Xaero's own render"></p>

![Xaero's World Map zoomed out over a whole server: BlueMap's terrain inside a red round world border, with hundreds of shop and banner markers and the map bar](docs/world-border.png)

## Installing

You need:

- Minecraft **26.2** (Fabric Loader 0.18.4 or newer), **26.3** (Fabric Loader 0.19.3 or newer) or **26.4** (Fabric Loader 0.20.0 or newer), with the jar made for it
- **Fabric API**, **Fabric Language Kotlin** and **Cloth Config** (the settings screen is built with it)
- One map mod: **Xaero's World Map** 1.46.1 (26.2), 1.47.0 (26.3) or 1.47.5 (26.4) or newer,
  or **JourneyMap** 6.0.10 or newer (6.0.12 on 26.4) ([what works with JourneyMap](#with-journeymap)).
  With both installed, Xaero's is used.
- Recommended with Xaero's: **Xaero's Minimap** (for the minimap and for saving waypoints)
- Recommended: **Mod Menu** (to open the settings from the Mods list)
- Voxy has no version for 26.4 yet, so nothing is saved to Voxy there; it works on 26.2 and 26.3

Then **[download the latest `.jar`](https://github.com/SkyStormer1/SkysMapExposer/releases/latest)**
and put it in your `mods` folder with the others.

## Setting up a server

When you join a server that isn't set up, one line in chat (once per game) offers three buttons:

- **Find it** looks for the server's BlueMap: links the server sends (Minecraft's server links), the
  ports next to the server's own, `map.` and `bluemap.` web addresses on its domain, `/map/` and
  `/bluemap/` paths, and BlueMap's usual ports 8100 and 8123. If it finds one, chat shows the full
  address, and **Connect** links the available Overworld, Nether and End maps. Nothing is checked
  until you press it, and private network addresses are only checked when the server itself is on one.
- **Set up** opens the settings for the server, for the manual setup below.
- **Not this server** stops the line for that server.

For a map it can't find, use the manual setup.

1. **Find the server's BlueMap.** It is a website, usually linked from the server's Discord or
   website, and often at the server's address on port 8100. Open it in your browser and copy the
   address from the address bar, for example `http://play.example.com:8100/`.
2. **Join the server**, then open the settings: press Esc, click **Mods**, find
   **Sky's Map Exposer** and click the cog.
3. The screen opens on the **Servers** tab, at the server you are on, with **Server address**
   already filled in. Paste the address from step 1 into **BlueMap address**. When BlueMap runs on
   the server's own address, its port alone is enough (`8100`, say): it becomes `http://<server>:8100/`.
4. Press **Find maps**: the line under it lists the maps that BlueMap has, and each dimension's box
   left blank is filled in with the map named for it. Fix any it got wrong. Leave a box blank to
   not use BlueMap there.
5. Press **Save & Quit**. Open the world map (M). Unexplored areas now show BlueMap's terrain.

![The settings screen's Servers and Live Map tabs, with play.example.com set up and its BlueMap at http://play.example.com:8100/](docs/settings.png)

### The settings

The settings are on seven tabs, with a search box at the top. Each tab says in a line what it is for, and its settings are in groups that fold away. Hover over a setting in the game for
an explanation; **Reset** beside it puts it back as the mod comes.

**Servers**: every server you have set up, each in a group that folds away, and an **Add a server** group.
A server with several worlds behind one address has a group for each other world, once you are in it. No BlueMap
is used there until you set its maps: a line in chat says so when you come to it. The worlds are told apart as your
map mod does it. Xaero's keeps one map for the whole server until you change **Map Selection** on its world map;
JourneyMap needs its setting for the world's seed, which does nothing on Minecraft 26.4, or a server that sends it an id.
Where Bobby, Voxy or Distant Horizons keeps the land of several worlds in one place, as on Minecraft 26.4, nothing is
filled into it outside the main world.

| Setting | What it does |
|:--|:--|
| **Server address** | Every name you join this server by, separated by commas, e.g. `play.example.com, 203.0.113.7`. |
| **BlueMap address** | The web page of the server's BlueMap. |
| **Maps on this BlueMap: Find maps** | Asks the BlueMap which maps it has, and fills each empty map box with the one named for that dimension. |
| **Overworld / Nether / End map** | Which BlueMap map to use for each dimension (BlueMap names them `world`, `nether` and `end` unless the server changed them). |
| **Overworld / Nether / End terrain** | Switches that dimension's *terrain*. Borders, markers and players still show with terrain off. |
| **Cover map before** | Your overworld map from before this date and time (`yyyy-MM-dd HH:mm`) is covered by BlueMap however recent it is. Useful when a new season starts on a new world. **New season: Cover until now** fills in the current time. Leave blank for never. |
| **Use server data on my maps** | Whether the land this server sends goes on your maps. Switch it off if the server's rules don't allow it. If the server itself says no, that always counts, and a line below says so. This is only about land: players the server sends are still shown. |
| **Remove server** | Forgets the server when you save. |

**Live Map**: what is drawn over the maps. Your own map files are not changed.

| Setting | What it does |
|:--|:--|
| **Show BlueMap terrain / Show BlueMap markers / Show borders & zones** | Switch each part on or off, for every server. |
| **Replace explored after (days)** | How old your own map must be before BlueMap's newer picture replaces it. |
| **Always show BlueMap on top** | Draws BlueMap's terrain over your map wherever it has any, even where you explored recently. Your map itself is not changed. |
| **Biome highlight on minimap** | The biomes picked in the bar are tinted on the minimap as well as the world map. |
| **Filter minimap markers** | **Find markers** hides what does not match on the minimap too, not only on the full map. |
| **Show Nether/Overworld XZ** | Under the coordinates of the block under the mouse, the same block in the other dimension; see [Looking at another dimension](#looking-at-another-dimension). |
| **Show arrow across dimensions** | Your arrow on the Nether's world map while you are in the Overworld, and the other way round, where you are in that dimension's terms. Never on the End's map. |
| **Match waypoints to map** | The world map shows the waypoints of the dimension it is showing, not the one you are in; see [Looking at another dimension](#looking-at-another-dimension). Xaero's only. |
| **Refresh markers** | How often BlueMap's markers and outlines are read again (every 30 seconds as the mod comes). |
| **Sea floor detail** (experimental) | **Flat blue** as the mod comes; **3D sea floor** draws the sea bed under the water from BlueMap's 3D tiles on the world map close up, shaded like Xaero's water. |
| **Icon Sizes & Range** | How big BlueMap's markers are drawn on the world map and on the minimap, and how far away they show on the minimap. |
| **Map Bar & Panels** | How many biome rows the bar lists before it scrolls, how big the bar is drawn, and the biggest the map's panels may be made. |
| **Right-click menu layout: Edit…** | Lays the map's right-click menu out your way; see [The right-click menu](#the-right-click-menu). |

**Players**

| Setting | What it does |
|:--|:--|
| **Show other players** | Shows other players, for every server: from the server itself where it sends them (Voxy Server Side), and from BlueMap. |
| **Heads on minimap** | Whether the minimap shows BlueMap's players with their heads. Near you they take the radar's place, so nobody is drawn twice. Off leaves players to the minimap's own radar. |
| **Far player movement** (experimental) | How the heads of players far away move: **Smooth (exact)**, a couple of seconds behind, **Predicted**, where they most likely are now, or **Jump**, jumping from one position to the next. |
| **Share my position** | Whether a server with Voxy Server Side may show other players where you are. On as the mod comes; turn it off to ask the server not to. |
| **World map head size / Minimap head size** | How big players' heads are drawn, each on its own. **World map head size** also sizes the head over a player you've locked on to, which stays the same size on screen at any GUI scale. |
| **Online player list: Open…** | Opens the player list. |
| **Trusted Pings** | Shows the spots players you trust ping; see [Pinging a spot](#pinging-a-spot). |
| **Ping sound / Ping volume** | A bell when a ping from someone you trust arrives, and how loud. Off, the beam still flashes and chat still says so. |
| **Ping beam duration** | How long a ping's beam flashes before it goes (6 seconds as the mod comes). |
| **Double-press ping up close** | While a block, a creature or a Litematica schematic block is within reach, the ping key pings only on a double press, so it can share the middle mouse button with pick block. |

**Downloads**: BlueMap written into your own map.

| Setting | What it does |
|:--|:--|
| **Start / Stop download: Download…** | Downloads BlueMap into your own map; see [Downloading into your own map](#downloading-into-your-own-map). While a download runs, this button stops it. |
| **Terrain detail** (experimental) | **Standard** uses BlueMap's flat pictures, **Detailed water** the 3D tiles for water only, and **Detailed** the 3D tiles for more; see [Downloading into your own map](#downloading-into-your-own-map). |
| **JourneyMap style** (experimental) | How land downloaded into JourneyMap looks: **Like explored** like ground you explored yourself, **BlueMap shaded** and **BlueMap flat** with BlueMap's own shading. **BlueMap shaded** adds shadows, the shape of the sea floor and lamplight at night to **Detailed**. |
| **Guess missing biomes** | Guesses the biome of places you have never been from BlueMap's colours: downloads use it so grass, leaves and water come out the right shade, and the biome finder and the line under the mouse use it where BlueMap's terrain shows. JourneyMap's Biome map shows the guesses where it has nothing. Overworld only. |

**Far Terrain**: what goes into Bobby, Voxy and Distant Horizons, and live sync. All of it is experimental, and may get you warned, muted or kicked on some servers, so use it where you know the rules.

| Setting | What it does |
|:--|:--|
| **Target LOD mods** | A tick each for Bobby, Voxy and Distant Horizons, in any mix. It goes for land from the server, live sync and the fill. Unticking one writes nothing new there and deletes nothing. |
| **Currently Active Sources** | Where far terrain, your map, biomes and players come from at the moment, and why if it is not the server. |
| **1. Server Terrain (Voxy Server Side)** | On servers with Voxy Server Side (LOD Server Support), saves the server's real land to the far terrain mods you ticked, and to your own map. On as the mod comes, and after updating. You don't need that mod yourself. **Request distance** sets how many chunks around you to ask for; all the way right is as far as the server sends, and a line below says how far that is. In the Nether it goes on the cave layer your map shows, and the chunks are kept in this mod's folder (256 MB at most) to draw the other layers from as you climb. To keep the land off your map, use **Use server data on my maps** on the Servers tab. |
| **2. Automatic Live Sync (BlueMap)** | **Sync far-terrain mods** keeps the far terrain in all the mods you ticked up to date from BlueMap. In Voxy it adds new terrain too (3D nearby, horizon farther out). **Sync world map files** keeps Xaero's World Map or JourneyMap updated: it replaces ground that came from BlueMap (downloads made with 1.11.0 or later included) or is from before your **Cover map before** date, leaves ground you explored or got from a friend alone unless **Overwrite explored ground** is on, and copies each region before first changing it. In Bobby and Distant Horizons, live sync keeps the far terrain this mod filled in there up to date, changes made while you were offline included: only ground it filled itself is rebuilt (ground older versions filled into Bobby from its next change on; for Distant Horizons, ground filled since 1.13, and not on servers that run Distant Horizons themselves), never what you explored, and nothing new is filled. They need BlueMap's 3D tiles. **Sync radius** sets the range or **Whole map**. |
| **3. One-Time Fill (BlueMap)** | Fills Bobby's, Voxy's or Distant Horizons' far terrain with **Data source** (**Hybrid (3D near + flat far)**, **Surface**, or **3D models**) and **Fill radius**, up to **Whole map**; see [Far terrain from BlueMap](#far-terrain-from-bluemap). |

**Storage**: the disk space and video memory the mod uses, and preparing the map. At the top is how much room your disk has left.

| Setting | What it does |
|:--|:--|
| **Disk cache limit** | How much disk space each server's tile cache may use (2 GB as the mod comes, or no limit). Past it, the tiles changed longest ago go when you join. |
| **Clear disk cache: Clear** | Deletes this server's BlueMap tiles kept on disk; they download again as needed. The tab also shows how much the cache takes, here and for all servers, and the video memory tiles hold. Your own map is not touched. |
| **Back up before edits** | What is copied before a download, a clear or a friend's map file changes your map: **Explored land** (as the mod comes: areas with land you were in, or that a friend explored), **All land** (every area that is changed) or **None** (it can't be undone). Live sync and land from the server always copy at least explored land. |
| **Backup size limit** | How much room the copies of your map may take for each server (1 GB as the mod comes). The oldest go first; see [Downloading into your own map](#downloading-into-your-own-map). |
| **Max VRAM for tiles** | How much video memory BlueMap's tiles may hold (256 MB as the mod comes). Past it, tiles are drawn coarser rather than dropped. |
| **Auto-preload on join** | After you join, downloads every tile BlueMap has, a few a second, and makes it ready to draw, so the map is ready before you open it. On as the mod comes. It starts from the middle of the map and works outwards, the dimension you are in first; tiles you are looking at always come first, and it pauses while the game is busy. How far it has got shows at the top of the world map. |
| **Preload speed** | The most tiles preparing downloads a second (4 as the mod comes). |
| **Manual preload: Prepare now** | Goes over the map again, or stops (`/mapexposer prepare` and `/mapexposer prepare cancel` too). |
| **Check visible tiles** | How often a tile on screen is asked whether it changed (every 15 minutes as the mod comes). It is downloaded only if it has. |
| **Force full re-download** | How often each tile is downloaded whole, even if BlueMap says it has not changed: 4 hours to a week, or off. Every 3 days as the mod comes. |

**Chat**: the lines the mod adds to chat and above the hotbar.

| Setting | What it does |
|:--|:--|
| **Clickable positions** | Positions written in chat can be clicked to see them on Xaero's world map, with **[+]** to save them; see [Copying coordinates](#copying-coordinates). |
| **Cave mode notice** | Says why BlueMap's terrain was missing while the map showed caves, once a visit. |
| **Progress above the hotbar** | How downloads and clears are going, while the map is closed. |
| **Progress bar at the top** | A bar at the top of the screen while a download, a far terrain fill or preparing the map runs. |
| **Tell me about updates** | Once each time the game starts, asks GitHub whether a newer version is out, and says so in chat with a link. Nothing is downloaded. |
| **Ask to set up servers** | Joining a server that is not set up yet says so in chat, with a **Set up** button. **Ask again** asks once more on the servers you turned down. |

**Save & Quit** saves once everything checks out: a server without a BlueMap address or a mistyped
season date turns red, and nothing is saved until it is fixed. **Cancel** leaves without saving,
asking first if anything was changed. Only changing the server you are on starts the map over;
everything else takes effect as it is.

**The nether:** many servers render their nether BlueMap from above the roof, which looks nothing
like Xaero's nether map. So nether terrain starts **OFF**. Its world border, markers and players
still show. Switch it on if your server's nether map shows the inside.

## The bar on the world map

A small see-through panel on the world map holds the mod's switches and the biome finder.

![Xaero's World Map over a server's spawn town filled in from BlueMap, with the bar's biome finder showing Forest and Plains picked and tinted yellow and red, shop markers and a player's head](docs/xaero-map.png)

- **Terrain / Markers / Borders / Players** switch each part on or off, as the settings do.
  **Minimap** (only with Xaero's Minimap) chooses whether picked biomes are tinted there too.
  **List** opens the player list, and **Settings** the settings.
- **Refresh** downloads the BlueMap tiles in view again at the current zoom, including the coarse
  tiles when zoomed out. It can be used once every 30 seconds. To refresh the whole BlueMap overlay
  across the server's linked dimensions, use `/mapexposer refresh all`. It runs in the background at
  the map preparation rate, with progress at the top of the world map. `/mapexposer refresh cancel`
  stops it.
- **The biome finder** lists the biomes of the dimension the map is showing. Type to search and
  click a biome to tint it; click again to stop, or **Clear** to stop them all. Each has the colour
  JourneyMap's biome map gives it, so some share one (forest and flower forest do). The tint shows
  wherever Xaero recorded that biome. In the overworld, where you have never been and BlueMap's
  terrain shows, it shows the biome guessed from BlueMap's colours, as a download guesses it, and the
  line under the mouse names it "(guessed)". Guesses are made in the background: first where you
  look, then over the whole of BlueMap's map after you join (while it is being prepared). They are
  kept in this mod's folder, show at any zoom, and are never written into Xaero's map or sent to
  anyone.
- **Moving and folding:** drag the title to move the bar, click it to fold the bar down to its
  title.
- **Sizing:** drag the bottom edge for more or fewer lines, the right edge to widen it, and the
  bottom-right corner to make everything bigger (only when you drag right and down together).
  The list scrolls with the mouse wheel, or drag its scroll bar.

Nothing is ever pushed off screen, and everything is remembered. `panelMaxScale` in
`config/skysmapexposer.json` sets how big the corner may make it (2 by default).

## Finding markers and waypoints

**Find markers** is a panel docked under the bar, on Xaero's and JourneyMap's maps alike. Click its
title to open it. It shows only what you ask for and leaves the rest off the map:

- **Search** finds any part of a name, a waypoint set or a coordinate, in upper or lower case, and
  several words in any order.
- **Shops**, **Banners**, **Other** (BlueMap's other markers), **Waypoints**, **Temp** and **Deaths**
  pick types. Below them are the colors, of banners and of waypoints.
- **Any distance** steps through how far from you. **Not saved** shows markers you have no waypoint
  at. **Sets** lists your waypoint sets (JourneyMap calls them groups) to pick from.
- **Minimap** decides whether the minimap is filtered too. Waypoint beams in the world are not.

Picks in the same row add up (red or pink); different rows narrow it down (red *and* a banner). The
title turns yellow and counts what matches while a filter is on, and **Clear** takes it off. It is
not kept after you leave the world. Click a line to show it on the map.

**List** opens the same thing as a screen, with **Go to**, **Save** (as a waypoint) and **Copy**,
for this dimension or all of them, sorted by distance, name, color or type. **Each one** /
**Grouped** shows markers with the same name one by one or as one line; many bases put the same
banner at each corner.

## Markers on the minimap

The minimap only shows BlueMap markers near you, so a busy server doesn't crowd its edge. The
world map always shows every marker.

![A minimap crowded with every marker at full size, next to one showing only nearby markers, smaller the further away they are](docs/minimap-edge.png)

## Saving a marker as a waypoint

On the world map, hover over a BlueMap marker to see its name, right-click it, and choose
**Save as waypoint**. It becomes a normal Xaero waypoint in your current waypoint set, with its
name, initials and colour, and stays even if the marker is later removed from BlueMap. Waypoints
are saved to the dimension you are standing in, so the world map must be showing that dimension.

**Set temporary waypoint** puts one of Xaero's own temporary waypoints on the marker instead, the
same as Xaero's "Set Temporary Waypoint": handy for walking to a shop, and gone when you leave.

![Two of Xaero's right-click menus, with what Map Exposer adds boxed in green: all of a BlueMap shop marker's menu (Save as waypoint, Set temporary waypoint, Copy coordinates, Share…), and on the map's own menu Ping here, Players…, BlueMap, More and Edit menu…](docs/menus.png)

## The right-click menu

The mod adds its own entries to the map's right-click menu: **Ping here**, **Players…**, and groups
of entries such as **Waypoints**, **BlueMap** and **More**. **Edit menu…** at the bottom of the
menu, or **Right-click menu layout: Edit…** on the settings' Live Map tab, lays it out your way, one layout for
Xaero's map and one for JourneyMap:

- the lines at the top of the menu (title, chunk, coordinates and distance) switch on or off;
- every entry can be moved up or down, put in a group of your own (**+ New group**), or hidden with
  **Hide**. Hidden entries are still there under **More**, which is laid out the same way and left
  off the menu while it is empty;
- **Reset to default** puts the menu back as the mod first laid it out.

Every change is saved at once and shows the next time the menu opens.

![The right-click menu editor for Xaero's World Map: switches for the title, chunk, coordinates and distance lines, and the menu's entries in order, each with buttons to move it, group it or hide it](docs/edit-menu.png)

## Players

Xaero and JourneyMap show all other players BlueMap reports for the displayed dimension, including
sneaking players and players beyond render distance, with the head images BlueMap serves. Near you,
a head moves with the game's own position for that player, as quickly as the map's radar, and takes
the radar's place, so nobody is drawn twice. Further away, heads glide between BlueMap's updates
instead of jumping. Players BlueMap doesn't list keep the radar's own icon. **Heads on minimap**
switches heads on the minimap.

### Locking on

Right-click a player on the world map and choose **Lock on**. From then on:

- their pin keeps following them on both maps, and is pinned to the edge of the minimap when they
  are off it, the way a waypoint is;
- their head floats over them in the world, with their name and how far away they are, whenever you
  look their way;
- that head disappears as soon as you can genuinely see the player: loaded, visible and with
  nothing between you. Behind a hill, through a wall, or far out of render distance, it stays.

Locks are remembered per server, so they survive relogging. Right-click them again to unlock, or
use **Unlock all** in the player list.

![A locked-on player's head floating in the sky over where they are, 260 metres away, labelled with their name and distance](docs/locked-on.png)

### The player list

Open it with **List** in the bar on the world map, from the map's
right-click menu, from **Online player list: Open…** in the settings, or with `/mapexposer players`.
Search by name, switch between your dimension and all of them, and for anyone: **Go to** (jumps the
world map to them), **Lock** / **Unlock**, and **Trust** and **Ping** (see
[Pinging a spot](#pinging-a-spot)). Locked players sort to the top, then the nearest.

![The player list: two players with their coordinates and distance, and Go to, Trust, Ping and Lock buttons; the first is trusted, sent pings and locked on](docs/player-list.png)

**Go to** works across dimensions: for someone in the Nether while your map is showing the
Overworld, the map switches to the Nether to show them, and switches back to what it was on as soon
as you leave the map.

## Looking at another dimension

Under the coordinates of the block under your mouse, the world map also shows the same spot in the
other dimension: the Overworld's coordinates while you look at the Nether, and the Nether's while
you look at the Overworld. **Show Nether/Overworld XZ** in the settings switches it off.

The world map can be switched to a dimension you are not standing in. Xaero draws your own arrow,
your own waypoints and the entities around you there anyway, converted into that dimension's
coordinates — which is useful for lining a Nether tunnel up with the Overworld, and confusing the
rest of the time, because none of it is where it appears to be. While the map is showing somewhere
you are not, this mod:

- hides your player arrow and the entity radar, leaving your own dimension's map untouched;
- starts you at 0, 0 rather than eight times further out on chunks nobody has mapped;
- switches on Xaero's own "only display current map waypoints" the first time you join a world, so
  the waypoints change with the dimension. It is only ever turned on, never off — undo it from the
  toggle in the world map's waypoint menu, or set `matchWaypointsToDimension` to `false` in
  `config/skysmapexposer.json` to stop the mod touching it.

## Downloading into your own map

Live updates and refresh commands update the BlueMap overlay and its tile cache. Use **Download**
to write BlueMap's terrain into your own map files, so it becomes part of your map. Downloaded
terrain stays in those files until you explore, edit or download that area again.

**Starting one**, for the dimension the world map is showing:

- **A selection:** on the world map, hold the right mouse button and drag over the chunks you want,
  then choose **Download** from the menu. A single right-click picks the chunk under the mouse.
- **Everything:** the **Download…** button in the settings, then **Unexplored only** (fills in chunks
  you have never mapped and leaves everything you explored as it is) or **Everything** (also
  updates what you mapped wherever BlueMap shows something different).
- Or type `/mapexposer download all`, `/mapexposer download unexplored`, or
  `/mapexposer download cancel`.
- Before writing, a download works out how much room it may take on your drive. It asks in chat first when the map has no world border, goes further than it looked, is over 1 GB, or would leave the drive close to full; it does not start when the drive has too little room.

You can close the map and keep playing while it runs; its progress shows at the top of the world
map and in the action bar.

**Terrain detail** on the settings' **Downloads** tab applies to both Xaero and JourneyMap.
**Standard** uses BlueMap's flat pictures. **Detailed** also reads its 3D tiles for surface colours,
lighting, and details such as water depth where the map format can show them. The 3D tiles use more
bandwidth and take longer to read, especially for a whole map. Where they are unavailable or can't
be read, the download uses Standard and says so when it finishes. **Detailed water** reads the 3D tiles
for water alone (its depth and the sea floor, and on Xaero's map seagrass and kelp) and leaves land to Standard. The quality only changes what is
written into your map: BlueMap's terrain shown under unexplored areas always uses its flat pictures.

**JourneyMap style**, under it, is for downloads into JourneyMap, which keeps finished pictures.
**Like explored** (the default) has JourneyMap paint the downloaded land itself, day and night, so it looks like
ground you explored, at every quality. Water, which JourneyMap draws one flat blue, keeps the colours of the
download quality: BlueMap's own with Standard, the 3D tiles' with **Detailed water** and **Detailed**.
**BlueMap shaded** and **BlueMap flat** keep BlueMap's own shading for land too; for a Detailed download, **BlueMap shaded** adds
the shadows of trees, cliffs and roofs, the shape of the sea floor, and warm lamplight on the night map.
Download an area again to change its look. Xaero's map draws its own shading, so this does not change it.

**What gets written.** With Standard, BlueMap supplies a finished picture. Xaero stores a block, a height and
a biome for every spot and draws the picture itself. So each spot gets the block Xaero draws
closest to BlueMap's colour, BlueMap's height, and water as deep as BlueMap's colour suggests. The
biome is the one your map recorded, or else a guess from the colours around it (right about three
times in four in the overworld; set `guessBiomes` to `false` in `config/skysmapexposer.json` for a
plain placeholder). It looks like BlueMap, but the blocks are stand-ins: hovering a spot on the map
may name a block that is not really there. Where BlueMap has nothing, nothing is written, and
anything of yours that already looks like BlueMap is left exactly as it was.

**Backups.** Each region of your map (512 × 512 blocks) with land you were in, or that a friend
explored, is copied just before a
download first changes it, into `skysmapexposer/<server>/backups/` in your game folder, one folder
per download. A region with only downloaded land, or land from the server, is not copied: undoing
clears what was added there, and you can download it again. Land from a friend's map file that your
friend had not explored, or from an older file that doesn't say, is not copied either: you are told
before a download, clear or another file goes over it, as undo can't bring it back and you would have
to add the file again. Land you were in is never cleared. Land
that nothing is known of may be from before you had this mod, so it counts as yours. Each folder
remembers which dimension, layer and map folder it came from, and goes back there whatever the
world map is showing.

That is how the mod comes. **Back up before edits** (settings, Storage) can also be **All land**, so
every region that is changed is copied, or **None**, which can't be undone. Chat says what is backed
up before a download from the right-click menu, a clear or a map file, with buttons to choose
otherwise for that one. Undo, redo and restore always copy what they change.

Downloads, clears and map files end with an **[Undo]** button. To undo:

- `/mapexposer backups` lists them, newest first;
- `/mapexposer undo` takes back the last change to your map, and `/mapexposer redo` puts it back
  again, one change at a time, as in any editor; each says what it would do first, with a button;
- `/mapexposer restore <name>` says what it would put back and where, with a **[Restore]** button
  to go ahead. `/mapexposer restore` on its own does that for the newest, and pressing Tab after
  `restore ` lists their names. Your map of those regions is copied aside first, so the end
  message offers **[Undo]**;
- `/mapexposer backup` copies the layer of the dimension the map is showing at any time, to go
  back to later, all of it. Xaero is asked to save what it has explored first.

**Backup size limit** (settings, Storage) is 1 GB for each server at first. Once a download is
done, the oldest copies go until the rest fits, a whole folder at a time, and that can be the newest
undo too. Copies from before there was a limit only go once you said so in chat. If a download's own copies may be
more than the limit, you are asked before it starts, as it can't be fully undone then. Live sync and
land from the server also copy land you or a friend explored before they change it. Once those copies
reach the limit, they leave that land alone until you join again.

Before land from the server first changes a chunk you visited in **Bobby**, that chunk is kept too,
in one folder for each dimension and day. `/mapexposer backups` lists it and `/mapexposer restore
<name>` puts it back. **Voxy** and **Distant Horizons** have no backups.

Copies made before 1.9.2 don't say where they came from: they are only put back by name, into the
map on screen. Restored regions keep their file dates and are read again as soon as you zoom in on
them. The ones right around you, which Xaero is busy mapping, show as restored once you move a few
regions away or after a restart.

## Far terrain from BlueMap

Bobby, Voxy and Distant Horizons can only show land you have loaded yourself, so the far view is
patchy wherever you have never been. BlueMap's 3D map has that land. On the **Far Terrain** tab,
**Run fill now** rebuilds the chunks around you from it and hands them to these mods:

- **Bobby** saves them as cached chunks, so they show inside your render distance where the server
  sends nothing.
- **Voxy** and **Distant Horizons** take them as far-away terrain. Voxy has no build for 26.4 yet,
  so on 26.4 only Bobby and Distant Horizons are filled.

**Target LOD mods** has a tick for each of the three you have installed, so you choose which
get filled. Pick the **Fill radius** (from 250 blocks around you up to **Whole map**, everything BlueMap has mapped) and press the button; the line under it
says how far it has got and how many chunks each mod was given. **Stop filling** stops it.

- **Only where they have nothing.** Each mod is asked whether it already has the chunk, and one it
  has is left alone. When you load a chunk for real, the real one replaces the filled one as usual.
- **Keeps what is underground.** Where Voxy holds ground you explored and BlueMap has something newer,
  only the blocks BlueMap shows differently are written. Caves, spawners, chests and everything else it
  cannot see stay as you saw them. From flat tiles, only columns that got higher or lower change.
- **Voxy Server Side.** On a server that sends chunks for Voxy itself, with its mod (Voxy Server Side, or LOD Server
  Support) installed on your side too, those go into Voxy as sent, but where the server hides ores, chests or whole
  pieces of ground you saw yourself, yours stay. Live sync and the fill leave such chunks alone unless BlueMap is newer.
- **What is newer than your visit.** By the date BlueMap's tiles carry. Its own web server sends none: then a change
  counts if BlueMap told of it after you left, or if its flat map looks different from when you were last there or
  later. It is written ten minutes after your visit at the earliest, as BlueMap can be that far behind. Changes under
  a roof made while you were offline cannot be found this way.
- **What it looks like.** Every face BlueMap draws belongs to one block, so the visible surface is
  rebuilt block by block: builds, trees, farms in the sky and the ground under them. Hidden ground
  is filled in below, water down to its floor, light is the light BlueMap shows, and biomes are
  guessed from the colour of grass, leaves and water. Stairs keep their default facing, and chests,
  signs and other block entities are left out. Caves BlueMap leaves out stay solid.
- **Light on memory and the server.** It works a few chunks at a time, nearest first, from where you
  are now as you move, so memory use stays the same however far you fill, and waits whenever a mod
  falls behind. When Minecraft gets close to running out of memory it slows down and warns you in
  chat, and when it is almost out it pauses until there is room; live sync does the same. Live sync
  also pauses while less than 1 GB is free on your drive. With Worldmap live sync on, the two take
  turns. BlueMap's 3D tiles
  are downloaded three at a time, since BlueMap usually runs on the game server, and not saved: a
  few thousand blocks of them come to several GB, more than the mods keep of the same land.
- **Asks first.** Before the fill starts it checks (with a few downloads) that BlueMap has 3D tiles where you are
  (a map the server draws flat only, as many do for the Nether, has none; the button then says so
  and stays greyed out for that map until you rejoin), then shows roughly how many tiles and
  megabytes the fill would download, and that it can't be undone: the mods keep the filled terrain
  until you visit those places yourself or clear their data for the server. **Start** or **Cancel**.
- **Carries on.** A tile that can't be downloaded or read is tried again up to three times over the
  next few minutes, and only then skipped and counted in the last line;
  only if every tile fails at the start does the fill stop. Going through a portal, it carries on
  in the dimension it started in for the mods that still can (Voxy usually), and says which
  dropped out (Bobby and Distant Horizons close a dimension's storage when you leave it).

## Sharing with other players

Right-click the world map for these. A player who also has the mod gets waypoints packed small by
private message, hidden from both chats: they are asked first, with one readable line. A player
who doesn't answer gets the waypoints as Xaero's own waypoint lines instead (up to 25), which
Xaero's Minimap, JourneyMap and Diorama all read and offer to add.

- **Share waypoints…**: tick some waypoints of the dimension you are in, then pick a player. An
  **[Add waypoints]** button adds them to their selected waypoint set (JourneyMap: its "Map Exposer"
  group), leaving out any they already have, and **[Go to]** opens their map on the first one (a single waypoint also gets **[Temp waypoint]**).
  **Share…** on one waypoint, marker or player does the
  same for that one, and either can go to **Everyone, in chat** as Xaero's waypoint lines.
- **Save terrain file**: drag over some chunks with the right mouse button, then choose it; after a
  plain right-click it saves all of this dimension's map instead. Every block of your map there,
  exactly as Xaero keeps it, is saved to a `.smemap` file in the `shared maps` folder of your game
  folder; a link in chat opens the folder. For each chunk the file says whether you were there or it
  was downloaded, so your friend's backups know what can't be downloaded again. It says when it
  was saved, but not when you were where. Send the file however you like. Whoever gets it drops it
  onto their game window, then chooses **[Add to unexplored only]** or **[Add all]**. Each of their
  regions is backed up first, the same as a download. In the Nether it saves and adds the cave layer
  the world map is showing, not the roof.
  Anything over 512 × 512 chunks asks first, saying how big the file may be and how much room the
  drive has; a save never starts without room for it, and stops (keeping nothing) if the drive fills
  up. While a save runs, the top of the map says how far it has got, and **Stop saving** takes the
  entry's place. `/mapexposer terrain save all` saves the whole map from chat. Files over 512 chunks
  a side need 1.10 or newer to open.

Messages go out slowly, well under a vanilla server's spam limit. Being muted, or a server without
`/msg`, stops sharing.
`/mapexposer share cancel` and `/mapexposer terrain cancel` stop a share or a save.

### Pinging a spot

Trust a player and you can show each other a spot, on this server only. Use **Trust** in the player
list, right-click them on the map, or `/mapexposer trust <player>`; `/mapexposer untrust <player>`
stops it. Both of you need to trust each other: trusting someone sends them a short note saying so
(and untrusting one taking it back), and your pings only ever go to players whose note you have.
Pings from anyone you don't trust are dropped unseen. Someone without the mod gets no pings at all;
the only thing they could ever see is that one note, if you choose to trust them.

Your pings go only to those you pick: **Ping** beside a trusted player in the player list, **Send my
pings** when you right-click them on the map, or `/mapexposer pingto add <player>`
(`/mapexposer pingto remove <player>` stops it, `/mapexposer pingto` lists them). Trusting someone
alone lets you see their pings without sending them yours.

To ping, right-click the world map and choose **Ping here**, press the ping key (unbound until you
pick one in Controls) to ping the block you are looking at, or use `/mapexposer ping <x> <z>`.

A beam flashes from the spot up into the sky, five times unless **Ping beam duration** in the settings says otherwise, and goes: on your screen, however far away it is, on the
world map and on the minimap, with the sender's head. An Overworld ping shows at the matching spot
when you are in the Nether, and the other way round. Chat keeps a line with an **[Add waypoint]**
button, a **[Temp waypoint]** button for a temporary one that goes when you leave, and a **[Go to]** button that opens the map on the spot (in its own dimension). The **Trusted Pings** setting turns them off. On servers where the game cannot check who sent a
private message (see [Privacy](#privacy)), a ping's chat line is marked "(unverified)" and it plays
no sound.

![A ping at night: a light blue beam rising into the sky from the spot, with the sender's head and distance at its foot, and the ping on the minimap](docs/ping.png)

Pings and trust notes are private messages, so server staff who can read private messages can read
them too. With a lot of trusted
players online the last gets it a few seconds after the first, to stay under the spam limit.

## Seasons and clearing your map

**A new season.** `/mapexposer season set <yyyy-MM-dd HH:mm>` (or a date alone, or `now`) sets when
the season began, for the dimension the world map is showing. Your map from before then counts as
never explored: downloads and maps shared with you write over it even with **Unexplored only**, and
it is left out of anything you share or save. `/mapexposer season` lists the dates and
`/mapexposer season remove` takes one away. The Overworld's is the same date as **Cover map
before** in the settings, and the other dimensions' cover your map the same way.

**Clearing.** Right-click the world map:

- **Clear old season…** takes your map from before the season began off the dimension the world map
  is showing.
- **Clear past border…** takes off everything wholly beyond the world border. It uses the border
  BlueMap draws (as a border plugin such as Chunky puts on it), so a round border works, and else the
  game's own world border. For a border neither shows, type
  `/mapexposer clear border <radius> [<centerX> <centerZ>]`.

Each says in chat what it would take off and waits for you to click **[Clear]**. Every region
with land you were in, or that a friend explored, is backed up just before it is changed, unless you
choose otherwise there, and an **[Undo]** button at the end puts those back. Land that was only downloaded you can download again. Zoomed
out, a cleared region may look blank until you zoom in on it once.

## Copying coordinates

Right-click anywhere on the world map for **Copy coordinates**, which puts
`[x:-350, y:72, z:200, dim:minecraft:overworld]` on your clipboard (a marker's or player's with
its name too). That is how JourneyMap writes a position in chat, so pasted in chat it is clickable
for players of either map: to show it on the map, or **[+]** to save it as a waypoint. Where the
map has not recorded a height, `y:64` stands in for it. The dimension comes with it, since the map
can be switched between dimensions.

## How "old" is decided

- **Your map:** from the moment the mod is installed, it records when each chunk was last loaded,
  which is when Xaero last redrew it. For areas mapped before that, the date of Xaero's own save
  file for that area is used.
- **BlueMap's map:** BlueMap does not say when it drew each part, so the mod dates each part by
  the first time it saw the current picture.

## Privacy

Everything stays on your computer. The mod only downloads from the BlueMap address you enter, and
sends nothing to the Minecraft server or anywhere else, with two exceptions. On a server that runs
Voxy Server Side (LOD Server Support), the mod greets the server, also with **Receive server terrain**
off, tells it whether it may show others where you are (**Share my position**), and with
**Receive server terrain** on asks for the land you do not have yet. The other is sharing: when you
share waypoints with a player or ping a spot, it goes to that player as private messages through
the server. Waypoints shared with you are only taken from a private message sent by the player they
name; on servers whose chat plugin delivers `/msg` as a server message, the game cannot check who
sent it, so the share is marked "(unverified)". Once each time the game starts, the mod asks GitHub
whether a newer version is out (**Tell me about updates** on the Chat tab turns this off). Its data is kept in `skysmapexposer/` in
your game folder, and its settings in `config/skysmapexposer.json`.

## With JourneyMap

Without Xaero's World Map, the mod works with JourneyMap instead, through JourneyMap's own plugin
API. It behaves as it does on Xaero's map wherever JourneyMap allows:

![JourneyMap's full-screen map filled in from BlueMap, with the bar, BlueMap's markers as coloured dots and players' heads](docs/journeymap.png)

- **Terrain:** BlueMap's terrain fills the full-screen map and the minimap wherever JourneyMap has
  nothing or your map is old, by the same rules as on Xaero's map, on the day map and, where
  BlueMap has it, the cave map. It updates as BlueMap renders changes. **Always show BlueMap on top**
  also shows it over recently explored areas.
- **The bar** ([as on Xaero's map](#the-bar-on-the-world-map)) sits on JourneyMap's full-screen
  map, with the same switches, Refresh, settings and biome finder.
- **Markers, players and pings** on the full-screen map and the minimap, with the same right-click
  menus (lock on, trust, save as waypoint, temporary waypoint, copy). A player you have locked on to
  and a ping are kept at the minimap's edge while they are off it.
- **Right-click on the map:** Copy coordinates, Ping here, Share waypoints…, a temporary waypoint
  in the other dimension, Players… and Download BlueMap…. The other dimension's coordinates of the
  block under the mouse show at the top, and a dimension button sits at the end of the top row; its
  picture is the dimension shown (a grass block, a nether portal, an eye of ender).
- **Picking an area** as on Xaero's map: drag with the right mouse button held. The chunks it covers
  are outlined, and the menu that opens when you let go saves or downloads just those; a plain
  right-click picks nothing, and the menu works on the whole map.
- **Waypoints** saved, shared and received go into JourneyMap's waypoints, in a "Map Exposer" group.
- **Downloading** writes BlueMap into JourneyMap's own map files, region by region, backing each
  one up first: Download BlueMap… on the right-click menu (the picked area, or the region clicked),
  `/mapexposer download unexplored|all|region <x> <z>|area <x1> <z1> <x2> <z2>` (add `all` to the
  last two to go over your own map too), and `/mapexposer undo` puts
  them back. Regions JourneyMap has open wait until it lets go of them. With the map closed, how far
  it has got shows on the action bar.
- **Seasons and clearing:** `/mapexposer clear oldseason` and `/mapexposer clear border`, on the layer
  the map shows, with the same backups and undo.
- **Biome highlight:** pick biomes in the bar, right-click the map to highlight the biome under the
  click, or `/mapexposer biome <name>` / `/mapexposer biome clear`; on the full-screen map and, by
  the bar's Minimap switch, the minimap. Biomes are read from JourneyMap's own chunk cache, so they
  show where JourneyMap has mapped, in whichever dimension the map shows; in the overworld, where it
  has not, from a guess from BlueMap's colours, kept apart from JourneyMap's files. They are tinted
  in JourneyMap's own biome colours, any you changed in it included.
- **Its Biome and Topo maps:** land from a download, a shared terrain file or live sync is drawn on
  them too, by JourneyMap itself, and goes with a clear and comes back with an undo. Topo needs real
  heights, so it shows nothing for a guess. Where the Biome map has nothing at all, it shows the
  biomes guessed from BlueMap's colours, as a layer that is never saved into JourneyMap's files. All
  of it gives way to the real thing when the server sends you the chunk.
- **Shared terrain files:** drop a `.smemap` file onto the game and it goes into JourneyMap's day
  map, coloured with JourneyMap's own block colours and shading so it looks like the rest of your
  map, with the same backups and undo. Save one from JourneyMap with "Save terrain file" on
  the right-click menu (the picked area, or the whole map), `/mapexposer terrain save <x1> <z1> <x2>
  <z2>` or `/mapexposer terrain save all`,
  asking first and checking for room as on Xaero's: it is read from
  JourneyMap's chunk cache, so it holds the chunks JourneyMap has cached, and either map can add it.
  A file of a cave layer only goes into Xaero's. On a server with a BlueMap, the biomes a file
  brings are marked "(guessed)" until you go there, on either map.

## Commands

Every command starts with `/mapexposer`; pressing Tab completes the rest. Most are also buttons in
chat, the settings or the map's right-click menu. A test checks that this table names every command.

| Command | What it does |
|:--|:--|
| `/mapexposer` | What is drawing and why not, which hooks applied, the server's BlueMap and texture memory |
| `on` · `off` | Switches the mod on or off |
| `reload` | Reads the settings file again |
| `setup` · `setup off` | Opens the mod's settings or stops asking about BlueMap on this server. `setup same` and `setup notworld` are what the buttons for another world of a server use. |
| `players` | Opens the player list |
| `ping <x> <z>` | Pings that spot for the players who trust you |
| `trust <player>` · `untrust <player>` | Shows or stops showing that player's pings |
| `pingto` · `pingto add <player>` · `pingto remove <player>` | Lists, adds or removes the players your pings go to |
| `share <player> waypoints` · `share cancel` | Sends your waypoints to a player in chat, or stops a share |
| `shared <id> waypoints` · `shared <id> blank` · `shared <id> all` | Takes what was shared with you: its waypoints, or a map file into the unexplored parts or over everything |
| `download unexplored` · `download all` · `download cancel` | Downloads BlueMap into your map where you have nothing, or everywhere, or stops |
| `download go <n>` · `download no <n>` | Answers a download's question in chat (its buttons type these) |
| `download with explored\|all\|none …` · `clear … with explored\|all\|none` · `shared <id> with explored\|all\|none` | The same with another backup than the settings say, for this one (the buttons in chat type these) |
| `download region <x> <z> [all]` · `download area <x1> <z1> <x2> <z2> [all]` | Downloads one region, or the chunks between two block positions |
| `backup` · `backups` | Copies the map on screen, or lists the copies |
| `backups limit yes` · `backups limit none` | Answers the question about old copies: delete the oldest until the rest fits, or turn the size limit off |
| `undo` · `redo` · `restore [<name>]` | Takes back the last change, puts it back, or puts back a named copy |
| `season` · `season set <time>` · `season remove` | Lists, sets or takes away the start of a season |
| `stale <days>` | After how many days your own map counts as out of date, so BlueMap's newer picture shows over it |
| `clear oldseason` · `clear border <radius> [<centerX> <centerZ>]` | Clears your map from before the season, or past a border |
| `terrain save <x1> <z1> <x2> <z2>` · `terrain save all` · `terrain cancel` | Saves a map file of an area or the whole map, or stops |
| `terrain open <file>` | Opens a map file from the shared maps folder |
| `refresh` | Downloads BlueMap's visible tiles again at the current zoom (every 30 seconds at most) |
| `refresh all` · `refresh cancel` | Refreshes the whole BlueMap overlay for this server in the background, or stops |
| `prepare` · `prepare cancel` | Downloads and readies every tile BlueMap has in the background, or stops |
| `skipped` | Lists the regions the last download, clear or import left out, and why |
| `surface <dimension>` | Turns the map's cave mode off for that dimension, so BlueMap's terrain shows |
| `cavenotice on` · `cavenotice off` | Shows or hides the note when cave mode hides BlueMap's terrain |
| `biome <name>` · `biome clear` | Highlights a biome on the map, or clears the highlight |
| `voxy [on|off|radius <blocks>|full]` | Shows status, ticks Voxy and switches far terrain live sync on, or switches it off for every mod, or sets its sync radius (or full BlueMap) |
| `worldmap [on|off]` | Shows status or toggles continuous live sync into Xaero's World Map or JourneyMap |

## Limits

- BlueMap's surface only: in Xaero's cave mode only borders and markers are drawn, not terrain, and a
  download writes only the surface. The server's own land does go on the cave layers of the Nether. Shared terrain files and clearing work on the layer the world
  map is showing.
- Biomes are only guessed in the overworld; downloads into the nether and the end use one biome
  each.
- Biome guessing can be inaccurate, mainly in areas that are similar like old birch and birch biomes,
  but as you explore, it will be corrected. At the time of writing, it has a general accuracy of 74%-85%
  off of a blank downloaded map.
- Gaps inside explored areas are found by asking Xaero, which only knows while that area is
  loaded on its map, which it always is around you and when you zoom in. Once seen, a gap is
  remembered, including after you rejoin.
- Typing `/mapexposer` shows a status line if something is not drawing. It stays on your computer
  and is never sent to the server.

## Translating

Every line the mod shows (settings, map bar, chat lines and buttons, command answers, menus, errors)
is in `src/main/resources/assets/skysmapexposer/lang/en_us.json`. A copy named for another
language, in a resource pack or sent as a pull request, translates the mod, and may word each line
as it likes. The map bar, settings tabs and menu editor follow a change of language without a
restart.

A German translation (`de_de.json`) covers all of the settings, the setup line, the update notice and
most of live sync, thanks to [SkyExit](https://github.com/SkyExit).

## Building

```
./gradlew build
```

The jar is in `build/libs/`. The tests that talk to a real BlueMap only run with `BLUEMAP_URL` set
to one that has a map called `world`.

The biome guide bundled with the mod (`src/main/resources/skysmapexposer/biomes/overworld.bin`) is
made by `BiomeGuideTrainer` from a Xaero map with recorded biomes and the BlueMap tiles over it;
the test's comment says how to run it. It holds colours, heights and biome names only, no places.

## Originality

Written from scratch, except for one part: reading the land a server sends uses code from
[LOD Server Support](https://github.com/VoX/lod-server-support) (MIT, © 2026 VoX), also called Voxy Server Side. Its
notice is in [THIRD-PARTY-NOTICES](THIRD-PARTY-NOTICES) and inside the jar. Contributions are welcome and credited below.

- [MapLink](https://github.com/thebuildcraft/MapLink) (GPL-3.0) does similar things. It was looked
  at only to see what it does, not how.
- BlueMap (MIT) is used as a website. Its tile, marker and player files were checked against a live
  server. Live terrain uses the same tile notifications as the BlueMap web viewer.
- BlueMap's 3D tile files were read from their published format, checked against a live server.
- Bobby (LGPL-3.0), Voxy (all rights reserved) and Distant Horizons (LGPL-3.0) are compiled against and called only
  when installed, never bundled; Map Exposer hands them chunks through their own storage, ingest
  and API. None of their code was copied.
- JourneyMap (under its own licence) is compiled against, never bundled. Map Exposer uses its plugin
  API, and reads its map folders, region cache and chunk cache through JourneyMap's own classes;
  its mixins (each optional) keep its full-screen map on a picked dimension, draw BlueMap's terrain
  under its grid, and lay out its right-click menu. None of its code was copied.
- Xaero's World Map and Minimap are closed source. They are compiled against, never bundled.
  Their class, method and field names, and the layout of their map files, were read to place the
  mixins, use their element and waypoint systems, and write downloads through Xaero's own map code.
  None of their code was copied.

The picture at the top and the minimap one are illustrations drawn for this page. The rest are real
screenshots; those of 1.10.0 come from a test world with made-up players.

## Thanks

**[SkyExit](https://github.com/SkyExit)** made a big part of this mod. Some of it has moved to other files or been built on
since; it is his work all the same:

- **Live BlueMap updates**, on Folia servers too (the tile feed BlueMap 5.23 added), the **Detailed** download quality from
  BlueMap's 3D tiles, finding a server's BlueMap by itself, player heads on Xaero's and JourneyMap's minimaps,
  **Always show BlueMap on top**, the update notice, the German translation, and the release workflow, in
  [pull request #5](https://github.com/SkyStormer1/SkysMapExposer/pull/5).
- **Live sync**: for Voxy, and for your own map on Xaero's World Map and JourneyMap. What keeps Bobby and Distant Horizons up to
  date, and the land from the server on your map, are built on it. In [pull request #8](https://github.com/SkyStormer1/SkysMapExposer/pull/8).
- **The far terrain fill's Hybrid and Surface sources** and filling the whole map, the progress bar at the top of the screen, live
  updates on Xaero's map without black flashes, and on 26.4 that the map's buttons are still drawn if hiding their tooltips fails, in
  [pull request #8](https://github.com/SkyStormer1/SkysMapExposer/pull/8).
- **The blocks downloads into Xaero's map choose from**, together with [SkyStormer1](https://github.com/SkyStormer1), in
  [pull request #8](https://github.com/SkyStormer1/SkysMapExposer/pull/8).
- **Smooth settings** with a big synced map, in [pull request #11](https://github.com/SkyStormer1/SkysMapExposer/pull/11).
- **The settings as they are now**: a line on each tab that says what it is for, groups and better names, tooltips that stay off
  the sliders, all of it in German, and fixes to undo, backups, JourneyMap's downloads and land from the server, in
  [pull request #20](https://github.com/SkyStormer1/SkysMapExposer/pull/20).

## License

MIT © 2026 SkyStormer1
