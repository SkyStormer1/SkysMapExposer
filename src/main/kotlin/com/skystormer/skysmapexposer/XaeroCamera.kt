package com.skystormer.skysmapexposer

/**
 * Added to Xaero's world map screen by `GuiMapMixin`, so the player list can move the map's camera
 * to someone, the way Xaero's own waypoint list does.
 */
interface XaeroCamera {
    /** Glides the map's camera to block ([x], [z]). */
    fun skysmapexposerCentreOn(x: Int, z: Int)

    /**
     * Puts the camera on block ([x], [z]) at once, with no glide. For jumps of tens of thousands of
     * blocks, which is what changing dimension is, gliding would be a long slow crawl over nothing.
     */
    fun skysmapexposerJumpTo(x: Int, z: Int)

    /**
     * Puts the camera back on you, the way Xaero does when it first opens the map, keeping whether
     * the camera was following you rather than detaching it.
     */
    fun skysmapexposerFollowPlayer()

    /** Zooms the map in until it is at least [scale] (Xaero's zoom, 1 = one pixel per block), never out. */
    fun skysmapexposerZoomIn(scale: Double)

    /** Sets the map's zoom to [scale], in or out; for the test runner. */
    fun skysmapexposerSetZoom(scale: Double)
}

/**
 * Added to Xaero's world map screen by `GuiMapExtrasMixin`, apart from `GuiMapMixin` and [XaeroCamera]:
 * the few of Xaero's fields only some smaller parts need. A Xaero that renames or retypes one of
 * them loses that mixin alone (this interface is then not on the screen at all), and with it only
 * these parts; `GuiMapMixin` checks for it each time and goes without.
 */
interface MapExtras {
    /** The block under the mouse, as Xaero last worked it out: for the lines under its own at the top of the map. */
    fun skysmapexposerMouseBlockX(): Int

    fun skysmapexposerMouseBlockZ(): Int

    /** Stops a glide of the camera Xaero has under way, so a jump or a return to you is not carried on by it. */
    fun skysmapexposerStopGlide()

    /** Tells Xaero the camera is already in the dimension the map shows, so it does not shift it there ([XaeroCamera.skysmapexposerJumpTo]). */
    fun skysmapexposerKeepCameraPut()
}
