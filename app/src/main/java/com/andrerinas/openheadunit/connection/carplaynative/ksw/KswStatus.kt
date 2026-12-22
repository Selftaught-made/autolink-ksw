// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.connection.carplaynative.ksw

import android.annotation.SuppressLint
import android.content.ContentResolver
import android.os.BadParcelableException
import android.os.Build
import android.os.DeadObjectException
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.os.SystemClock
import android.provider.Settings
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * The unit's own status service (`wits_pms`, `com.wits.pms.IPowerManagerAppService`), the one its launcher and
 * Bluetooth app share. Only read here: nothing is ever written, registered or sent to it.
 *
 * Transaction numbers as the unit's framework names them (KSW 4.3.3): 8 `getStatusInt(String)`, 9
 * `getStatusString(String)`. Both were called on the AVIN with `service call wits_pms` (8 with `lastMode` and
 * `systemMode`, 9 with `connectedAddr`) and answered without an exception.
 */
internal object KswStatus {
    private const val SERVICE = "wits_pms"
    private const val INTERFACE = "com.wits.pms.IPowerManagerAppService"
    private const val GET_STATUS_INT = 8
    private const val GET_STATUS_STRING = 9

    /** Reverse: 1 while the unit shows the rear camera, 0 otherwise (seen on the AVIN 2026-12-17). */
    const val REVERSE = "ccd"
    /** Vendor Bluetooth/telephony call status (4 / 6 indicate an active/ringing/dialing call). */
    const val CALL_STATUS = "callStatus"
    /** Diagnostics only: their meaning on this unit is not established. */
    const val LAST_MODE = "lastMode"
    const val SCREEN_SWITCH = "screenSwitch"

    const val CALL_STATUS_POLL_MS = 400L
    const val CALL_STATUS_MAX_AGE_MS = 2_500L

    enum class VendorCallState {
        CLEAR,
        ACTIVE,
        UNKNOWN_OR_STALE,
    }

    data class CallStatusSnapshot(
        val state: VendorCallState,
        val rawStatus: Int?,
        val updatedAtMs: Long,
        val servicePresent: Boolean,
    )

    data class VendorCallSample(
        val state: VendorCallState,
        val rawStatus: Int?,
    )

    /** True once a non-transient incompatibility (blocked hidden API or rejected Binder transaction) was observed. */
    @Volatile var incompatible: Boolean = false
        private set

    /** True once the dedicated reverse-camera key ("ccd") itself failed with a transaction/parcel mismatch (RC6-13). */
    @Volatile var reverseIncompatible: Boolean = false
        private set

    @Volatile private var callStatusClock: () -> Long = { SystemClock.elapsedRealtime() }
    @Volatile private var callStatusServiceBinderOverride: (() -> IBinder?)? = null
    @Volatile private var callStatusPollIntervalMs: Long = CALL_STATUS_POLL_MS
    @Volatile private var callStatusTestOverride: VendorCallState? = null
    @Volatile private var callStatusOverrideSetAtMs: Long = Long.MIN_VALUE
    @Volatile internal var isKswBuildOverrideForTest: Boolean? = null
    private val serviceEverSeen = AtomicBoolean(false)
    private val binderRestartGen = AtomicLong(0L)
    val binderRestartGeneration: Long get() = binderRestartGen.get()
    private val binderLinkLock = Any()
    private var linkedBinder: IBinder? = null
    private var linkedDeathRecipient: IBinder.DeathRecipient? = null
    private val callStatusSnapshot = AtomicReference(
        CallStatusSnapshot(
            state = VendorCallState.UNKNOWN_OR_STALE,
            rawStatus = null,
            updatedAtMs = Long.MIN_VALUE,
            servicePresent = false,
        )
    )
    private val pollerStarted = AtomicBoolean(false)
    private val pollerWakeLock = Object()
    @Volatile private var pollerGeneration: Int = 0

    internal fun isKswBuild(): Boolean =
        isKswBuildOverrideForTest ?: (Build.DISPLAY?.contains("ksw", ignoreCase = true) == true)

    /**
     * True when vendor `callStatus` MUST be present and freshly confirmed idle before any destructive
     * KSW BT/UART command runs: always true on a KSW build, or once `wits_pms` was observed in this process.
     */
    fun isVendorCallStatusRequired(): Boolean = isKswBuild() || serviceEverSeen.get()

    /** Whether the service is registered. Asks the service manager only, without waiting and without a call. */
    @SuppressLint("PrivateApi")
    fun present(): Boolean = !incompatible && lookupServiceBinder() != null

