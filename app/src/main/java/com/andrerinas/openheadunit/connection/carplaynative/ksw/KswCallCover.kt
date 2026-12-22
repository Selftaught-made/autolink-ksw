// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.connection.carplaynative.ksw

import android.content.ContentResolver
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import com.andrerinas.openheadunit.utils.AppLog

/**
 * Whether the projection, CarPlay or Android Auto, goes back over the call screen that the unit's own Bluetooth app puts
 * on top. That app opens its screen at the start of a call and again at the answer. A cover later than the start counts
 * once a call, as it may also be the user, who then leaves a second time and stays where they went.
 */
class CallCoverPolicy {
    private var coveredAt = NEVER
    private var callAt = NEVER
    private var calling = false
    private var triedAt = NEVER
    private var tries = 0
    private var lateUsed = false

    fun covered(now: Long) { coveredAt = now }

    fun uncovered() { coveredAt = NEVER }

    /** True when the projection should be brought back now. Ask every [TICK_MS] while covered in a call. */
    fun raise(now: Long, calling: Boolean): Boolean {
        if (calling && !this.calling) { callAt = now; triedAt = NEVER; tries = 0; lateUsed = false }
        this.calling = calling
        if (!calling || coveredAt == NEVER || tries >= MAX_TRIES) return false
        if (callAt - coveredAt > TOGETHER_MS || now - maxOf(coveredAt, callAt, triedAt) < SETTLE_MS) return false
        val late = coveredAt - callAt > TOGETHER_MS
        if (late && lateUsed) return false
        if (late) lateUsed = true
        tries++
        triedAt = now
        return true
    }

    companion object {
        const val TICK_MS = 400L
        /** The call screen opens about a second before the unit says that a call runs. */
        const val TOGETHER_MS = 5_000L
        const val SETTLE_MS = 600L
        const val MAX_TRIES = 3
        private const val NEVER = Long.MIN_VALUE / 4
    }
}

/** Runs [CallCoverPolicy] on the main thread, with the unit's `isCalling` setting. */
/** [session] names the session that runs now; only the one that was covered is brought back. */
class KswCallCover(
    private val resolver: ContentResolver,
    private val enabled: () -> Boolean,
    private val session: () -> Any? = { null },
    private val raise: () -> Unit,
) {
    private var coveredSession: Any? = null
    private val policy = CallCoverPolicy()
    private val handler = Handler(Looper.getMainLooper())
    private var covered = false
    private val tick = object : Runnable { override fun run() = look() }
    private val observer = object : ContentObserver(handler) { override fun onChange(selfChange: Boolean) = look() }

    fun start() = runCatching { resolver.registerContentObserver(Settings.System.getUriFor(CALLING), false, observer) }

    @Volatile private var stopped = false

    fun stop() {
        stopped = true
        handler.removeCallbacks(tick)
        runCatching { resolver.unregisterContentObserver(observer) }
    }

    fun onCovered() { covered = true; coveredSession = session(); policy.covered(SystemClock.elapsedRealtime()); look() }

    fun onUncovered() { covered = false; policy.uncovered(); look() }

    private fun look() {
        handler.removeCallbacks(tick)
        // A look that was already queued when this stopped does nothing.
        if (stopped) return
        val calling = KswSettingsCallCache.readCalling(resolver) == KswSettingsCallCache.CallingRead.ACTIVE
        if (policy.raise(SystemClock.elapsedRealtime(), calling) && enabled() && session() == coveredSession) {
            AppLog.i("CarPlayKsw: the unit's call screen covers the projection, bringing it back")
            raise()
        }
        if (covered && calling) handler.postDelayed(tick, CallCoverPolicy.TICK_MS)
    }

    companion object { const val CALLING = "isCalling" }
}
