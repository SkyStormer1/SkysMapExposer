package com.skystormer.skysmapexposer.pins

import com.skystormer.skysmapexposer.Session
import com.skystormer.skysmapexposer.Ui
import net.minecraft.client.Minecraft
import net.minecraft.world.level.ClipContext
import net.minecraft.world.phys.HitResult
import net.minecraft.world.phys.Vec3
import java.util.UUID

/**
 * Locking on to a player, and the two questions everything that draws players has to ask: does the
 * game have them loaded, and can you actually see them from where you are standing.
 *
 * A locked player's pin keeps following them on both maps, and [PlayerBeacon] puts their head over
 * them in the world — but only while you cannot see the player themselves, so the head never sits
 * on top of someone standing in front of you.
 */
object LockedPlayers {

    /** This server's locks; Map Sync friends' where no BlueMap is set up. */
    val locks: Locks get() = Session.current?.locks ?: MapSyncPlayers.locks

    fun isLocked(uuid: UUID): Boolean = locks.isLocked(uuid)

    fun count(): Int = locks.size

    /** Locks or unlocks [player], and says which ([Ui.say]: above the hotbar, or in chat while a screen such as a map is open). */
    fun set(player: Markers.Player, on: Boolean): Boolean {
        locks.set(player.uuid, on)
        Ui.say(
            if (on) Ui.text("skysmapexposer.chat.locked_on_their_head", player.label)
            else Ui.text("skysmapexposer.chat.unlocked", player.label)
        )
        return on
    }

    /** The entity for [uuid] if your game has it loaded, used to place the in-world lock indicator. */
    fun loaded(uuid: UUID): net.minecraft.world.entity.player.Player? =
        Minecraft.getInstance().level?.getPlayerByUUID(uuid)

    /**
     * Whether you can see [entity]'s hitbox from the camera: they are loaded, not invisible, and
     * some part of them — feet, middle or eyes — has a clear line from the camera. Blocks in the
     * way, so not seen; nothing in the way, so no need to draw a marker for them.
     *
     * Blocks are tested by the shape you see them by ([ClipContext.Block.VISUAL]): glass, glass
     * panes and iron bars have none, so you are seen through them, as in the game. Other blocks
     * you can partly see through, such as leaves or ice, count as in the way, and fluids do not.
     * Erring that way shows a marker that was not needed, rather than hiding one that was.
     */
    fun inSight(entity: net.minecraft.world.entity.player.Player): Boolean {
        val minecraft = Minecraft.getInstance()
        val level = minecraft.level ?: return false
        if (entity.isInvisible || entity.isSpectator) return false
        val from = minecraft.gameRenderer.mainCamera().position()
        val box = entity.boundingBox
        val middleX = (box.minX + box.maxX) / 2
        val middleZ = (box.minZ + box.maxZ) / 2
        val targets = arrayOf(
            Vec3(middleX, box.minY + (box.maxY - box.minY) * 0.1, middleZ),
            Vec3(middleX, (box.minY + box.maxY) / 2, middleZ),
            Vec3(middleX, box.maxY - 0.1, middleZ),
        )
        return targets.any { to ->
            level.clip(ClipContext(from, to, ClipContext.Block.VISUAL, ClipContext.Fluid.NONE, entity)).type == HitResult.Type.MISS
        }
    }
}
