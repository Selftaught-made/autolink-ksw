// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.connection.carplaynative.ksw

import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.andrerinas.openheadunit.device.DeviceHack
import com.andrerinas.openheadunit.device.ReverseCameraHold
import com.andrerinas.openheadunit.device.TengshiReverseSource
import com.andrerinas.openheadunit.utils.AppLog
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Holds our automatic raises (Android Auto's and CarPlay's) back while a KSW unit shows its rear camera, with the same
 * [ReverseCameraHold] that Open Headunit's Tengshi hack arms, so every raise that already asks the hold (the raise gate,
 * CarPlay's owed raise, the replay once reverse ended) works unchanged.
 *
 * It only reads: the unit's camera is its own and nothing here shows, hides, asks for or covers it. Unlike the Tengshi
 * hack it suppresses no video and asks for no stock screen; on the AVIN our screen stays the resumed activity under
 * the camera, so there is nothing to suppress.
 *
 * 0.27: three states, from the hold ([ReverseCameraHold.status]): reverse (a fresh 1), not reverse (a fresh 0), and
 * unavailable (no answer yet, or none for [FRESH_MS]). Only a fresh 0 releases; a service that stops answering never
 * does, in reverse or before the first answer. In 0.26 a reading stood 60 s and the first one was waited for 2 s. A
 * raise the user asks for is never held.
 */
internal class KswReverseCameraHack(
    private val source: TengshiReverseSource,
    private val hold: ReverseCameraHold = ReverseCameraHold.process,
    private val incompatible: () -> Boolean = { KswStatus.incompatible || KswStatus.reverseIncompatible },
    private val knownKswUnit: () -> Boolean = { isKswDisplay() },
    private val clock: () -> Long = { SystemClock.elapsedRealtime() },
) : DeviceHack {
    override val id = ID
    private var active = false
    private var stopped = false
    private var wasHolding = false
    private var startedAtMs = 0L
    private var shown: ReverseCameraHold.Status? = null
    private var statusLogs = 0
    private var incompatibleLogged = false

    override fun start() {
        check(!stopped) { "Stopped KSW reverse hack cannot be restarted" }
        if (active) return
        active = true
        startedAtMs = clock()
        hold.arm(startedAtMs, FRESH_MS)
        wasHolding = true
        shown = null
        statusLogs = 0
        incompatibleLogged = false
        source.start(::onReading)
    }

    override fun stop() {
        if (stopped) return
        active = false
        stopped = true
        hold.disarm()
        wasHolding = false
        source.stop()
    }

    /** On the main thread, every tick. [value]: the unit's reverse reading, or null when it gave no answer in time. */
    internal fun onReading(value: Int?, atMs: Long) {
        if (!active) return
        if (value == 0 || value == 1) {
            // A fresh validated binary reading proves reverse status is live again; never let a prior transient
            // incompatibility flag block genuine reverse-off recovery (RC7-02).
            incompatibleLogged = false
            if (hold.lastValue != value) AppLog.i("KswReverse: the unit's reverse reads ${hold.lastValue ?: "?"} -> $value")
            hold.record(value, atMs)
        } else if (incompatible() || value != null) {
            if (hold.lastValue != null || knownKswUnit()) {
                // On a recognized KSW unit or after any validated 0/1 reading, treat transient invalid or
                // incompatible vendor responses (e.g. during wits_pms restart) as fail-closed UNAVAILABLE
                // rather than disarming reverse protection or auto-raising.
                hold.markUnavailable()
                if (!incompatibleLogged) {
                    incompatibleLogged = true
                    AppLog.w("KswReverse: transient incompatible reverse reading (value=$value, last=${hold.lastValue}); keeping hold fail-closed")
                }
                noteStatus(hold.status(atMs), atMs)
                wasHolding = hold.holds(atMs)
                return
            }
            AppLog.w("KswReverse: wits_pms reverse transaction is incompatible on this firmware (value=$value); disarming reverse hold")
            val owed = hold.takeOwed()
            stop()
            if (owed != ReverseCameraHold.Owed.NONE) hold.onRaiseOwed?.invoke(owed, "reverse status incompatible")
            return
        }
        noteStatus(hold.status(atMs), atMs)
        val holding = hold.holds(atMs)
        // 0.28: whatever is owed once the hold stands no more, not only when a tick saw it stand. Between two ticks the
        // last answer can go stale (a late tick, a busy main thread): a raise asked then is held and owed, while the
        // tick before had seen no hold. Only a fresh 0 gets here (and its settle).
        if (!holding && (wasHolding || hold.owed != ReverseCameraHold.Owed.NONE)) {
            val owed = hold.takeOwed()
            if (owed != ReverseCameraHold.Owed.NONE) hold.onRaiseOwed?.invoke(owed, "reverse read 0")
        }
        wasHolding = holding
    }

    /** Changes into and out of "unavailable", at most [MAX_STATUS_LOGS] lines a start; the start's own wait is quiet. */
    private fun noteStatus(status: ReverseCameraHold.Status, atMs: Long) {
        val unavailable = status == ReverseCameraHold.Status.UNAVAILABLE
        if (unavailable && shown == null && atMs - startedAtMs < FRESH_MS) return
        val was = shown
        shown = status
        val wasUnavailable = was == ReverseCameraHold.Status.UNAVAILABLE
        if (unavailable == wasUnavailable && was != null) return
        if (!unavailable && was == null) return
        if (statusLogs >= MAX_STATUS_LOGS) return
        statusLogs++
        AppLog.i(
            if (unavailable) "KswReverse: the unit's reverse is unavailable (no answer for ${FRESH_MS / 1000} s, last " +
                "${hold.lastValue ?: "none"}): automatic raises wait for a fresh 0; a raise the user asks for does not"
            else "KswReverse: the unit's reverse is known again: $status"
        )
    }

    companion object {
        const val ID = "ksw.reverse_camera_hold"
        /** How long one answer counts: 8 ticks of [KswReverseSource]. Older, or none, is "unavailable" and holds. */
        const val FRESH_MS = 2_000L
        private const val MAX_STATUS_LOGS = 10

        @Volatile private var found = false
        @Volatile internal var isKswDisplayOverrideForTest: Boolean? = null

        internal fun isKswDisplay(): Boolean =
            isKswDisplayOverrideForTest ?: (Build.DISPLAY?.contains("ksw", ignoreCase = true) == true)

        internal fun resetForTest() {
            found = false
            isKswDisplayOverrideForTest = null
        }

        /**
         * A recognized KSW unit (even if `wits_pms` is transiently absent during a toolkit/vendor restart)
         * whose status service has not been proven permanently incompatible. Cheap, never blocks.
         */
        fun applies(): Boolean {
            if (found) return true
            found = isKswDisplay() && !KswStatus.incompatible
            return found
        }
    }
}