    /** Lazily starts the dedicated daemon background poller (`ksw-status-call-poller`). Non-blocking. */
    fun ensureCallStatusPolling() {
        if (!pollerStarted.compareAndSet(false, true)) return
        val myGen = pollerGeneration
        Thread({
            try {
                while (myGen == pollerGeneration && !Thread.currentThread().isInterrupted) {
                    pollCallStatusOnce(myGen)
                    if (myGen != pollerGeneration) break
                    val interval = callStatusPollIntervalMs.coerceAtLeast(10L)
                    synchronized(pollerWakeLock) {
                        if (myGen == pollerGeneration) {
                            pollerWakeLock.wait(interval)
                        }
                    }
                }
            } catch (_: InterruptedException) {
                // Stopped/reset.
            }
        }, "ksw-status-call-poller").apply {
            isDaemon = true
            start()
        }
    }

    /**
     * Non-blocking atomic read of the latest vendor `callStatus` tri-state and its coherent raw value.
     * NEVER performs synchronous Binder IPC on the calling thread (safe on Main, under
     * `coordinatorLock`, and under `serialLock`).
     */
    fun vendorCallSample(
        requireWhenAbsent: Boolean = false,
        nowMs: Long = callStatusClock(),
        maxAgeMs: Long = CALL_STATUS_MAX_AGE_MS,
    ): VendorCallSample {
        callStatusTestOverride?.let { override ->
            val raw = when (override) {
                VendorCallState.ACTIVE -> 4
                VendorCallState.CLEAR -> 0
                VendorCallState.UNKNOWN_OR_STALE -> null
            }
            return VendorCallSample(override, raw)
        }
        ensureCallStatusPolling()
        val snap = callStatusSnapshot.get()
        if (!snap.servicePresent) {
            return if (requireWhenAbsent) {
                VendorCallSample(VendorCallState.UNKNOWN_OR_STALE, null)
            } else {
                VendorCallSample(VendorCallState.CLEAR, null)
            }
        }
        if (snap.state == VendorCallState.UNKNOWN_OR_STALE || snap.updatedAtMs == Long.MIN_VALUE) {
            return VendorCallSample(VendorCallState.UNKNOWN_OR_STALE, snap.rawStatus)
        }
        val age = nowMs - snap.updatedAtMs
        if (age < 0L || age > maxAgeMs) {
            return VendorCallSample(VendorCallState.UNKNOWN_OR_STALE, null)
        }
        return VendorCallSample(snap.state, snap.rawStatus)
    }

    /**
     * Non-blocking atomic read of the latest vendor `callStatus` tri-state.
     * NEVER performs synchronous Binder IPC on the calling thread (safe on Main, under
     * `coordinatorLock`, and under `serialLock`).
     */
    fun vendorCallState(
        requireWhenAbsent: Boolean = false,
        nowMs: Long = callStatusClock(),
        maxAgeMs: Long = CALL_STATUS_MAX_AGE_MS,
    ): VendorCallState = vendorCallSample(requireWhenAbsent, nowMs, maxAgeMs).state

    fun currentCallStatusSnapshot(): CallStatusSnapshot = callStatusSnapshot.get()

    /**
     * True ONLY when a fresh vendor `CLEAR` reading was sampled strictly after [afterMs] and is
     * still within [maxAgeMs]. Never treats absent, unknown, stale, active, or pre-latch samples
     * as clear (CR1-01).
     */
    internal fun hasFreshVendorClearAfter(
        afterMs: Long,
        nowMs: Long = callStatusClock(),
        maxAgeMs: Long = CALL_STATUS_MAX_AGE_MS,
    ): Boolean {
        callStatusTestOverride?.let { override ->
            val overrideAt = callStatusOverrideSetAtMs
            val age = nowMs - overrideAt
            return override == VendorCallState.CLEAR && overrideAt > afterMs && age in 0..maxAgeMs
        }
        ensureCallStatusPolling()
        val snap = callStatusSnapshot.get()
        if (!snap.servicePresent) return false
        if (snap.state != VendorCallState.CLEAR || snap.updatedAtMs == Long.MIN_VALUE) return false
        if (snap.updatedAtMs <= afterMs) return false
        val age = nowMs - snap.updatedAtMs
        return age in 0..maxAgeMs
    }

    internal fun setCallStatusOverrideForTest(state: VendorCallState?) {
        callStatusOverrideSetAtMs = if (state != null) callStatusClock() else Long.MIN_VALUE
        callStatusTestOverride = state
    }

