package com.skystormer.skysmapexposer.overlay.xaero

import com.skystormer.skysmapexposer.overlay.Spinner
import com.skystormer.skysmapexposer.biomes.xaero.MapViewport
import com.skystormer.skysmapexposer.pins.xaero.XaeroPins
import com.skystormer.skysmapexposer.pins.MapPins
import com.skystormer.skysmapexposer.FrameBudget
import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.HookErrors
import com.skystormer.skysmapexposer.pins.Markers
import com.mojang.blaze3d.vertex.VertexConsumer
import com.skystormer.skysmapexposer.Ui
import net.minecraft.client.Minecraft
import net.minecraft.network.chat.Component
import org.joml.Matrix4f
import xaero.lib.XaeroLib
import xaero.map.MapProcessor
import xaero.map.graphics.CustomRenderTypes
import xaero.map.graphics.renderer.multitexture.MultiTextureRenderTypeRenderer
import xaero.map.graphics.renderer.multitexture.MultiTextureRenderTypeRendererProvider
import xaero.map.gui.GuiMap
import kotlin.math.sqrt

/**
 * The world map screen: BlueMap's terrain where [XaeroTerrainPlan] says so, then BlueMap's outlines (world
 * border, zones) on top of all terrain. Markers are drawn separately, by [XaeroPins], through
 * Xaero's own element system so that they can be hovered and right-clicked.
 */
object XaeroTerrain {

    /** Set by `/mapexposer debug regions`: the next frame writes what Xaero has of each region in view to the log. */
    @Volatile
    var debugRegions = false

    private var regionsWatchedAt = 0L

    /** One line on what the map last did, for `/mapexposer` and the settings screen; made at most once a second. */
    var lastSummary = Ui.text("skysmapexposer.xaero.world_map_has_not")
        private set

    private var summarisedAt = 0L

    @JvmStatic
    fun draw(
        mapProcessor: MapProcessor,
        matrix: Matrix4f,
        flooredCameraX: Int,
        flooredCameraZ: Int,
        cameraX: Double,
        cameraZ: Double,
        rendererProvider: MultiTextureRenderTypeRendererProvider,
    ) {
        HookErrors.guard(HookErrors.WORLD_MAP) {
            val view = MapViewport.of(matrix, cameraX, cameraZ)
            val blocksPerUnit = view.blocksPerUnit
            val minX = view.minX
            val maxX = view.maxX
            val minZ = view.minZ
            val maxZ = view.maxZ

            // Into Xaero's own overlay buffer, which it draws once its highlights are in.
            Outlines.drawFor(mapProcessor, XaeroLib.INSTANCE.client.bufferProvider.getBuffer(CustomRenderTypes.MAP_COLOR_OVERLAY),
                matrix, flooredCameraX, flooredCameraZ, blocksPerUnit, minX, maxX, minZ, maxZ)

            val target = XaeroTerrainPlan.target(mapProcessor, ::standDown) ?: return
            val now = System.currentTimeMillis()
            if (debugRegions || now - regionsWatchedAt >= 1000L) {
                regionsWatchedAt = now
                val debug = debugRegions
                debugRegions = false
                // Close up, a region on screen that Xaero has tried but has nothing at all to draw
                // for is one it cannot show. Only what is really on screen: the area drawn above
                // reaches past the edges, and Xaero leaves regions out there unloaded.
                val seen = MapViewport.onScreen(matrix, cameraX, cameraZ)
                XaeroTerrainPlan.watchRegions(target, mapProcessor, seen.minX, seen.maxX, seen.minZ, seen.maxZ, closeUp = blocksPerUnit <= 1f, debug = debug)
                XaeroGapFinder.look(target, seen.minX, seen.maxX, seen.minZ, seen.maxZ)
                if (debug) Ui.tell(Component.translatable("skysmapexposer.xaero.wrote_regions_to_log"))
            }
            val factor = XaeroTerrainPlan.factorFor(target.layout.tileSize, blocksPerUnit)
            val plan = XaeroTerrainPlan.plan(target, mapProcessor, cameraX, cameraZ, minX, maxX, minZ, maxZ, factor, FrameBudget(), seaFloor = true,
                onScreen = { MapViewport.onScreen(matrix, cameraX, cameraZ) })
                ?: return standDown(Ui.text("skysmapexposer.xaero.zoomed_out_too_far"))

            var renderer: MultiTextureRenderTypeRenderer? = null
            // Handed back to Xaero even if a piece fails, so its renderer is never left half used.
            try {
                for (piece in plan.pieces) {
                    val batch = renderer ?: rendererProvider.getRenderer(CustomRenderTypes.MAP).also { renderer = it }
                    val size = piece.tileSize.toFloat()
                    val r = piece.mask.rectangles
                    for (i in 0 until piece.mask.count) {
                        val rMinX = r[i * 4]
                        val rMinZ = r[i * 4 + 1]
                        val rMaxX = r[i * 4 + 2]
                        val rMaxZ = r[i * 4 + 3]
                        GuiMap.renderTexturedModalSubRectWithLighting(
                            matrix,
                            rMinX - flooredCameraX, rMinZ - flooredCameraZ,
                            (rMinX - piece.originX) / size, (rMinZ - piece.originZ) / size,
                            (rMaxX - piece.originX) / size, (rMaxZ - piece.originZ) / size,
                            rMaxX - rMinX, rMaxZ - rMinZ,
                            piece.texture, false, batch,
                        )
                    }
                }
            } finally {
                renderer?.let(rendererProvider::draw)
            }
            if (plan.loading.isNotEmpty()) {
                val buffer = XaeroLib.INSTANCE.client.bufferProvider.getBuffer(CustomRenderTypes.MAP_COLOR_OVERLAY)
                val window = Minecraft.getInstance().window
                val halfWidth = window.guiScaledWidth * 0.5 * blocksPerUnit
                val halfHeight = window.guiScaledHeight * 0.5 * blocksPerUnit
                Spinner.dots(
                    plan.loading, target.layout.tileSize, blocksPerUnit.toDouble(), cameraX - halfWidth, cameraZ - halfHeight, cameraX + halfWidth, cameraZ + halfHeight,
                ) { x, z, half, bright ->
                    val west = (x - half - flooredCameraX).toFloat()
                    val north = (z - half - flooredCameraZ).toFloat()
                    val east = (x + half - flooredCameraX).toFloat()
                    val south = (z + half - flooredCameraZ).toFloat()
                    buffer.addVertex(matrix, west, north, 0f).setColor(1f, 1f, 1f, bright)
                    buffer.addVertex(matrix, west, south, 0f).setColor(1f, 1f, 1f, bright)
                    buffer.addVertex(matrix, east, south, 0f).setColor(1f, 1f, 1f, bright)
                    buffer.addVertex(matrix, east, north, 0f).setColor(1f, 1f, 1f, bright)
                }
            }

            if (now - summarisedAt < SUMMARY_MS) return@guard
            summarisedAt = now
            val floor = target.session.seaFloor
            val floorSaid = if (!Config.seaFloorHires) "" else
                Ui.plural("skysmapexposer.xaero.sea_floor_3d_tiles", floor.downloaded.get(), Ui.number(floor.downloadedBytes.get() / 1024), floor.waiting)
            lastSummary = plan.summary + floorSaid + Ui.text("skysmapexposer.xaero.blocks_per_screen_unit", "%.2f".format(blocksPerUnit))
        }
    }