/**
 * Reads the reverse, and (while in reverse and for [DIAGNOSE_MS] after it) the unit's `lastMode` and `screenSwitch`,
 * logged when they change, so that the camera picture staying after Park can be told apart on the next car test.
 *
 * 0.27: the two are separate steps; [reverse] answers before anything of [diagnose] is read. 0.28: they run on separate
 * threads ([KswReverseSource]), [reverse] on the reading's, [diagnose] on its own, so a diagnostic read that never
 * returns cannot hold up a later reading. Each field has one writer; the shared ones are volatile. A diagnostic read
 * slower than [DIAGNOSE_BUDGET_MS], or one the source gives up on ([stopDiagnostics]), turns them off for good.
 */
internal class KswReverseReader(
    private val read: (String) -> Int?,
    private val clock: () -> Long,
) {
    @Volatile private var lastReverse: Int? = null
    @Volatile private var diagnoseUntil = Long.MIN_VALUE
    private var lastMode: Int? = null
    private var screenSwitch: Int? = null
    private var failing = false
    /** False once diagnostics were turned off. */
    @Volatile var diagnosing = true
        private set

    /** On the reading's thread. */
    fun reverse(): Int? {
        val reverse = read(KswStatus.REVERSE)
        val now = clock()
        if (reverse == null) {
            if (!failing) AppLog.i("KswReverse: the unit's status service did not answer, reading reverse as unknown")
            failing = true
            return null
        }
        failing = false
        if (reverse != 0 || lastReverse.let { it != null && it != 0 }) diagnoseUntil = now + DIAGNOSE_MS
        lastReverse = reverse
        return reverse
    }

    /** Whether [diagnose] has anything to do now. */
    fun wantsDiagnosis(): Boolean = diagnosing && clock() < diagnoseUntil

    /** On the diagnostics' own thread; nothing it reads is ever a reverse reading. */
    fun diagnose() {
        if (!wantsDiagnosis()) return
        val started = clock()
        val mode = read(KswStatus.LAST_MODE)
        val screen = read(KswStatus.SCREEN_SWITCH)
        if (clock() - started > DIAGNOSE_BUDGET_MS) return stopDiagnostics("slow to read (${clock() - started} ms)")
        if (mode != lastMode || screen != screenSwitch) {
            AppLog.i("KswReverse: the unit's lastMode $mode, screenSwitch $screen (reverse ${lastReverse ?: "?"})")
            lastMode = mode
            screenSwitch = screen
        }
    }

    fun stopDiagnostics(why: String) {
        if (!diagnosing) return
        diagnosing = false
        AppLog.i("KswReverse: the unit's mode was $why, so it is not read any more")
    }

    companion object {
        const val DIAGNOSE_MS = 15_000L
        const val DIAGNOSE_BUDGET_MS = 100L
    }
}

/**
 * Reads the unit's reverse every [TICK_MS] on its own thread, a call that hangs never stopping the ticks. Each tick gives
 * a reading or null ("no answer in time"); a null never releases the hold, it only lets the last answer age.
 *
 * 0.28: the diagnostics have a thread of their own, made only when first needed, with at most one read outstanding.
 * One that has not come back after [DIAGNOSTIC_HUNG_MS] ends the diagnostics for good; its thread stays parked in the
 * call (a daemon), nothing more is queued behind it, and the readings go on, as they do not share its thread.
 */
