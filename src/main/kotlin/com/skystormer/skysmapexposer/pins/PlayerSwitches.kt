package com.skystormer.skysmapexposer.pins

import com.skystormer.skysmapexposer.Ui
import java.util.UUID

/**
 * What you can switch for another player ([uuid]): lock on to them, trust them for pings, and send
 * them yours; each as it was when this was made, which a click turns round. On the player list's
 * rows and on the menu of a player on the map.
 */
class PlayerSwitches(private val uuid: UUID) {

    val locked = LockedPlayers.isLocked(uuid)
    val trusted = PlayerPings.isTrusted(uuid)
    /** Only ever true for someone [trusted]. */
    val pinged = PlayerPings.isPingedTo(uuid)

    val trustLabel: String get() = Ui.text(if (trusted) "skysmapexposer.screen.untrust" else "skysmapexposer.screen.trust")
    val pingLabel: String get() = Ui.text(if (pinged) "skysmapexposer.screen.unping" else "skysmapexposer.screen.ping")

    /** Locks on to them, or lets go; [now] is them where they are by now. */
    fun flipLock(now: Markers.Player) = LockedPlayers.set(now, !locked)

    fun flipTrust() = PlayerPings.setTrusted(uuid, !trusted)

    fun flipPing() = PlayerPings.setPingedTo(uuid, !pinged)
}
