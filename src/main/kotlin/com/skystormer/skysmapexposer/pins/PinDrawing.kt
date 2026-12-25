package com.skystormer.skysmapexposer.pins

//? if >=26.3 {
import com.mojang.renderpearl.api.textures.GpuTextureView
//?} else {
/*import com.mojang.blaze3d.textures.GpuTextureView
*///?}
import com.mojang.blaze3d.vertex.BufferBuilder
import com.skystormer.skysmapexposer.ModTexture
import com.skystormer.skysmapexposer.VersionCompat
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.GuiGraphicsExtractor
import net.minecraft.resources.Identifier
import net.minecraft.util.Util
import org.joml.Matrix4f
import java.awt.Color

/** Quads for pin pictures, shared by the world map and minimap renderers. */
object PinDrawing {

    /** A picture inside a texture: [u1]..[u2], [v1]..[v2], drawn at up to [width]×[height] units. */
    class Icon(val view: GpuTextureView, val u1: Float, val v1: Float, val u2: Float, val v2: Float, val width: Int, val height: Int)

    /** A ping's beam colour at [brightness], 0 to 1: a beacon's pale blue. */
    fun beamColour(brightness: Float): Int = ((brightness * 255).toInt().coerceIn(0, 255) shl 24) or 0x7FE8FF

    /**
     * [ping]'s beam on a map: a column rising [height] units above [from], the top of its head,
     * flashing with it and paler towards the top. Each map's graphics has its own [fill].
     */
    inline fun beam(ping: Markers.Ping, from: Int, height: Int, fill: (Int, Int, Int, Int, Int) -> Unit) {
        val lit = PlayerPings.brightness(ping)
        val step = height / BEAM_STEPS
        for (i in 0 until BEAM_STEPS) {
            val bottom = -from - i * step
            fill(-BEAM_HALF, bottom - step, BEAM_HALF, bottom, beamColour(lit * beamShare(i)))
        }
    }

    /** How bright a beam is at its [step]th part from the bottom up, against its foot. */
    fun beamShare(step: Int): Float = (BEAM_STEPS * 2 - step) / (BEAM_STEPS * 2f)

    const val BEAM_STEPS = 8
    const val BEAM_HALF = 3

    /**
     * The colour [around] (0 to 1) the way round a Go to outline ([MapPins.goneTo]): the rainbow,
     * drifting with time so the ring looks like it is flowing.
     */
    fun rainbow(around: Float): Int {
        val shift = (Util.getMillis() % WAVE_MILLIS) / WAVE_MILLIS.toFloat()
        return Color.HSBtoRGB((around - shift + 1f) % 1f, OUTLINE_SATURATION, 1f)
    }

    /** How long the rainbow takes to go once round the outline. */
    private const val WAVE_MILLIS = 1500L
    private const val OUTLINE_SATURATION = 0.8f

    /** Draws [icon] centred on the pose's origin, [size] units along its longer side. */
    fun quad(buffer: BufferBuilder, matrix: Matrix4f, icon: Icon, size: Float) {
        val longest = maxOf(icon.width, icon.height).coerceAtLeast(1)
        val halfW = size * icon.width / longest / 2f
        val halfH = size * icon.height / longest / 2f
        buffer.addVertex(matrix, -halfW, halfH, 0f).setColor(1f, 1f, 1f, 1f).setUv(icon.u1, icon.v2)
        buffer.addVertex(matrix, halfW, halfH, 0f).setColor(1f, 1f, 1f, 1f).setUv(icon.u2, icon.v2)
        buffer.addVertex(matrix, halfW, -halfH, 0f).setColor(1f, 1f, 1f, 1f).setUv(icon.u2, icon.v1)
        buffer.addVertex(matrix, -halfW, -halfH, 0f).setColor(1f, 1f, 1f, 1f).setUv(icon.u1, icon.v1)
    }

    /** [picture] as a quad's texture and corners ([quad]). Client thread. */
    fun icon(picture: MapPins.Picture): Icon {
        val view = ModTexture.viewOf(picture.texture)
        val w = picture.textureWidth.toFloat()
        val h = picture.textureHeight.toFloat()
        return Icon(view, picture.x / w, picture.y / h, (picture.x + picture.width) / w, (picture.y + picture.height) / h, picture.width, picture.height)
    }

    /**
     * A player's face from their skin, as the tab list has it: the 8×8 face at (8, 8) of the 64×64
     * skin. Null for a player the client has no skin for.
     */
    fun face(uuid: java.util.UUID): MapPins.Picture? = skin(uuid)?.let { MapPins.Picture(it, 8, 8, 8, 8, 64, 64) }

    /** Where a player's skin lives, or null while the client is still fetching it. */
    fun skin(uuid: java.util.UUID): Identifier? =
        Minecraft.getInstance().connection?.getPlayerInfo(uuid)?.skin?.body()?.texturePath()

    /**
     * A player's face, and the hat layer over it, drawn on a screen or the HUD at [size] pixels —
     * the same two 8×8 patches of the skin the tab list uses. Anyone whose skin has not arrived
     * gets a plain square, so a row or a marker never silently loses its picture.
     */
    fun face(graphics: GuiGraphicsExtractor, uuid: java.util.UUID, x: Int, y: Int, size: Int) {
        val skin = skin(uuid)
        if (skin == null) {
            graphics.fill(x, y, x + size, y + size, NO_SKIN)
            return
        }
        graphics.blit(VersionCompat.GUI_TEXTURED, skin, x, y, 8f, 8f, size, size, 8, 8, 64, 64, -1)
        graphics.blit(VersionCompat.GUI_TEXTURED, skin, x, y, 40f, 8f, size, size, 8, 8, 64, 64, -1)
    }

    private const val NO_SKIN = 0xFF7F7F7F.toInt()
}
