// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.connection.carplaynative.ksw

import com.andrerinas.openheadunit.utils.AppLog
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * 0.27: the WiFi button's handover on a KSW unit, as the service runs it: [KswButtonPolicy] chooses, this carries the
 * choice out and keeps what it set up consistent with what the unit's Bluetooth really did.
 *
 * In 0.26 a call that was only queued counted as made: the stopped iPhone was kept out of CarPlay and Android Auto waited
 * for the other phone for a minute even when the call never went out (a call on the unit, its Bluetooth starting, the
 * line not opening, another press first). Now a queued call is provisional. Its answer ([Port.call]'s `done`) confirms it,
 * or undoes everything it set up. An answer for a request that was given up since (a later press, a session that came,
 * the call-back stopped) changes nothing. A session that comes gives up a call still queued, so nothing is sent to the
 * unit's Bluetooth over it.
 *
 * State on this object's lock. [Port] calls made under it only set fields or queue; the starts run after it.
 */
internal class KswHandover(clock: () -> Long, private val port: Port) {
    interface Port {
        /** Queues one call of the unit's Bluetooth to the last phone of that kind; `done` is told once whether it went out. False when no such phone is known or calls are closed. */
        fun call(iphone: Boolean, done: (Boolean) -> Unit): Boolean
        /** Gives up the queued call, if any. */
        fun cancelCall()
        fun knows(iphone: Boolean): Boolean
        fun keepStoppedIphoneOut(ms: Long)
        fun forOtherPhone(on: Boolean)
        fun startAndroidAuto()
        /** CarPlay for the iPhone on the module; false when it cannot start. */
        fun startCarPlayOnModule(): Boolean
        fun startClosedCarPlay()
    }

    /** What the service sees at the press. */
    data class Seen(
        val carPlayServing: Boolean,
        val iphoneOnModule: Boolean,
        val androidAutoLive: Boolean,
        val stoppedByUser: Boolean,
        val lastWasCarPlay: Boolean?,
    )

    enum class State { NONE, QUEUED, SENT }

    val policy = KswButtonPolicy(clock)
    private var ticket = 0L
    /** The handover this set up, queued or sent; null when none stands. */
    private var active: KswButtonPolicy.Choice? = null
    private var sent = false

    val state: State @Synchronized get() = when { active == null -> State.NONE; sent -> State.SENT; else -> State.QUEUED }

    /**
     * The WiFi button on the module route. True when this press is handled; false for the 0.25 path (call the last
     * phone, start Android Auto, let CarPlay listen).
     */
    fun press(seen: Seen): Boolean {
        val (choice, queuedTicket) = synchronized(this) {
            val choice = policy.choose(
                carPlayServing = seen.carPlayServing,
                iphoneOnModule = seen.iphoneOnModule,
                androidAutoLive = seen.androidAutoLive,
                stoppedByUser = seen.stoppedByUser,
                lastWasCarPlay = seen.lastWasCarPlay,
                androidPhoneKnown = port.knows(iphone = false),
                iphoneKnown = port.knows(iphone = true),
            )
            AppLog.i("AapService: WiFi button: $choice")
            // A press always supersedes what an earlier one set up, unless a session is on its way.
            if (choice != KswButtonPolicy.Choice.LEAVE) giveUp("another press")
            val queued = when (choice) {
                KswButtonPolicy.Choice.CALL_ANDROID_PHONE -> ask(choice, iphone = false)
                KswButtonPolicy.Choice.CALL_IPHONE -> ask(choice, iphone = true)
                else -> false
            }
            choice to if (queued) ticket else 0L
        }
        return when (choice) {
            KswButtonPolicy.Choice.LEAVE -> true
            KswButtonPolicy.Choice.CARPLAY_ON_MODULE -> port.startCarPlayOnModule()
            KswButtonPolicy.Choice.CALL_ANDROID_PHONE -> commitStart(choice, queuedTicket) { port.startAndroidAuto() }
            KswButtonPolicy.Choice.CALL_IPHONE -> commitStart(choice, queuedTicket) { port.startClosedCarPlay() }
            KswButtonPolicy.Choice.ANDROID_AUTO -> false
        }
    }

    /** Only fires the post-lock start if this press's ticket is still active (not already failed or superseded, RC5-21). */
    private fun commitStart(choice: KswButtonPolicy.Choice, queuedTicket: Long, action: () -> Unit): Boolean {
        if (queuedTicket == 0L) return false
        val stillMine = synchronized(this) { active == choice && ticket == queuedTicket }
        if (!stillMine) return false
        action()
        return true
    }

    /** Under the lock. */
    private fun ask(choice: KswButtonPolicy.Choice, iphone: Boolean): Boolean {
        val mine = ++ticket
        active = choice
        sent = false
        if (!port.call(iphone) { went -> answered(mine, went) }) {
            if (ticket == mine && active == choice) {
                active = null
                sent = false
            }
            policy.cancel()
            AppLog.i("AapService: WiFi button: no ${kind(iphone)} to ask for, so the button does what it did before")
            return false
        }
        // port.call may have answered synchronously (e.g. closed/cancelled); do not set up side effects if already undone.
        if (ticket != mine || active != choice) return false
        if (!iphone) {
            AppLog.i("AapService: WiFi button: CarPlay was stopped, so the last Android phone is asked for; the stopped " +
                "iPhone stays out of CarPlay while the call is on its way and up to ${KswButtonPolicy.HANDOVER_MS / 1000} s after it")
            port.keepStoppedIphoneOut(KswButtonPolicy.HANDOVER_MS)
            // Android Auto waits for another phone than the stopped one: no automatic call goes to the stopped iPhone meanwhile.
            port.forOtherPhone(true)
        } else {
            AppLog.i("AapService: WiFi button: Android Auto was stopped, so the last iPhone is asked for; Android Auto stays stopped")
        }
        return true
    }

    /** From the call-back's thread: whether the call [mine] went out. */
    @Synchronized
    internal fun answered(mine: Long, went: Boolean) {
        val choice = active
        if (mine != ticket || choice == null) return
        if (went) {
            sent = true
            policy.sent()
            if (choice == KswButtonPolicy.Choice.CALL_ANDROID_PHONE) port.keepStoppedIphoneOut(KswButtonPolicy.HANDOVER_MS)
            return
        }
        AppLog.i("AapService: WiFi button: the call for the ${kind(choice == KswButtonPolicy.Choice.CALL_IPHONE)} did not go out, so the handover is undone")
        undo(choice)
        policy.cancel()
    }

    /** A session is live or connecting: whatever the button set up is settled. A call still queued is not sent over it. */
    @Synchronized
    fun sessionLive() {
        policy.sessionLive()
        val choice = active ?: return
        ticket++
        active = null
        if (!sent) port.cancelCall()
        // The service lifts the keep-out and the wait for the other phone itself when it is Android Auto's session.
        if (choice == KswButtonPolicy.Choice.CALL_ANDROID_PHONE) port.forOtherPhone(false)
    }

    /** Under the lock. */
    private fun giveUp(why: String) {
        val choice = active ?: return
        ticket++
        if (!sent) port.cancelCall()
        AppLog.i("AapService: WiFi button: the earlier handover is given up ($why)")
        undo(choice)
    }

    private fun undo(choice: KswButtonPolicy.Choice) {
        active = null
        sent = false
        if (choice == KswButtonPolicy.Choice.CALL_ANDROID_PHONE) {
            port.keepStoppedIphoneOut(0)
            port.forOtherPhone(false)
        }
    }

    private fun kind(iphone: Boolean) = if (iphone) "iPhone" else "Android phone"
}

/**
 * Lock-free retirement authority for a queued or in-flight Executive Bluetooth dial request (R4-07).
 *
 * Call [retire] BEFORE cancelling queued work or joining the start job. Checked on enqueue, queue take,
 * callback dispatch, and atomically at the serial arbiter's pre-write claim boundary so a late enqueue
 * after retirement can never write `AT#CC` bytes.
 */
class KswCallRetirementToken(val attemptId: Long = 0L) {
    private val retiredFlag = AtomicBoolean(false)

    val isRetired: Boolean get() = retiredFlag.get()

    fun retire() {
        retiredFlag.set(true)
    }
}

/**
 * 0.27: the WiFi button's one call of the unit's Bluetooth, queued for [KswCallBack]'s thread. A later request
 * supersedes the waiting one, a cancel or close gives it up; each request is told exactly once whether it went out.
 *
 * 0.28 / R4-07: a request is retired wherever it is, not only while it waits: one the call-back has already taken is
 * retired too (locally or via its [KswCallRetirementToken]), and the call-back may send only after [Request.claim],
 * evaluated atomically right before the UART write inside [KswBluetoothLine]. A request retired before its claim is
 * never sent; one claimed is in the write and goes out (its answer then belongs to no handover and is dropped there).
 */
internal class ButtonCalls {
    class Request(
        val address: String,
        val iphone: Boolean,
        val skipIfActive: Boolean = false,
        val retirement: KswCallRetirementToken? = null,
        val deferWhileStarting: Boolean = false,
        val automatic: Boolean = false,
        val allowRestartRetry: Boolean = false,
        val allowDtRedial: Boolean = false,
        val isDtRedial: Boolean = false,
        val onRestartRetryQueued: (() -> Unit)? = null,
        val confirmIphonePresence: Boolean = false,
        val confirmBaselineSeq: Long = 0L,
        val initialDelayMs: Long = 0L,
        val onResult: ((KswCallBack.CallAddressResult) -> Unit)? = null,
        val done: (Boolean) -> Unit,
    ) {
        @Volatile var linkedSinceMs: Long? = null
        @Volatile var stuckFreed: Boolean = false
        @Volatile var confirmDeadlineMs: Long? = null
        @Volatile var notBeforeMs: Long? = null
        /** Said once that the unit's own Bluetooth is switched off, while this request waits for it. */
        @Volatile var toldBluetoothOff: Boolean = false
        private val finished = AtomicBoolean(false)
        private val state = AtomicInteger(STATE_PENDING)

        val retired: Boolean
            get() {
                val current = state.get()
                if (current == STATE_CLAIMED) return false
                return current == STATE_RETIRED || (retirement?.isRetired == true)
            }

        /** Right before the write: false once retired; after it, retiring no longer stops the write. Lock-free. */
        fun claim(): Boolean {
            if (retirement?.isRetired == true) {
                state.compareAndSet(STATE_PENDING, STATE_RETIRED)
                return false
            }
            if (!state.compareAndSet(STATE_PENDING, STATE_CLAIMED)) return false
            if (retirement?.isRetired == true) {
                state.set(STATE_RETIRED)
                return false
            }
            return true
        }

        /** False when it was already claimed (the write is under way). Lock-free. */
        fun retire(): Boolean =
            state.compareAndSet(STATE_PENDING, STATE_RETIRED) || state.get() == STATE_RETIRED

        fun finish(went: Boolean) { if (finished.compareAndSet(false, true)) done(went) }

        private companion object {
            const val STATE_PENDING = 0
            const val STATE_CLAIMED = 1
            const val STATE_RETIRED = 2
        }
    }

    private var waiting: Request? = null
    /** Taken by the call-back and not answered yet. */
    private var taken: Request? = null
    private var closed = false

    val isWaiting: Boolean @Synchronized get() = waiting != null
    val isWaitingForPresence: Boolean @Synchronized get() = waiting?.confirmIphonePresence == true

    /** False once closed or already retired; the earlier requests, waiting or taken, are retired and told they did not go out. */
    fun offer(request: Request): Boolean {
        val earlier = synchronized(this) {
            if (closed || request.retired) return false
            retireAll().also { waiting = request }
        }
        earlier?.finish(false)
        return true
    }

    /** Takes the next waiting request, dropping and finishing any request already retired by its token. */
    fun take(): Request? {
        val retiredWaiting: Request?
        val active: Request?
        synchronized(this) {
            val w = waiting
            waiting = null
            if (w != null && w.retired) {
                w.retire()
                retiredWaiting = w
                active = null
            } else {
                retiredWaiting = null
                taken = w
                active = w
            }
        }
        retiredWaiting?.finish(false)
        return active
    }

    /** The call-back answers what it took. */
    fun answer(request: Request, went: Boolean) {
        synchronized(this) { if (taken === request) taken = null }
        request.finish(went)
    }

    /**
     * Puts a taken request back into [waiting] when deferred (Bluetooth starting or automatic
     * START_MS/QUIET_MS/GAP_MS window), ONLY if not closed, not retired, and not superseded.
     */
    fun requeueIfCurrent(request: Request): Boolean = synchronized(this) {
        if (closed || request.retired || taken !== request || waiting != null) {
            false
        } else {
            taken = null
            waiting = request
            true
        }
    }

    /** Retires any waiting or taken request bound to [token] without disturbing unrelated requests. */
    fun retireToken(token: KswCallRetirementToken) {
        token.retire()
        val droppedWaiting = synchronized(this) {
            if (taken?.retirement === token) {
                taken?.retire()
            }
            if (waiting?.retirement === token) {
                waiting.also { waiting = null; it?.retire() }
            } else {
                null
            }
        }
        droppedWaiting?.finish(false)
    }

    fun cancel() { synchronized(this) { retireAll() }?.finish(false) }

    fun close() { synchronized(this) { closed = true; retireAll() }?.finish(false) }

    /** Under the lock: retires the taken request (answered by the call-back) and hands back the waiting one. */
    private fun retireAll(): Request? {
        taken?.retire()
        return waiting.also { waiting = null; it?.retire() }
    }
}