    internal fun setCallStatusPollerHooksForTest(
        serviceBinder: (() -> IBinder?)? = null,
        clock: (() -> Long)? = null,
        pollIntervalMs: Long = CALL_STATUS_POLL_MS,
    ) {
        pollerGeneration++
        pollerStarted.set(false)
        synchronized(pollerWakeLock) { pollerWakeLock.notifyAll() }
        unlinkDeathRecipient()
        callStatusServiceBinderOverride = serviceBinder
        callStatusClock = clock ?: { SystemClock.elapsedRealtime() }
        callStatusPollIntervalMs = pollIntervalMs
        serviceEverSeen.set(false)
        callStatusSnapshot.set(
            CallStatusSnapshot(
                state = VendorCallState.UNKNOWN_OR_STALE,
                rawStatus = null,
                updatedAtMs = Long.MIN_VALUE,
                servicePresent = serviceBinder != null,
            )
        )
    }

    internal fun resetCallStatusForTest() {
        pollerGeneration++
        pollerStarted.set(false)
        synchronized(pollerWakeLock) { pollerWakeLock.notifyAll() }
        unlinkDeathRecipient()
        callStatusTestOverride = null
        callStatusOverrideSetAtMs = Long.MIN_VALUE
        callStatusServiceBinderOverride = null
        callStatusClock = { SystemClock.elapsedRealtime() }
        callStatusPollIntervalMs = CALL_STATUS_POLL_MS
        isKswBuildOverrideForTest = null
        serviceEverSeen.set(false)
        binderRestartGen.set(0L)
        incompatible = false
        reverseIncompatible = false
        callStatusSnapshot.set(
            CallStatusSnapshot(
                state = VendorCallState.UNKNOWN_OR_STALE,
                rawStatus = null,
                updatedAtMs = Long.MIN_VALUE,
                servicePresent = false,
            )
        )
        KswSettingsCallCache.resetForTest()
    }

    private fun unlinkDeathRecipient() {
        synchronized(binderLinkLock) {
            val prev = linkedBinder
            val recipient = linkedDeathRecipient
            linkedBinder = null
            linkedDeathRecipient = null
            if (prev != null && recipient != null) {
                runCatching { prev.unlinkToDeath(recipient, 0) }
            }
        }
    }

    private fun attachDeathRecipient(binder: IBinder, myGen: Int) {
        synchronized(binderLinkLock) {
            if (linkedBinder === binder) return
            val hadPrevious = linkedBinder != null
            val prev = linkedBinder
            val prevRecipient = linkedDeathRecipient
            if (prev != null && prevRecipient != null) {
                runCatching { prev.unlinkToDeath(prevRecipient, 0) }
            }
            if (hadPrevious) {
                binderRestartGen.incrementAndGet()
            }
            val recipient = IBinder.DeathRecipient {
                invalidateOnBinderDeath(binder, myGen)
            }
            linkedBinder = binder
            linkedDeathRecipient = recipient
            runCatching { binder.linkToDeath(recipient, 0) }
        }
    }

    private fun invalidateOnBinderDeath(deadBinder: IBinder, myGen: Int) {
        synchronized(binderLinkLock) {
            if (linkedBinder === deadBinder) {
                linkedBinder = null
                linkedDeathRecipient = null
            }
        }
        binderRestartGen.incrementAndGet()
        if (myGen == pollerGeneration) {
            callStatusSnapshot.set(
                CallStatusSnapshot(
                    state = VendorCallState.UNKNOWN_OR_STALE,
                    rawStatus = null,
                    updatedAtMs = Long.MIN_VALUE,
                    servicePresent = false,
                )
            )
            synchronized(pollerWakeLock) { pollerWakeLock.notifyAll() }
        }
    }

    internal fun classifyRawCallStatus(value: Int): VendorCallState = when (value) {
        4, 6 -> VendorCallState.ACTIVE
        0, 7 -> VendorCallState.CLEAR
        else -> VendorCallState.UNKNOWN_OR_STALE
    }