    /** Another server's map was drawn last, if any. */
    fun forget() {
        lastSummary = Ui.text("skysmapexposer.xaero.world_map_has_not")
        summarisedAt = 0L
    }

    private fun standDown(reason: String) {
        lastSummary = Ui.text("skysmapexposer.xaero.not_drawing", reason)
    }

    private const val SUMMARY_MS = 1_000L
}

/**
 * BlueMap's outline markers as lines of quads, into a position-and-colour buffer, for either map.
 * Line width is kept in screen units, the way BlueMap draws it, whatever the zoom.
 */
object Outlines {

    /**
     * The world border and zones of the dimension Xaero's map is showing, for the world map and the
     * minimap alike. Shown wherever the dimension has a BlueMap map, even with its terrain off.
     */
    fun drawFor(
        mapProcessor: MapProcessor, buffer: VertexConsumer, matrix: Matrix4f, originX: Int, originZ: Int, blocksPerUnit: Float,
        minX: Double, maxX: Double, minZ: Double, maxZ: Double,
    ) {
        // Not skipped in cave mode: Xaero shows the nether in cave mode all the time.
        val outlines = MapPins.outlinesFor(mapProcessor.mapWorld?.currentDimension?.dimId?.identifier()?.toString()) ?: return
        draw(buffer, matrix, outlines, originX, originZ, blocksPerUnit, minX, maxX, minZ, maxZ)
    }

    fun draw(
        buffer: VertexConsumer,
        matrix: Matrix4f,
        outlines: List<Markers.Outline>,
        originX: Int,
        originZ: Int,
        blocksPerUnit: Float,
        minX: Double,
        maxX: Double,
        minZ: Double,
        maxZ: Double,
    ) {
        for (outline in outlines) {
            val p = outline.points
            val corners = p.size / 2
            val half = outline.width * blocksPerUnit * 0.5f
            val a = (outline.colour ushr 24) / 255f
            val red = ((outline.colour shr 16) and 0xFF) / 255f
            val green = ((outline.colour shr 8) and 0xFF) / 255f
            val blue = (outline.colour and 0xFF) / 255f
            val segments = if (outline.closed) corners else corners - 1
            for (i in 0 until segments) {
                val j = (i + 1) % corners
                val x1 = p[i * 2]
                val z1 = p[i * 2 + 1]
                val x2 = p[j * 2]
                val z2 = p[j * 2 + 1]
                if (maxOf(x1, x2) < minX || minOf(x1, x2) > maxX || maxOf(z1, z2) < minZ || minOf(z1, z2) > maxZ) continue
                val dx = x2 - x1
                val dz = z2 - z1
                val length = sqrt(dx * dx + dz * dz)
                if (length < 1e-3f) continue
                // Widened sideways, and lengthened by half the width at each end so corners meet.
                val nx = -dz / length * half
                val nz = dx / length * half
                val ex = dx / length * half
                val ez = dz / length * half
                val ax = x1 - ex - originX
                val az = z1 - ez - originZ
                val bx = x2 + ex - originX
                val bz = z2 + ez - originZ
                buffer.addVertex(matrix, ax + nx, az + nz, 0f).setColor(red, green, blue, a)
                buffer.addVertex(matrix, bx + nx, bz + nz, 0f).setColor(red, green, blue, a)
                buffer.addVertex(matrix, bx - nx, bz - nz, 0f).setColor(red, green, blue, a)
                buffer.addVertex(matrix, ax - nx, az - nz, 0f).setColor(red, green, blue, a)
            }
        }
    }
}
