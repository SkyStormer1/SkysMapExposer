package com.skystormer.skysmapexposer.download

import com.skystormer.skysmapexposer.said
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.Ui

/** Runs a tick's work, turning an error into [stop] instead of a crash. */
object TickGuard {
    fun run(what: String, stop: (String) -> Unit, work: () -> Unit) {
        try {
            work()
        } catch (e: Throwable) {
            Log.error("$what hit an error and stopped", e)
            try {
                stop(Ui.text("skysmapexposer.skipped.stopped_after_error", what, e.said))
            } catch (again: Throwable) {
                Log.error("Could not stop $what cleanly", again)
            }
        }
    }
}