    private fun pollCallStatusOnce(myGen: Int) {
        val binder = lookupServiceBinder()
        if (myGen != pollerGeneration) return
        if (binder == null) {
            val hadBinder = synchronized(binderLinkLock) { linkedBinder != null }
            if (hadBinder) {
                unlinkDeathRecipient()
                binderRestartGen.incrementAndGet()
            }
            callStatusSnapshot.set(
                CallStatusSnapshot(
                    state = VendorCallState.UNKNOWN_OR_STALE,
                    rawStatus = null,
                    updatedAtMs = Long.MIN_VALUE,
                    servicePresent = false,
                )
            )
            return
        }
        serviceEverSeen.set(true)
        attachDeathRecipient(binder, myGen)
        // Mark servicePresent = true BEFORE entering potentially blocking IBinder.transact.
        val prev = callStatusSnapshot.get()
        if (!prev.servicePresent) {
            callStatusSnapshot.compareAndSet(
                prev,
                CallStatusSnapshot(
                    state = VendorCallState.UNKNOWN_OR_STALE,
                    rawStatus = null,
                    updatedAtMs = Long.MIN_VALUE,
                    servicePresent = true,
                ),
            )
        }
        val startedAt = callStatusClock()
        val value = transact(binder, GET_STATUS_INT, CALL_STATUS) { it.readInt() }
        if (myGen != pollerGeneration) return
        val next = if (value == null) {
            CallStatusSnapshot(
                state = VendorCallState.UNKNOWN_OR_STALE,
                rawStatus = null,
                updatedAtMs = startedAt,
                servicePresent = true,
            )
        } else {
            val state = classifyRawCallStatus(value)
            CallStatusSnapshot(
                state = state,
                rawStatus = value,
                updatedAtMs = startedAt,
                servicePresent = true,
            )
        }
        if (myGen == pollerGeneration) {
            callStatusSnapshot.set(next)
        }
    }

    /** The int status [key], or null when the service is missing or the call failed. May block: not on the main thread. */
    fun int(key: String): Int? = call(GET_STATUS_INT, key) { it.readInt() }

    /** The string status [key], or null. May block: not on the main thread. */
    fun string(key: String): String? = call(GET_STATUS_STRING, key) { it.readString() }

    @SuppressLint("PrivateApi")
    private fun lookupServiceBinder(): IBinder? {
        callStatusServiceBinderOverride?.let { return runCatching { it.invoke() }.getOrNull() }
        if (incompatible) return null
        return try {
            Class.forName("android.os.ServiceManager").getMethod("checkService", String::class.java)
                .invoke(null, SERVICE) as? IBinder
        } catch (_: ClassNotFoundException) {
            incompatible = true
            null
        } catch (_: NoSuchMethodException) {
            incompatible = true
            null
        } catch (_: IllegalAccessException) {
            incompatible = true
            null
        } catch (_: SecurityException) {
            incompatible = true
            null
        } catch (_: RuntimeException) {
            null
        }
    }

    private fun <T> call(code: Int, key: String, read: (Parcel) -> T): T? {
        val binder = lookupServiceBinder() ?: return null
        return transact(binder, code, key, read)
    }

    private fun <T> transact(binder: IBinder, code: Int, key: String, read: (Parcel) -> T): T? {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(INTERFACE)
            data.writeString(key)
            if (!binder.transact(code, data, reply, 0)) return null
            reply.readException()
            val result = read(reply)
            if (key == REVERSE) {
                val value = result as? Int
                if (value == 0 || value == 1) reverseIncompatible = false
            }
            result
        } catch (_: SecurityException) {
            incompatible = true
            null
        } catch (_: IllegalArgumentException) {
            // Key- or type-specific mismatch on optional diagnostic keys must not poison ccd (RC5-36),
            // while a rejected ccd transaction itself marks reverse status incompatible (RC6-13).
            if (key == REVERSE) reverseIncompatible = true
            null
        } catch (_: BadParcelableException) {
            if (key == REVERSE) reverseIncompatible = true
            null
        } catch (_: DeadObjectException) {
            invalidateOnBinderDeath(binder, pollerGeneration)
            null
        } catch (_: Exception) {
            null
        } finally {
            reply.recycle()
            data.recycle()
        }
    }
}

/**
 * Off-Main, off-`serialLock` bounded reader & event-latched snapshot for KSW `Settings.System`
 * call/HFP keys (`isCalling`, `ksw_bluetooth`).
 *
 * Prevents a stalled Android Settings provider from blocking Main, `coordinatorLock`, or
 * `serialLock`, while immediately latching `CALL_ON` broadcasts with zero IPC and returning
 * conservative `UNAVAILABLE` whenever a provider read stalls or fails.
 */
internal object KswSettingsCallCache {
    enum class CallingRead {
        ACTIVE,
        CLEAR,
        NOT_FOUND,
        UNAVAILABLE,
    }

