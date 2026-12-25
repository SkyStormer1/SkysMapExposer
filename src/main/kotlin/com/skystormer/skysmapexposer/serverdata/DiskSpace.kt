package com.skystormer.skysmapexposer.serverdata

/** When to warn that the disk is getting full, and when to stop asking the server for land. */
class DiskSpace {
    /** Whether there is too little room to save more land. */
    @Volatile
    var full = false
        private set

    /** How many bytes were free when last asked, or null if that is not known. */
    @Volatile
    var free: Long? = null
        private set

    private var warned = false

    /** Whether the disk is getting full, though there may still be room to save land. */
    val low: Boolean get() = free?.let { it < WARN_BELOW } == true

    /** Takes in how many bytes are [free], without a warning. */
    fun note(free: Long?) {
        if (free == null) return
        this.free = free
        full = free < STOP_BELOW || (full && free < GO_ON_ABOVE)
    }

    /** Takes in how many bytes are [free], null if that can't be told. True if the player should be warned now, which is once a game. */
    fun check(free: Long?): Boolean {
        note(free)
        if (free == null) return false
        if (warned || free >= WARN_BELOW) return false
        warned = true
        return true
    }

    companion object {
        private const val GB = 1L shl 30
        const val WARN_BELOW = 5 * GB
        const val STOP_BELOW = GB

        /** A bit more than [STOP_BELOW], so it does not stop and start all the time. */
        const val GO_ON_ABOVE = GB + GB / 4
    }
}
