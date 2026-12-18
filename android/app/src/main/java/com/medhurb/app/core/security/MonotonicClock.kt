package com.medhurb.app.core.security

import android.os.SystemClock
import com.medhurb.app.core.events.AppEvent
import com.medhurb.app.core.events.AppEventBus
import com.medhurb.app.data.local.prefs.AppPreferences
import kotlin.math.abs

/**
 * Detects wall-clock changes by comparing wall time with Android's monotonic
 * elapsed-realtime clock. A reboot resets elapsedRealtime, so the anchor is
 * safely re-established in that case.
 */
class MonotonicClock(
    private val appPreferences: AppPreferences,
    private val appEventBus: AppEventBus
) {
    fun verifyTime(): Boolean {
        val wallNow = System.currentTimeMillis()
        val elapsedNow = SystemClock.elapsedRealtime()
        val previousWall = appPreferences.getLong(KEY_WALL_TIME, 0L)
        val previousElapsed = appPreferences.getLong(KEY_ELAPSED_TIME, 0L)

        if (previousWall <= 0L || previousElapsed <= 0L || elapsedNow < previousElapsed) {
            saveAnchor(wallNow, elapsedNow)
            return true
        }

        val expectedWall = previousWall + (elapsedNow - previousElapsed)
        val drift = wallNow - expectedWall
        if (abs(drift) > MAX_ALLOWED_DRIFT_MS) {
            appEventBus.emit(AppEvent.TimeTamperDetected(driftMs = drift))
            return false
        }

        saveAnchor(wallNow, elapsedNow)
        return true
    }

    private fun saveAnchor(wallTime: Long, elapsedTime: Long) {
        appPreferences.setLong(KEY_WALL_TIME, wallTime)
        appPreferences.setLong(KEY_ELAPSED_TIME, elapsedTime)
    }

    private companion object {
        const val KEY_WALL_TIME = "security.monotonic.wall"
        const val KEY_ELAPSED_TIME = "security.monotonic.elapsed"
        const val MAX_ALLOWED_DRIFT_MS = 5L * 60L * 1000L
    }
}
