package com.andrerinas.openheadunit.app

/**
 * Whether a boot or a wake brings the app's screen to the front.
 *
 * "Start on boot" always starts the service. With "Wait in the background" on, it stops there: the
 * service keeps listening, and the screen only shows up once a phone connects and the projection
 * opens. That is how the app behaved up to 2.0.2, before the boot start also raised the home screen.
 */
object BootScreenPolicy {

    /** A live session already owns the screen, so a late boot start leaves it alone. */
    fun opensScreen(startOnBoot: Boolean, waitInBackground: Boolean, sessionActive: Boolean): Boolean =
        startOnBoot && !waitInBackground && !sessionActive

    /** Deduplicates back-to-back LOCKED_BOOT_COMPLETED + BOOT_COMPLETED raises within the same boot. */
    fun opensScreen(
        startOnBoot: Boolean,
        waitInBackground: Boolean,
        sessionActive: Boolean,
        alreadyRaisedThisBoot: Boolean,
    ): Boolean = !alreadyRaisedThisBoot && opensScreen(startOnBoot, waitInBackground, sessionActive)
}

/**
 * Stateful boot and wake screen-raise coordinator.
 *
 * Separates:
 * - Standard boot-broadcast deduplication (including null/missing `BOOT_COUNT` on API < 24 or
 *   vendor ROMs, where the first boot raise MUST still proceed and only subsequent same-boot
 *   deliveries are deduplicated).
 * - Distinct physical ACC / QuickBoot wake epochs within the same boot count (which MUST NOT be
 *   suppressed by an earlier boot raise, while deduplicating back-to-back manifest + dynamic
 *   broadcasts for the same physical wake within [WAKE_DEBOUNCE_MS]).
 * - Raise token commit ONLY after a launch attempt reports success, so a denied/failed launch can
 *   retry instead of permanently burning the boot token.
 */
internal class BootRaiseGate(
    private val wakeDebounceMs: Long = WAKE_DEBOUNCE_MS,
) {
    private var hasRaisedBootScreen = false
    private var raisedBootNumber: Int? = null
    private var unconfirmedBootRaises = 0
    private var requestedBootNumber: Int? = null
    private var lastWakeHandledAtMs: Long = Long.MIN_VALUE
    private var wakeEpoch: Long = 0L
    private var raisedWakeEpoch: Long = -1L

    /**
     * True once a boot raise has been confirmed resumed for this boot (or already retried once
     * without resume confirmation). Handles null/missing boot numbers safely (CR1-09).
     */
    @Synchronized
    fun isDuplicateBootRaise(bootNumber: Int?): Boolean {
        if (hasRaisedBootScreen) {
            return if (bootNumber == null) true else raisedBootNumber == bootNumber
        }
        if (unconfirmedBootRaises >= MAX_UNCONFIRMED_BOOT_RAISES) {
            return if (bootNumber == null) true else requestedBootNumber == bootNumber
        }
        return false
    }

    /**
     * Records that a boot raise was requested (`startActivity` did not throw) without permanently
     * committing the boot token until [confirmBootScreenResumed] fires from `MainActivity.onResume`.
     * Allows at most one retry (e.g. on later `BOOT_COMPLETED`) if Android dropped or covered the first raise.
     */
    @Synchronized
    fun recordBootRaiseRequested(bootNumber: Int?) {
        if (bootNumber != null && requestedBootNumber != bootNumber) {
            unconfirmedBootRaises = 0
        }
        requestedBootNumber = bootNumber
        unconfirmedBootRaises++
    }

    /** Commits the boot-raise token once `MainActivity` actually resumes (CR1-09). */
    @Synchronized
    fun confirmBootScreenResumed(bootNumber: Int?) {
        hasRaisedBootScreen = true
        raisedBootNumber = bootNumber
        unconfirmedBootRaises = 0
        requestedBootNumber = bootNumber
    }

    /** Commits the boot-raise token directly (retained for backward compatibility and unit tests). */
    @Synchronized
    fun recordBootRaiseSucceeded(bootNumber: Int?) {
        confirmBootScreenResumed(bootNumber)
    }

    /**
     * Unifies manifest + dynamic wake deduplication around a single wake epoch.
     * Returns a new epoch > 0 when this wake should be handled, or null if debounced within [wakeDebounceMs].
     */
    @Synchronized
    fun beginWakeDelivery(nowMs: Long, debounceMs: Long = wakeDebounceMs): Long? {
        if (lastWakeHandledAtMs != Long.MIN_VALUE) {
            val delta = nowMs - lastWakeHandledAtMs
            if (delta in 0 until debounceMs) return null
        }
        lastWakeHandledAtMs = nowMs
        wakeEpoch++
        return wakeEpoch
    }

    /** Records that a boot start just handled wake activity so an immediately following dynamic broadcast debounces. */
    @Synchronized
    fun noteBootDeliveryAt(nowMs: Long) {
        lastWakeHandledAtMs = nowMs
    }

    @Synchronized
    fun shouldRaiseForWake(epoch: Long): Boolean = epoch > raisedWakeEpoch

    @Synchronized
    fun recordWakeRaiseSucceeded(epoch: Long) {
        if (epoch > raisedWakeEpoch) raisedWakeEpoch = epoch
    }

    companion object {
        const val WAKE_DEBOUNCE_MS = 10_000L
        const val MAX_UNCONFIRMED_BOOT_RAISES = 2
    }
}