    enum class HfpRead {
        CONNECTED,
        DISCONNECTED,
        NOT_FOUND,
        UNAVAILABLE,
    }

    private sealed class RawRead {
        data class Value(val v: Int) : RawRead()
        object NotFound : RawRead()
        object Error : RawRead()
    }

    private const val WORKER_READ_BUDGET_MS = 15L
    private const val MAIN_READ_BUDGET_MS = 10L
    internal const val CALL_ON_LATCH_SETTLE_MS = 3_000L

    private class InFlightRead(
        val future: Future<RawRead>,
        val startedAtMs: Long,
        val stalled: AtomicBoolean = AtomicBoolean(false),
    )

    private val lock = Any()
    private var executor = newExecutor()
    private var inFlightCalling: InFlightRead? = null
    private var inFlightHfp: InFlightRead? = null
    private var inFlightEpoch = 0L

    private data class CallOnLatchState(
        val latched: Boolean,
        val latchedAtMs: Long,
        val generation: Long,
    )

    private val callOnLatchState = AtomicReference(
        CallOnLatchState(latched = false, latchedAtMs = Long.MIN_VALUE, generation = 0L)
    )
    val callEventGeneration: Long get() = callOnLatchState.get().generation

    /** Test hook replacing the actual Settings.System read without blocking caller threads. */
    @Volatile internal var rawIntReaderForTest: ((ContentResolver, String) -> Int?)? = null
    @Volatile internal var rawNotFoundForTest: ((String) -> Boolean)? = null
    @Volatile internal var clockMs: () -> Long = { SystemClock.elapsedRealtime() }

    private fun newExecutor() = Executors.newSingleThreadExecutor { r ->
        Thread(r, "ksw-settings-call-reader").apply { isDaemon = true }
    }

    /** Immediately latches active call on `CALL_ON` broadcast with zero IPC. */
    fun noteCallOn() {
        val now = clockMs()
        callOnLatchState.updateAndGet { prev ->
            CallOnLatchState(latched = true, latchedAtMs = now, generation = prev.generation + 1L)
        }
    }

    /** Records `CALL_OFF` broadcast; never forces CLEAR if Settings still reports calling. */
    fun noteCallOff() {
        callOnLatchState.updateAndGet { prev ->
            CallOnLatchState(latched = false, latchedAtMs = Long.MIN_VALUE, generation = prev.generation + 1L)
        }
    }

    fun readCalling(
        resolver: ContentResolver,
        waitBudgetMs: Long = defaultBudgetMs(),
    ): CallingRead {
        val snap = callOnLatchState.get()
        if (snap.latched) {
            val latchedAt = snap.latchedAtMs
            val now = clockMs()
            // CR1-01: keep latch during settle window or whenever a post-latch fresh vendor CLEAR is absent.
            if (latchedAt == Long.MIN_VALUE || now < latchedAt || now - latchedAt < CALL_ON_LATCH_SETTLE_MS) {
                return CallingRead.ACTIVE
            }
            if (!KswStatus.hasFreshVendorClearAfter(afterMs = latchedAt, nowMs = now)) {
                return CallingRead.ACTIVE
            }
            val raw = readKeyBounded(resolver, KswCallCover.CALLING, isCalling = true, waitBudgetMs = waitBudgetMs)
            val confirmedClear = raw is RawRead.Value && raw.v == 0 &&
                KswStatus.hasFreshVendorClearAfter(afterMs = latchedAt, nowMs = clockMs())
            if (!confirmedClear) {
                return CallingRead.ACTIVE
            }
            // CR2-04: release atomically via CAS against the exact checked snapshot; if a newer
            // CALL_ON/CALL_OFF intervened, never overwrite it and return ACTIVE conservatively.
            val released = CallOnLatchState(
                latched = false,
                latchedAtMs = Long.MIN_VALUE,
                generation = snap.generation + 1L,
            )
            if (!callOnLatchState.compareAndSet(snap, released)) {
                return CallingRead.ACTIVE
            }
            return CallingRead.CLEAR
        }
        val raw = readKeyBounded(resolver, KswCallCover.CALLING, isCalling = true, waitBudgetMs = waitBudgetMs)
        if (callOnLatchState.get().latched) return CallingRead.ACTIVE
        return when (raw) {
            is RawRead.Value -> if (raw.v != 0) CallingRead.ACTIVE else CallingRead.CLEAR
            RawRead.NotFound -> CallingRead.NOT_FOUND
            RawRead.Error -> CallingRead.UNAVAILABLE
        }
    }