internal class KswReverseSource(
    private val reader: KswReverseReader = KswReverseReader(KswStatus::int) { SystemClock.elapsedRealtime() },
    private val clock: () -> Long = { SystemClock.elapsedRealtime() },
    private val makeDiagnostics: () -> ExecutorService = {
        Executors.newSingleThreadExecutor { r -> Thread(r, "ksw-reverse-diag").apply { isDaemon = true } }
    },
) : TengshiReverseSource {
    private val lifecycleLock = Any()
    private var scheduler: ScheduledExecutorService? = null
    private var worker: ExecutorService? = null
    private var pending: Future<*>? = null
    private var diagnostics: ExecutorService? = null
    private var diagnosis: Future<*>? = null
    private var diagnosisAt = 0L
    @Volatile private var active = false
    @Volatile private var stopped = false

    override fun start(onReading: (Int?, Long) -> Unit) {
        val pair = synchronized(lifecycleLock) {
            check(!stopped) { "Stopped KSW reverse source cannot be restarted" }
            if (active) return
            active = true
            val sched = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "ksw-reverse-tick").apply { isDaemon = true } }
            val work = Executors.newSingleThreadExecutor { r -> Thread(r, "ksw-reverse-call").apply { isDaemon = true } }
            this.scheduler = sched
            this.worker = work
            sched to work
        }
        val main = Handler(Looper.getMainLooper())
        val (scheduler, worker) = pair
        try {
            scheduler.scheduleWithFixedDelay({
                val reading = tick(worker)
                val at = SystemClock.elapsedRealtime()
                main.post { if (active) onReading(reading, at) }
            }, 0L, TICK_MS, TimeUnit.MILLISECONDS)
        } catch (_: RejectedExecutionException) {
            // Concurrent stop() shut the scheduler down right after publication.
        }
    }

    /** Null when nothing answered in time. On the tick thread. */
    internal fun tick(worker: ExecutorService): Int? {
        val earlier = pending
        // The last reading's call still runs: no fresh answer this tick.
        val reading = if (earlier != null && !earlier.isDone) null else {
            val call = try { worker.submit<Int?> { reader.reverse() } } catch (e: RejectedExecutionException) { return null }
            pending = call
            try {
                call.get(CALL_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            } catch (e: TimeoutException) {
                null
            } catch (e: Exception) {
                null
            }
        }
        diagnoseAfter()
        return reading
    }

    /** After the tick's reading is in hand; never waits. */
    private fun diagnoseAfter() {
        val outstanding = diagnosis
        if (outstanding != null && !outstanding.isDone) {
            if (clock() - diagnosisAt >= DIAGNOSTIC_HUNG_MS) {
                reader.stopDiagnostics("not answered in ${DIAGNOSTIC_HUNG_MS / 1000} s")
                outstanding.cancel(true)
                diagnosis = null
            }
            return
        }
        if (stopped || !reader.wantsDiagnosis()) return
        val existing = synchronized(lifecycleLock) {
            if (stopped) return
            this.diagnostics
        }
        val diagnostics = existing ?: run {
            val created = makeDiagnostics()
            val published = synchronized(lifecycleLock) {
                if (stopped) {
                    false
                } else {
                    val cur = this.diagnostics
                    if (cur == null) {
                        this.diagnostics = created
                        true
                    } else {
                        false
                    }
                }
            }
            if (!published) {
                runCatching { created.shutdownNow() }
                synchronized(lifecycleLock) { if (stopped) return else this.diagnostics } ?: return
            } else {
                created
            }
        }
        diagnosisAt = clock()
        diagnosis = synchronized(lifecycleLock) {
            if (stopped) return
            try {
                diagnostics.submit {
                    if (stopped) return@submit
                    try { reader.diagnose() } catch (e: RuntimeException) { AppLog.w("KswReverse: diagnostics failed: ${e.javaClass.simpleName}") }
                }
            } catch (e: RejectedExecutionException) { null }
        }
    }

    /** The unit's camera is its own: nothing is asked of it. */
    override fun askStockScreen() = Unit

    override fun stop() {
        val (sched, work, diag) = synchronized(lifecycleLock) {
            if (stopped) return
            stopped = true
            active = false
            Triple(scheduler, worker, diagnostics).also {
                scheduler = null
                worker = null
                diagnostics = null
            }
        }
        sched?.shutdownNow()
        work?.shutdownNow()
        diag?.shutdownNow()
    }

    internal companion object {
        const val TICK_MS = 250L
        const val CALL_TIMEOUT_MS = 400L
        /** Far over [KswReverseReader.DIAGNOSE_BUDGET_MS]: a read this late is not slow but stuck. */
        const val DIAGNOSTIC_HUNG_MS = 2_000L
    }
}
