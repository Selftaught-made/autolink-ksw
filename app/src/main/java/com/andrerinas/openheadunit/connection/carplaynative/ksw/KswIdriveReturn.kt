// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.connection.carplaynative.ksw

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.andrerinas.openheadunit.utils.AppLog

/**
 * Whether the projection was left by the HOME that the unit can send as it comes back from the car's own screen. The
 * long press of MENU that brings it back is then also taken as a press of HOME, about 0.4 s later.
 *
 * The unit does not announce the way to the car's screen. But the projection, which stays in front all the while, has no
 * window focus until the return. Not thread-safe.
 */
class IdriveReturnPolicy {
    private var resumed = false
    private var lostAt: Long? = null
    private var backAt: Long? = null

    fun resumed() { resumed = true; lostAt = null; backAt = null }

    fun focus(now: Long, has: Boolean) {
        // As another screen opens, the focus goes after the pause. That is no visit to the car's screen.
        if (!resumed) return
        if (!has) {
            lostAt = now
            backAt = null
        } else {
            backAt = lostAt?.let { if (now - it >= AWAY_MS) now else null }
            lostAt = null
        }
    }

    /** The projection is paused. True when it should come back. */
    fun paused(now: Long, onPurpose: Boolean): Boolean {
        val back = backAt
        resumed = false
        lostAt = null
        backAt = null
        return !onPurpose && back != null && now - back <= HOME_MS
    }

    companion object {
        const val AWAY_MS = 1_000L
        const val HOME_MS = 1_200L
    }
}

/** Runs [IdriveReturnPolicy] for one projection screen, on the main thread. */
class KswIdriveReturn(
    private val session: () -> Any? = { null },
    private val raise: () -> Unit,
) {
    private val policy = IdriveReturnPolicy()
    private val handler = Handler(Looper.getMainLooper())
    @Volatile private var stopped = false
    private var pausedSession: Any? = null
    private val bringBack = Runnable {
        if (stopped || session() != pausedSession) return@Runnable
        AppLog.i("CarPlayKsw: back from the car's screen, but HOME came with it; bringing the projection back")
        raise()
    }

    fun onResumed() {
        handler.removeCallbacks(bringBack)
        policy.resumed()
    }

    fun onFocus(has: Boolean) = policy.focus(SystemClock.elapsedRealtime(), has)

    /** @param onPurpose the app itself sent the projection away, or it ends */
    fun onPaused(onPurpose: Boolean) {
        if (policy.paused(SystemClock.elapsedRealtime(), onPurpose) && !stopped) {
            pausedSession = session()
            handler.postDelayed(bringBack, SETTLE_MS)
        }
    }

    fun stop() {
        stopped = true
        handler.removeCallbacks(bringBack)
    }

    private companion object {
        /** The launcher is in front by then, so that it does not open over the projection again. */
        const val SETTLE_MS = 600L
    }
}
