// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.executive

import android.content.Context
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.os.SystemClock

/**
 * CR7-08: Tracks `com.wits.ksw.ACC_OFF` / `com.wits.ksw.ACC_ON` with an 8 s debounce (O3),
 * 8-60 s short-stop return (O4), >= 60 s car start (at most one per off period), deep-sleep
 * safety (always compares `elapsedRealtime`), and persistence with `bootCount` across process restarts.
 */
internal class KswIgnitionTracker(
    private val prefs: SharedPreferences,
    private val clockMs: () -> Long = { SystemClock.elapsedRealtime() },
    private val bootCountProvider: () -> Int = { 0 },
    internal var scheduleTimer: ((delayMs: Long, action: () -> Unit) -> () -> Unit)? = null,
) {
    constructor(
        context: Context,
        clockMs: () -> Long = { SystemClock.elapsedRealtime() },
        bootCountProvider: () -> Int = { 0 },
    ) : this(
        prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
        clockMs = clockMs,
        bootCountProvider = bootCountProvider,
    )

    enum class ReturnDecision {
        IGNORE,
        SHORT_STOP_RETURN,
        CAR_START,
    }

    data class ReturnResult(
        val decision: ReturnDecision,
        val needEndFor8sFirst: Boolean = false,
        val rememberedProfileId: String? = null,
        val offAtMs: Long = 0L,
    )

    data class ScreenOnResult(
        val shouldStart: Boolean,
        val needEndFor8sFirst: Boolean = false,
        val offAtMs: Long = 0L,
        val hadOffPeriod: Boolean = false,
    )

    private var cancelDebounceTimer: (() -> Unit)? = null

    /**
     * CR8-04: lock-free mirror of the currently marked >=8 s `offAtMs` so [ExecutiveLauncherController]
     * can detect a commit winning against a concurrently firing 8 s callback without ever acquiring
     * this tracker's monitor while holding `coordinatorLock`.
     */
    @Volatile
    internal var pendingHandledOffAtMs: Long = 0L
        private set

    @Synchronized
    fun onAccOff(onConfirmedAt8s: (offAtMs: Long) -> Unit) {
        val now = clockMs()
        val boot = bootCountProvider()
        val existingOff = prefs.getLong(KEY_OFF_ELAPSED_MS, 0L)
        val existingBoot = prefs.getInt(KEY_OFF_BOOT_COUNT, -1)
        val existingConsumed = prefs.getBoolean(KEY_OFF_CONSUMED, true)
        if (existingOff > 0L && !existingConsumed && existingBoot == boot) {
            // Duplicate ACC_OFF during same off period: keep original timestamp.
            return
        }
        pendingHandledOffAtMs = 0L
        prefs.edit()
            .putLong(KEY_OFF_ELAPSED_MS, now)
            .putInt(KEY_OFF_BOOT_COUNT, boot)
            .putBoolean(KEY_OFF_HANDLED_8S, false)
            .putBoolean(KEY_OFF_CONSUMED, false)
            .remove(KEY_SHORT_STOP_PROFILE_ID)
            .apply()
        armDebounceLocked(DEBOUNCE_MS, onConfirmedAt8s)
    }

    /** Reconciles persisted off state after process restart while ignition is off (never calls back under lock — CR8-04). */
    fun reconcileOnStart(onConfirmedAt8s: (offAtMs: Long) -> Unit) {
        val confirmedOffAt: Long? = synchronized(this) {
            val now = clockMs()
            val boot = bootCountProvider()
            val offAt = prefs.getLong(KEY_OFF_ELAPSED_MS, 0L)
            val offBoot = prefs.getInt(KEY_OFF_BOOT_COUNT, -1)
            val consumed = prefs.getBoolean(KEY_OFF_CONSUMED, true)
            if (offAt <= 0L || consumed) return@synchronized null
            if (offBoot != boot) {
                clearOffStateLocked()
                return@synchronized null
            }
            val handled8s = prefs.getBoolean(KEY_OFF_HANDLED_8S, false)
            if (!handled8s) {
                val elapsed = now - offAt
                if (elapsed >= DEBOUNCE_MS) {
                    prefs.edit().putBoolean(KEY_OFF_HANDLED_8S, true).apply()
                    pendingHandledOffAtMs = offAt
                    offAt
                } else {
                    armDebounceLocked((DEBOUNCE_MS - elapsed).coerceAtLeast(1L), onConfirmedAt8s)
                    null
                }
            } else {
                null
            }
        }
        if (confirmedOffAt != null) {
            onConfirmedAt8s(confirmedOffAt)
        }
    }

    /** Re-checks elapsedRealtime when the 8 s timer fires; decides & marks under lock, invokes callback OUTSIDE lock (CR8-04). */
    fun evaluateDebounce(onConfirmedAt8s: (offAtMs: Long) -> Unit): Boolean {
        val confirmedOffAt: Long? = synchronized(this) {
            val now = clockMs()
            val boot = bootCountProvider()
            val offAt = prefs.getLong(KEY_OFF_ELAPSED_MS, 0L)
            val offBoot = prefs.getInt(KEY_OFF_BOOT_COUNT, -1)
            val consumed = prefs.getBoolean(KEY_OFF_CONSUMED, true)
            val handled8s = prefs.getBoolean(KEY_OFF_HANDLED_8S, false)
            if (offAt <= 0L || consumed || handled8s) return@synchronized null
            if (offBoot != boot) {
                clearOffStateLocked()
                return@synchronized null
            }
            if (now - offAt < DEBOUNCE_MS) return@synchronized null
            prefs.edit().putBoolean(KEY_OFF_HANDLED_8S, true).apply()
            pendingHandledOffAtMs = offAt
            offAt
        }
        if (confirmedOffAt == null) return false
        onConfirmedAt8s(confirmedOffAt)
        return true
    }

    @Synchronized
    fun recordShortStopTarget(endedProfileId: String?) {
        val editor = prefs.edit()
        if (endedProfileId != null) {
            editor.putString(KEY_SHORT_STOP_PROFILE_ID, endedProfileId)
        } else {
            editor.remove(KEY_SHORT_STOP_PROFILE_ID)
        }
        editor.apply()
    }

    @Synchronized
    fun onAccOn(): ReturnResult {
        cancelDebounceLocked()
        val now = clockMs()
        val boot = bootCountProvider()
        val offAt = prefs.getLong(KEY_OFF_ELAPSED_MS, 0L)
        val offBoot = prefs.getInt(KEY_OFF_BOOT_COUNT, -1)
        val consumed = prefs.getBoolean(KEY_OFF_CONSUMED, true)
        val handled8s = prefs.getBoolean(KEY_OFF_HANDLED_8S, false)
        val rememberedProfile = prefs.getString(KEY_SHORT_STOP_PROFILE_ID, null)
        if (offAt <= 0L || consumed || offBoot != boot) {
            // ACC_ON without ACC_OFF (e.g. at boot) or already consumed by SCREEN_ON: ignore.
            clearOffStateLocked()
            return ReturnResult(ReturnDecision.IGNORE)
        }
        val elapsed = now - offAt
        clearOffStateLocked(markCarStartForOffMs = if (elapsed >= CAR_START_MS) offAt else null)
        return when {
            elapsed < DEBOUNCE_MS -> ReturnResult(ReturnDecision.IGNORE)
            elapsed < CAR_START_MS -> ReturnResult(
                decision = ReturnDecision.SHORT_STOP_RETURN,
                needEndFor8sFirst = !handled8s,
                rememberedProfileId = rememberedProfile,
                offAtMs = offAt,
            )
            else -> ReturnResult(
                decision = ReturnDecision.CAR_START,
                needEndFor8sFirst = !handled8s,
                offAtMs = offAt,
            )
        }
    }

    /**
     * Called when today's wake rule (`SCREEN_ON` after `> 60 s` screen off) runs.
     * - Consumes any pending `ACC_OFF` off period (handles O9 `ACC_OFF` without `ACC_ON` AND prevents
     *   a delayed `ACC_ON` from firing a second car start or clearing a Cancel pressed between them).
     * - CR8-10: if deep sleep skipped the 8 s timer for a pending >= 8 s off period, reports
     *   `needEndFor8sFirst = true` so the caller ends the old session & network BEFORE the car start.
     * - Returns `shouldStart = false` if `ACC_ON` ALREADY fired a car start for this exact off period!
     */
    @Synchronized
    fun onScreenOnAfterSleep(screenOffStartElapsedMs: Long, screenOffDurationMs: Long): ScreenOnResult {
        if (screenOffDurationMs <= CAR_START_MS) return ScreenOnResult(shouldStart = false)
        val now = clockMs()
        val boot = bootCountProvider()
        val offAt = prefs.getLong(KEY_OFF_ELAPSED_MS, 0L)
        val offBoot = prefs.getInt(KEY_OFF_BOOT_COUNT, -1)
        val consumed = prefs.getBoolean(KEY_OFF_CONSUMED, true)
        val handled8s = prefs.getBoolean(KEY_OFF_HANDLED_8S, false)
        if (offAt > 0L && !consumed && offBoot == boot) {
            val needEnd = !handled8s && (now - offAt >= DEBOUNCE_MS)
            cancelDebounceLocked()
            clearOffStateLocked(markCarStartForOffMs = offAt)
            return ScreenOnResult(
                shouldStart = true,
                needEndFor8sFirst = needEnd,
                offAtMs = offAt,
                hadOffPeriod = true,
            )
        }
        val lastCarStartBoot = prefs.getInt(KEY_LAST_CAR_START_BOOT, -1)
        val lastCarStartOffMs = prefs.getLong(KEY_LAST_CAR_START_OFF_MS, -1L)
        val lastCarStartAtMs = prefs.getLong(KEY_LAST_CAR_START_AT_MS, -1L)
        if (lastCarStartBoot == boot && lastCarStartOffMs > 0L &&
            (screenOffStartElapsedMs <= lastCarStartAtMs && now - lastCarStartAtMs < CAR_START_MS)
        ) {
            // ACC_ON already fired the single car start for this off period.
            return ScreenOnResult(shouldStart = false)
        }
        return ScreenOnResult(shouldStart = true, needEndFor8sFirst = false, hadOffPeriod = false)
    }

    /**
     * O9 / CR9-02: clears stale persisted ACC_OFF state after 8 s handling when the user actively
     * taps or connects. Returns `true` iff a handled >= 8 s off period was actually cleared (at
     * most once per off period).
     */
    @Synchronized
    fun clearHandledOffState(): Boolean {
        val offAt = prefs.getLong(KEY_OFF_ELAPSED_MS, 0L)
        val consumed = prefs.getBoolean(KEY_OFF_CONSUMED, true)
        val handled8s = prefs.getBoolean(KEY_OFF_HANDLED_8S, false)
        if (offAt > 0L && !consumed && handled8s) {
            clearOffStateLocked()
            return true
        }
        return false
    }

    @Synchronized
    fun cancel() {
        cancelDebounceLocked()
    }

    private fun armDebounceLocked(delayMs: Long, onConfirmedAt8s: (offAtMs: Long) -> Unit) {
        cancelDebounceLocked()
        val custom = scheduleTimer
        cancelDebounceTimer = if (custom != null) {
            custom(delayMs) { evaluateDebounce(onConfirmedAt8s) }
        } else {
            val h = Handler(Looper.getMainLooper())
            val r = Runnable { evaluateDebounce(onConfirmedAt8s) }
            h.postDelayed(r, delayMs)
            ({ h.removeCallbacks(r) })
        }
    }

    private fun cancelDebounceLocked() {
        cancelDebounceTimer?.invoke()
        cancelDebounceTimer = null
    }

    private fun clearOffStateLocked(markCarStartForOffMs: Long? = null) {
        pendingHandledOffAtMs = 0L
        val editor = prefs.edit()
            .putLong(KEY_OFF_ELAPSED_MS, 0L)
            .putBoolean(KEY_OFF_HANDLED_8S, false)
            .putBoolean(KEY_OFF_CONSUMED, true)
            .remove(KEY_SHORT_STOP_PROFILE_ID)
        if (markCarStartForOffMs != null) {
            editor.putInt(KEY_LAST_CAR_START_BOOT, bootCountProvider())
            editor.putLong(KEY_LAST_CAR_START_OFF_MS, markCarStartForOffMs)
            editor.putLong(KEY_LAST_CAR_START_AT_MS, clockMs())
        }
        editor.apply()
    }

    companion object {
        const val ACTION_KSW_ACC_OFF = "com.wits.ksw.ACC_OFF"
        const val ACTION_KSW_ACC_ON = "com.wits.ksw.ACC_ON"
        /** O3: act on ignition off after 8 s (not at once), filtering 1.0 s / 4.3 s blinks. */
        const val DEBOUNCE_MS = 8_000L
        /** >= 60 s off = new car start; 8-60 s = short stop. */
        const val CAR_START_MS = 60_000L

        private const val PREFS_NAME = "ksw_ignition_state"
        private const val KEY_OFF_ELAPSED_MS = "off_elapsed_ms"
        private const val KEY_OFF_BOOT_COUNT = "off_boot_count"
        private const val KEY_OFF_HANDLED_8S = "off_handled_8s"
        private const val KEY_OFF_CONSUMED = "off_consumed"
        private const val KEY_SHORT_STOP_PROFILE_ID = "short_stop_profile_id"
        private const val KEY_LAST_CAR_START_BOOT = "last_car_start_boot"
        private const val KEY_LAST_CAR_START_OFF_MS = "last_car_start_off_ms"
        private const val KEY_LAST_CAR_START_AT_MS = "last_car_start_at_ms"
    }
}