    fun readHfp(
        resolver: ContentResolver,
        waitBudgetMs: Long = defaultBudgetMs(),
    ): HfpRead {
        val raw = readKeyBounded(resolver, KswCallRelease.ON_PHONE, isCalling = false, waitBudgetMs = waitBudgetMs)
        return when (raw) {
            is RawRead.Value -> if (raw.v != 0) HfpRead.CONNECTED else HfpRead.DISCONNECTED
            RawRead.NotFound -> HfpRead.NOT_FOUND
            RawRead.Error -> HfpRead.UNAVAILABLE
        }
    }

    private fun defaultBudgetMs(): Long {
        val isMain = try {
            Looper.myLooper() != null && Looper.myLooper() == Looper.getMainLooper()
        } catch (_: RuntimeException) {
            false
        }
        return if (isMain) MAIN_READ_BUDGET_MS else WORKER_READ_BUDGET_MS
    }

    private fun readKeyBounded(
        resolver: ContentResolver,
        key: String,
        isCalling: Boolean,
        waitBudgetMs: Long,
    ): RawRead {
        val budgetMs = waitBudgetMs.coerceAtLeast(1L)
        val (inFlight, remainingMs) = synchronized(lock) {
            val existing = if (isCalling) inFlightCalling else inFlightHfp
            if (existing != null && !existing.future.isDone) {
                val elapsed = (clockMs() - existing.startedAtMs).coerceAtLeast(0L)
                // CR1-06: fail fast with 0ms wait on a genuine stall, but join a healthy in-flight read
                // within the caller's own budget instead of rejecting overlapping threads.
                if (existing.stalled.get() || elapsed >= budgetMs) {
                    return RawRead.Error
                }
                existing to (budgetMs - elapsed).coerceAtLeast(1L)
            } else {
                val exec = executor
                val submitted = try {
                    exec.submit<RawRead> { readRaw(resolver, key) }
                } catch (_: RuntimeException) {
                    return RawRead.Error
                }
                val fresh = InFlightRead(submitted, clockMs())
                if (isCalling) inFlightCalling = fresh else inFlightHfp = fresh
                fresh to budgetMs
            }
        }
        return try {
            val result = inFlight.future.get(remainingMs, TimeUnit.MILLISECONDS)
            synchronized(lock) {
                if (isCalling && inFlightCalling === inFlight) inFlightCalling = null
                if (!isCalling && inFlightHfp === inFlight) inFlightHfp = null
            }
            result
        } catch (_: TimeoutException) {
            // Mark stalled so subsequent callers fail closed in 0ms until the underlying read completes.
            inFlight.stalled.set(true)
            RawRead.Error
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            RawRead.Error
        } catch (_: Exception) {
            synchronized(lock) {
                if (isCalling && inFlightCalling === inFlight) inFlightCalling = null
                if (!isCalling && inFlightHfp === inFlight) inFlightHfp = null
            }
            RawRead.Error
        }
    }

    private fun readRaw(resolver: ContentResolver, key: String): RawRead {
        val testReader = rawIntReaderForTest
        if (testReader != null) {
            return try {
                if (rawNotFoundForTest?.invoke(key) == true) {
                    RawRead.NotFound
                } else {
                    val v = testReader(resolver, key)
                    if (v == null) RawRead.NotFound else RawRead.Value(v)
                }
            } catch (_: Settings.SettingNotFoundException) {
                RawRead.NotFound
            } catch (_: RuntimeException) {
                RawRead.Error
            }
        }
        return try {
            RawRead.Value(Settings.System.getInt(resolver, key))
        } catch (_: Settings.SettingNotFoundException) {
            RawRead.NotFound
        } catch (_: RuntimeException) {
            RawRead.Error
        }
    }

    internal fun resetForTest() {
        val oldExec = synchronized(lock) {
            inFlightEpoch++
            inFlightCalling?.future?.cancel(true)
            inFlightHfp?.future?.cancel(true)
            inFlightCalling = null
            inFlightHfp = null
            val prev = executor
            executor = newExecutor()
            prev
        }
        callOnLatchState.set(CallOnLatchState(latched = false, latchedAtMs = Long.MIN_VALUE, generation = 0L))
        rawIntReaderForTest = null
        rawNotFoundForTest = null
        clockMs = { SystemClock.elapsedRealtime() }
        runCatching { oldExec.shutdownNow() }
    }
}
