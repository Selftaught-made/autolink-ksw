// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.connection.carplaynative.ksw

import android.content.BroadcastReceiver
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import androidx.core.content.ContextCompat
import com.andrerinas.openheadunit.utils.AppLog
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor

/**
 * When the unit's Bluetooth module lets go of the phone's calls, and only of those. The phone has to connect with its
 * calls first: a phone that refuses them loses its whole Bluetooth link to this module, and Android Auto with it. So the
 * calls go a moment after the session started, once more for a phone that connected them again, and then each time the
 * module announces the phone anew, within a limit.
 */
class CallReleasePolicy {
    enum class Link { SESSION_PHONE, OTHER_PHONE, UNKNOWN }

    private var live = false
    private var dueAt = NEVER
    private var repeat = false
    private var returns = 0
    private var peerRetryUsed = false

    /** Whether a session is currently active. */
    internal val active: Boolean get() = live

    /** Something is still to be sent in this session. */
    val pending: Boolean get() = live && dueAt != NEVER

    /** A session is live. Does nothing when it was already. */
    fun begin(now: Long): Boolean {
        if (live) return false
        live = true
        dueAt = now + FIRST_MS
        repeat = true
        returns = 0
        notSent = 0
        peerRetryUsed = false
        handsFreeWindowAt = Long.MIN_VALUE
        handsFreeReturns = 0
        return true
    }

    /** A verified peer identity arrived after initial retries stopped; schedule one immediate confirmation. */
    fun peerIdentified(now: Long): Boolean {
        if (!live || peerRetryUsed || pending) return false
        peerRetryUsed = true
        notSent = 0
        dueAt = now
        return true
    }

    fun end() { live = false; dueAt = NEVER }

    internal fun remaining(now: Long): Long? = if (pending) (dueAt - now).coerceAtLeast(0L) else null

    private var handsFreeWindowAt = Long.MIN_VALUE
    private var handsFreeReturns = 0

    /**
     * 0.26: the unit's Bluetooth connected a phone's calls (hands-free) during the session. In the car test of 0.25 the
     * phones connected their calls again by themselves, minutes after they were let go, with no announcement on the
     * module (the OnePlus during Android Auto, the iPhone during CarPlay), and every later call landed on this unit with
     * its call box. So they go again, [RETURN_MS] later. A phone that keeps coming back is let go at most
     * [MAX_RETURNS] times in [HANDS_FREE_WINDOW_MS]: no loop with the phone. Apart from the module's own limit.
     */
    fun handsFreeBack(now: Long) {
        if (!live) return
        if (dueAt != NEVER) {
            // Only the scheduled 15 s repeat can be further away than RETURN_MS after startup.
            // A return consumes that slot. Preserve the initial delay, retries and earlier deadlines.
            if (!repeat) dueAt = minOf(dueAt, now + RETURN_MS)
            return
        }
        if (handsFreeWindowAt == Long.MIN_VALUE || now - handsFreeWindowAt >= HANDS_FREE_WINDOW_MS) {
            handsFreeWindowAt = now
            handsFreeReturns = 0
        }
        if (handsFreeReturns >= MAX_RETURNS) return
        handsFreeReturns++
        dueAt = now + RETURN_MS
    }

    /** The module announced the Android phone again. */
    fun phoneBack(now: Long) {
        if (!live || dueAt != NEVER || returns >= MAX_RETURNS) return
        returns++
        dueAt = now + RETURN_MS
    }

    /** True when the calls should be let go now. [held] puts it off: a call on this unit, an iPhone on the module, or a Bluetooth that just restarted. */
    fun release(now: Long, held: Boolean): Boolean {
        if (!pending || now < dueAt || held) return false
        before = dueAt to repeat
        dueAt = if (repeat) now + REPEAT_MS else NEVER
        repeat = false
        return true
    }

    private var before: Pair<Long, Boolean>? = null
    private var notSent = 0

    /** A call veto is a hold, not a failed write. Preserve the initial repeat and the retry budget. */
    fun deferForCall(now: Long) {
        val (_, wasRepeat) = before ?: return
        before = null
        if (!live) return
        repeat = wasRepeat
        dueAt = now + TICK_MS
    }

    /** What [release] gave did not go out: it is due again in a moment, at most [MAX_NOT_SENT] times a session. */
    fun notSent(now: Long) {
        val (_, wasRepeat) = before ?: return
        before = null
        if (!live || notSent >= MAX_NOT_SENT) return
        notSent++
        dueAt = now + TICK_MS
        repeat = wasRepeat
    }

    companion object {
        const val TICK_MS = 1_000L
        const val FIRST_MS = 5_000L
        const val REPEAT_MS = 15_000L
        const val RETURN_MS = 3_000L
        const val MAX_RETURNS = 3
        const val HANDS_FREE_WINDOW_MS = 300_000L
        const val MAX_NOT_SENT = 3
        private const val NEVER = Long.MAX_VALUE

        /**
         * 0.27: whether the unit's hands-free link has this session's phone.
         *
         * Only exact session ownership confirms a phone. Opposite phone types prove a mismatch,
         * but matching phone types cannot prove identity for either Android Auto or CarPlay.
         */
        fun link(linked: String?, own: String?, linkedIsIphone: Boolean = false, carPlay: Boolean = false): Link = when {
            linked == null -> Link.UNKNOWN
            own != null -> if (linked == own) Link.SESSION_PHONE else Link.OTHER_PHONE
            carPlay -> if (linkedIsIphone) Link.UNKNOWN else Link.OTHER_PHONE
            linkedIsIphone -> Link.OTHER_PHONE
            else -> Link.UNKNOWN
        }
    }
}

/**
 * Runs [CallReleasePolicy] during an Android Auto or CarPlay session on a KSW unit. The command goes over [KswBluetoothLine],
 * as only the unit's own Bluetooth app has it.
 *
 * 0.27: a release goes out only on confirmation. The unit's call status must say "no call": unavailable is not "no
 * call", and holds it as a call does. The unit's hands-free link must name this session's phone: the one the module
 * gave the session to, or for Android Auto without that, the phone of the session's Bluetooth handshake. Since 0.29
 * an unknown identity uses the parked fallback. A known other phone still vetoes release. The link is read off main
 * and its answer counts only for the request it was asked for, in the session it was asked in. Each refusal uses one of
 * the policy's few retries ([CallReleasePolicy.notSent]).
 */
class KswCallRelease internal constructor(
    context: Context,
    private val facts: Facts,
    private val io: Executor,
) {
    constructor(context: Context) : this(context, UnitFacts(context.applicationContext.contentResolver, context.applicationContext), Dispatchers.IO.asExecutor())

    /** What the release disconnects on the unit's Bluetooth module for the session phone. */
    internal enum class ReleaseScope {
        /** HFP/PBAP only (`AT#SE`). */
        CALLS_ONLY,
        /** A2DP/AVRCP only (`AT#DA`), used when another phone owns HFP while our verified AA phone holds A2DP. */
        MEDIA_ONLY,
        /** A2DP/AVRCP + HFP/PBAP (`AT#DA` + `AT#SE`), keeping RFCOMM SPP intact (Android Auto with Audio Sink off). */
        CALLS_AND_MEDIA,
        /** Full device disconnect (`AT#CD` + `AT#DA` — HFP + A2DP + AVRCP + SPP; wireless CarPlay). */
        FULL_DEVICE,
    }

    /** What the release looks at, and its one write. */
    internal interface Facts {
        /** The unit's call status: true a call, false none, null unavailable. Main thread. */
        fun calling(): Boolean?
        /** Whether any phone is currently connected on HFP (`ksw_bluetooth != 0`), or null if unknown. */
        fun hfpConnected(): Boolean? = null
        /** The phone on the unit's hands-free link, as [RecentPhones.address] gives it, or null. May block: never on the main thread. */
        fun linked(): String?
        /** Optional second signal, sampled on the same worker as linked(), after the identity lookup. */
        fun callStatus(): Int? = null
        /** Lock-free tri-state vendor call check safe under serialLock (R4-03 / R4-04). */
        fun vendorCallClear(): Boolean {
            val s = try { callStatus() } catch (_: RuntimeException) { null }
            return s != 4 && s != 6
        }
        /** The phone the module gave the session of that kind to, or null. */
        fun leased(carPlay: Boolean): String?
        /** An iPhone on the module (it holds an Android Auto session's release back), or the unit's Bluetooth starting. */
        fun heldBack(carPlay: Boolean): Boolean
        /** 0.29: whether this phone had a CarPlay session here (the call-back's list of iPhones). */
        fun iphone(address: String): Boolean = false
        /** Sends the release, [stillFine] looked at in one step with the line's other senders; null when that said no. */
        fun send(stillFine: () -> Boolean): Boolean?
        /**
         * Targeted release overload: [target] pins the command to the confirmed 12-hex session phone address when known,
         * and [dropMedia] also disconnects A2DP/AVRCP (used for wireless CarPlay, which runs over Wi-Fi once live).
         */
        fun send(target: String?, dropMedia: Boolean, stillFine: () -> Boolean): Boolean? = send(stillFine)
        /** Scoped release overload distinguishing calls-only, calls+media (AA with sink off), and full device (CarPlay). */
        fun send(target: String?, scope: ReleaseScope, stillFine: () -> Boolean): Boolean? =
            send(target, scope != ReleaseScope.CALLS_ONLY, stillFine)
        /**
         * R4-03: split pre-write check so blocking vendor lookups ([blockingStillFine], e.g. `linked()`) run
         * outside `serialLock`, while non-blocking [preWriteStillFine] runs immediately before EACH UART write
         * inside [KswBluetoothLine.sendIf] after acquiring `serialLock` and waiting the minimum gap.
         */
        fun send(
            target: String?,
            scope: ReleaseScope,
            preWriteStillFine: () -> Boolean,
            blockingStillFine: () -> Boolean,
        ): Boolean? = send(target, scope) { blockingStillFine() && preWriteStillFine() }
    }

    private val app = context.applicationContext
    private val handler = Handler(Looper.getMainLooper())
    private val policy = CallReleasePolicy()
    private val tick = object : Runnable { override fun run() = look() }

    /** Honest release observation state (E03 / R3 / RC10-05): never claims target A2DP detach from pre-write state. */
    enum class ReleaseOutcomeState {
        IDLE,
        COMMAND_ISSUED_UNCONFIRMED,
        /** Global ksw_bluetooth observed idle on a later check; per-target A2DP detach remains hardware-unverified. */
        OBSERVED_HFP_IDLE_A2DP_UNCONFIRMED,
        EXHAUSTED_UNCONFIRMED,
    }

    @Volatile private var carPlay = false
    @Volatile private var releaseMedia = false
    /** Android Auto's verified session peer, when corroborated. Written on Main, read on worker. */
    @Volatile private var peer: String? = null
    @Volatile private var peerGeneration = 0L
    @Volatile private var peerConflict = false
    @Volatile private var allowLeaseFallback = true
    private val beginGeneration = java.util.concurrent.atomic.AtomicLong(0L)
    @Volatile private var conflictEpoch = 0L
    /** The callback this one put on the module: only that one is taken off again. */
    private var back: (() -> Unit)? = null

    /** Listens to the unit's Bluetooth app for the phone's calls connecting again; only while a session is live. */
    private var listening: BroadcastReceiver? = null

    /** The confirmation under way, or 0; an answer for any other is dropped. Written on Main, read on worker. */
    @Volatile private var asking = 0L
    private var asks = 0L
    @Volatile private var askedAt = 0L
    @Volatile private var sessionGeneration = 0L
    @Volatile private var activeSession = false
    private var lastSentAt = Long.MIN_VALUE
    @Volatile internal var lastReleaseState: ReleaseOutcomeState = ReleaseOutcomeState.IDLE
        private set
    private var unknownLogged = false
    private var heldBackLogged = false
    private var vendorBusy = false
    private var settleUntil = 0L
    @Volatile private var callGeneration = 0L
    private val timeline = CallTimeline { AppLog.i(it) }

    private sealed class ConfirmOutcome(val status: Int?) {
        class CallBusy(status: Int?) : ConfirmOutcome(status)
        class IdentityConflict(status: Int?) : ConfirmOutcome(status)
        class OtherPhone(status: Int?) : ConfirmOutcome(status)
        class NoTarget(status: Int?) : ConfirmOutcome(status)
        class Stale(status: Int?) : ConfirmOutcome(status)
        class Attempted(
            status: Int?,
            val scope: ReleaseScope,
            val link: CallReleasePolicy.Link,
            val hfpUp: Boolean?,
            val serialWriteAccepted: Boolean,
        ) : ConfirmOutcome(status)
    }

    /**
     * [carPlay]: the session's phone is the iPhone on the module, so that iPhone does not hold the calls back.
     * [peer]: Android Auto's verified session peer, if known.
     * [peerQuarantined]: R3 — when true, `AapService` quarantined ambiguous/conflicting socket identity so
     * [KswCallRelease] must NOT fall back to an unrelated module lease.
     */
    fun begin(
        carPlay: Boolean = false,
        peer: String? = null,
        releaseMedia: Boolean = false,
        peerQuarantined: Boolean = false,
        allowLeaseFallback: Boolean = true,
    ) {
        val myBeginEpoch = beginGeneration.incrementAndGet()
        if (facts is UnitFacts) {
            KswStatus.ensureCallStatusPolling()
            KswBluetoothLine.registerCallingResolver(this, app.contentResolver)
        }
        // R3 / N2: invalidate any in-flight worker proof synchronously before handler scheduling.
        if (peerQuarantined) {
            conflictEpoch = myBeginEpoch
            peerConflict = true
            peerGeneration++
            asking = 0
        }
        handler.post {
            if (policy.begin(SystemClock.elapsedRealtime())) {
                sessionGeneration++
                activeSession = true
                this.carPlay = carPlay
                this.releaseMedia = releaseMedia
                this.peer = RecentPhones.address(peer)
                this.allowLeaseFallback = allowLeaseFallback
                peerGeneration++
                // N2: never allow an older queued begin(false) to clear a newer synchronous markPeerConflict()!
                peerConflict = peerQuarantined || (conflictEpoch >= myBeginEpoch)
                asking = 0
                lastSentAt = Long.MIN_VALUE
                lastReleaseState = ReleaseOutcomeState.IDLE
                unknownLogged = false
                heldBackLogged = false
                vendorBusy = false
                settleUntil = 0L
                timeline.begin()
                lateinit var back: () -> Unit
                // A post that comes after the session's end, or after the next session began, does nothing.
                back = { handler.post { if (this.back === back) { policy.phoneBack(SystemClock.elapsedRealtime()); look() } }; Unit }
                this.back = back
                KswModule.setPhoneCallback(carPlay, back)
                listen()
                look()
            } else if (peerQuarantined) {
                conflictEpoch = maxOf(conflictEpoch, myBeginEpoch)
                peerConflict = true
                peerGeneration++
                asking = 0
            }
        }
    }

    /**
     * Supplies a corroborated Bluetooth address discovered after [begin] (for example from bonded GAL
     * `BluetoothPairingRequest`).
     *
     * R3 / N2: bumps [peerGeneration] and sets [peerConflict] SYNCHRONOUSLY before posting to Main so an
     * already-running worker inside `stillFine()` cannot slip through a queued-Main-looper window, while
     * preserving `hadAsking` for retry restoration and keeping permanent `peerConflict` latched.
     */
    fun updatePeer(peer: String?) {
        val normalized = RecentPhones.address(peer) ?: return
        val prior = this.peer
        val clearedAskingSync: Boolean
        if (prior != null && prior != normalized) {
            // Immediate synchronous conflict fence visible to any worker inside stillFine().
            conflictEpoch = beginGeneration.get()
            peerConflict = true
            peerGeneration++
            clearedAskingSync = asking != 0L
            asking = 0
        } else if (prior == null) {
            // Immediate synchronous invalidation of any in-flight proof computed while peer was null.
            peerGeneration++
            clearedAskingSync = asking != 0L
            asking = 0
        } else {
            clearedAskingSync = false
        }
        handler.post {
            if (!policy.active || peerConflict) return@post
            val current = this.peer
            if (current != null) {
                if (current != normalized) {
                    conflictEpoch = beginGeneration.get()
                    peerConflict = true
                    peerGeneration++
                    asking = 0
                    AppLog.w("CarPlayKsw: late session peer contradicts established peer; invalidating pending release")
                }
                return@post
            }
            this.peer = normalized
            peerGeneration++
            val hadAsking = clearedAskingSync || asking != 0L
            asking = 0
            val now = SystemClock.elapsedRealtime()
            if (hadAsking) {
                policy.notSent(now)
            }
            if (policy.peerIdentified(now)) {
                AppLog.i("CarPlayKsw: verified session Bluetooth peer arrived late; scheduling fresh release check")
            }
            look()
        }
    }

    /** Marks the active session's peer identity permanently conflicting synchronously and on Main (R3 / N2). */
    fun markPeerConflict() {
        val epoch = beginGeneration.get()
        conflictEpoch = epoch
        peerConflict = true
        peerGeneration++
        asking = 0
        handler.post {
            if (conflictEpoch >= epoch) {
                peerConflict = true
                peerGeneration++
                asking = 0
            }
        }
    }

    fun end() {
        // R3 / N2: invalidate any in-flight worker proof synchronously and advance begin epoch.
        if (facts is UnitFacts) {
            KswBluetoothLine.unregisterCallingResolver(this)
        }
        beginGeneration.incrementAndGet()
        sessionGeneration++
        peerGeneration++
        activeSession = false
        asking = 0
        handler.post {
            handler.removeCallbacks(tick)
            sessionGeneration++
            peerGeneration++
            activeSession = false
            policy.end()
            this.peer = null
            this.allowLeaseFallback = true
            peerConflict = false
            lastSentAt = Long.MIN_VALUE
            lastReleaseState = ReleaseOutcomeState.IDLE
            // A confirmation still on its way is for the session that ended.
            asking = 0
            listening?.let { runCatching { app.unregisterReceiver(it) } }
            listening = null
            val mine = back ?: return@post
            back = null
            KswModule.clearPhoneCallback(mine)
        }
    }

    /**
     * The unit's own Bluetooth app sends [HANDS_FREE_CONNECTED] within milliseconds of each hands-free link it gets (seen
     * at every one in the car test of 0.25). No extras are read. Another app could send it too: it only brings a let-go
     * forward, which is still confirmed as any other and is limited by [CallReleasePolicy.handsFreeBack].
     *
     * Broadcasts are hints only. A start can delay a write and invalidate a pending lookup. An end cannot
     * authorize a write or shorten the hold. No broadcast extras are read.
     */
    private fun listen() {
        if (listening != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context?, intent: Intent?) {
                if (listening !== this) return
                val now = SystemClock.elapsedRealtime()
                when (intent?.action) {
                    HANDS_FREE_CONNECTED -> {
                        AppLog.i("CarPlayKsw: this unit's Bluetooth connected a phone's calls again during the session")
                        timeline.handsFree(now)
                        if (asking != 0L) {
                            // The worker may have read the old link. Discard its answer, then confirm
                            // again under the same bounded retry policy as a changed identity.
                            asking = 0
                            policy.notSent(now)
                            AppLog.i("CarPlayKsw: HFP changed during confirmation at ${now}ms elapsed")
                            look()
                            return
                        }
                        val previous = policy.remaining(now)
                        policy.handsFreeBack(now)
                        val delay = policy.remaining(now)
                        if (delay != previous) {
                            AppLog.i("CarPlayKsw: HFP return at ${now}ms elapsed, release check in ${delay}ms")
                            look()
                        }
                    }
                    HANDS_FREE_DISCONNECTED -> {
                        // On KSW/gocsdk, when Android holds A2DP without HFP, gocsdk retries HFP every ~3 s,
                        // fails, and emits net.easyconn.bt.notconnected without ever sending HANDS_FREE_CONNECTED.
                        // Ignore disconnects caused by our own recent release, and share the bounded retry budget.
                        if (!carPlay && releaseMedia && asking == 0L &&
                            (lastSentAt == Long.MIN_VALUE || now - lastSentAt >= OWN_RELEASE_QUIET_MS)
                        ) {
                            val previous = policy.remaining(now)
                            policy.handsFreeBack(now)
                            val delay = policy.remaining(now)
                            if (delay != previous) {
                                AppLog.i("CarPlayKsw: unsolicited BT disconnect during media-release session at ${now}ms elapsed, release check in ${delay}ms")
                                look()
                            }
                        }
                    }
                    CALL_ON -> {
                        KswSettingsCallCache.noteCallOn()
                        callGeneration++
                        settleUntil = now + CallReleasePolicy.TICK_MS
                        timeline.call(now)
                    }
                    CALL_OFF -> {
                        KswSettingsCallCache.noteCallOff()
                        timeline.hungUp(now)
                    }
                }
            }
        }
        listening = receiver
        val filter = IntentFilter(HANDS_FREE_CONNECTED).apply {
            addAction(HANDS_FREE_DISCONNECTED)
            addAction(CALL_ON)
            addAction(CALL_OFF)
        }
        runCatching {
            ContextCompat.registerReceiver(app, receiver, filter, null, handler, ContextCompat.RECEIVER_EXPORTED)
        }.onFailure { listening = null; AppLog.w("CarPlayKsw: the unit's hands-free news cannot be listened to: ${it.javaClass.simpleName}") }
    }

    private fun look() {
        handler.removeCallbacks(tick)
        val now = SystemClock.elapsedRealtime()
        if (asking != 0L) {
            if (now - askedAt < CONFIRM_LIMIT_MS) {
                handler.postDelayed(tick, CallReleasePolicy.TICK_MS)
                return
            }
            asking = 0
            AppLog.i("CarPlayKsw: the unit did not say in time which phone its hands-free link has, so the calls are not let go of now")
            policy.notSent(now)
        }
        val calling = facts.calling()
        if (calling == null && !unknownLogged) {
            unknownLogged = true
            AppLog.i("CarPlayKsw: this unit's call status is unavailable, so the phone's calls are left as they are until it is known")
        }
        if (calling == true && policy.pending) timeline.held()
        val heldBack = facts.heldBack(carPlay)
        if (!heldBack) {
            heldBackLogged = false
        } else if (policy.pending && calling == false && now >= settleUntil && policy.remaining(now) == 0L && !heldBackLogged) {
            heldBackLogged = true
            AppLog.i("CarPlayKsw: hands-free release is held back (iPhone on module or Bluetooth starting)")
        }
        if (policy.release(now, calling != false || now < settleUntil || heldBack)) confirm(now)
        if (policy.pending || asking != 0L) {
            val remaining = policy.remaining(now) ?: 0L
            val delay = if (remaining in 1L until CallReleasePolicy.TICK_MS) remaining else CallReleasePolicy.TICK_MS
            handler.postDelayed(tick, delay)
        }
    }

    /**
     * Confirms hands-free ownership and executes any targeted serial write off the main thread
     * (RC10-05 & RC10-06), revalidating live HFP owner, lease, call status, and session generation
     * atomically inside the serial gate (and between multi-command writes).
     */
    private fun confirm(now: Long) {
        val mine = ++asks
        val sessionGen = sessionGeneration
        val generation = callGeneration
        val peerGen = peerGeneration
        val isCarPlay = carPlay
        val shouldReleaseMedia = releaseMedia
        val sessionPeer = peer
        val priorVendorBusy = vendorBusy
        asking = mine
        askedAt = now
        val ask = Runnable {
            val outcome = runConfirmationOnWorker(
                mine = mine,
                sessionGen = sessionGen,
                generation = generation,
                peerGen = peerGen,
                isCarPlay = isCarPlay,
                shouldReleaseMedia = shouldReleaseMedia,
                sessionPeer = sessionPeer,
                priorVendorBusy = priorVendorBusy,
            )
            handler.post { confirmed(mine, sessionGen, generation, peerGen, outcome) }
        }
        try { io.execute(ask) } catch (_: RejectedExecutionException) {
            handler.post { confirmed(mine, sessionGen, generation, peerGen, ConfirmOutcome.NoTarget(null)) }
        }
    }

    private fun runConfirmationOnWorker(
        mine: Long,
        sessionGen: Long,
        generation: Long,
        peerGen: Long,
        isCarPlay: Boolean,
        shouldReleaseMedia: Boolean,
        sessionPeer: String?,
        priorVendorBusy: Boolean,
    ): ConfirmOutcome {
        if (mine != asking || sessionGen != sessionGeneration || peerGen != peerGeneration || !activeSession) {
            return ConfirmOutcome.Stale(null)
        }
        if (peerConflict) {
            return ConfirmOutcome.IdentityConflict(null)
        }
        val hfpUp = try { facts.hfpConnected() } catch (_: RuntimeException) { null }
        // When ksw_bluetooth == 0 (no live HFP link), wits_pms connectedAddr retains the last
        // disconnected phone and must not be mistaken for a live hands-free owner.
        val linked = if (hfpUp == false) null else try { facts.linked() } catch (_: RuntimeException) { null }
        val status = try { facts.callStatus() } catch (_: RuntimeException) { null }
        val vendorClear = try { facts.vendorCallClear() } catch (_: RuntimeException) { false }
        val busyNow = when (status) {
            4, 6 -> true
            0, 7 -> false
            else -> priorVendorBusy || !vendorClear
        }
        if (busyNow || callGeneration != generation) {
            return ConfirmOutcome.CallBusy(status)
        }
        val leased = try { facts.leased(isCarPlay) } catch (_: RuntimeException) { null }
        // N2: when allowLeaseFallback is false and sessionPeer is still unresolved, never borrow an unrelated module lease!
        if (!allowLeaseFallback && sessionPeer == null) {
            return ConfirmOutcome.NoTarget(status)
        }
        // E03 / RC10-06: if both module lease and session peer are known and disagree, fail safe.
        if (leased != null && sessionPeer != null && leased != sessionPeer) {
            return ConfirmOutcome.IdentityConflict(status)
        }
        val own = if (allowLeaseFallback) (leased ?: sessionPeer) else sessionPeer
        val link = CallReleasePolicy.link(linked, own, linked != null && facts.iphone(linked), isCarPlay)
        val mediaOnlyForOwn = link == CallReleasePolicy.Link.OTHER_PHONE && !isCarPlay && shouldReleaseMedia && own != null
        if (link == CallReleasePolicy.Link.OTHER_PHONE && !mediaOnlyForOwn) {
            return ConfirmOutcome.OtherPhone(status)
        }
        // Pin every disconnect command to a confirmed session phone address so an unrelated phone is never touched.
        val target = own ?: linked.takeIf { link == CallReleasePolicy.Link.SESSION_PHONE }
            ?: return ConfirmOutcome.NoTarget(status)
        if (mine != asking || sessionGen != sessionGeneration || peerGen != peerGeneration || peerConflict ||
            !activeSession || SystemClock.elapsedRealtime() - askedAt >= CONFIRM_LIMIT_MS
        ) {
            return ConfirmOutcome.Stale(status)
        }
        val scope = when {
            mediaOnlyForOwn -> ReleaseScope.MEDIA_ONLY
            isCarPlay -> ReleaseScope.FULL_DEVICE
            shouldReleaseMedia -> ReleaseScope.CALLS_AND_MEDIA
            else -> ReleaseScope.CALLS_ONLY
        }
        val touchesHfp = scope != ReleaseScope.MEDIA_ONLY
        // E03 / RC10-06 / R4-03: execute each serial write off Main through KswBluetoothLine's unified arbiter.
        // Non-blocking pre-write checks (session/peer generation, deadline, CALLING, atomic vendor call snapshot,
        // heldBack, peer/lease/HFP state) run inside serialLock immediately before EACH command write (AT#CD,
        // AT#DA, AT#SE); potentially blocking wits_pms linked() verification runs outside serialLock before each write.
        val preWriteStillFine: () -> Boolean = {
            var ok = true
            if (sessionGeneration != sessionGen || peerGeneration != peerGen || peerConflict ||
                !activeSession || asking != mine
            ) ok = false
            // R3: enforce confirmation deadline and fresh non-blocking call safety right before each write.
            if (ok && SystemClock.elapsedRealtime() - askedAt >= CONFIRM_LIMIT_MS) ok = false
            if (ok && (callGeneration != generation || facts.calling() != false || facts.heldBack(isCarPlay))) ok = false
            if (ok && !try { facts.vendorCallClear() } catch (_: RuntimeException) { false }) ok = false
            if (ok) {
                val livePeer = peer
                if (!allowLeaseFallback && livePeer == null) ok = false
                if (livePeer != null && livePeer != target) ok = false
            }
            if (ok) {
                val liveLeased = try { facts.leased(isCarPlay) } catch (_: RuntimeException) { null }
                if (liveLeased != null && liveLeased != target) ok = false
                if (leased != null && sessionPeer == null && liveLeased == null) ok = false
            }
            if (ok && touchesHfp) {
                val liveHfp = try { facts.hfpConnected() } catch (_: RuntimeException) { null }
                if (hfpUp != null && liveHfp == null) ok = false
                if (hfpUp == false && liveHfp == true) ok = false
            }
            ok
        }
        val blockingStillFine: () -> Boolean = {
            var ok = true
            if (touchesHfp) {
                val liveHfp = try { facts.hfpConnected() } catch (_: RuntimeException) { null }
                if (hfpUp != null && liveHfp == null) ok = false
                if (hfpUp == false && liveHfp == true) ok = false
                if (ok && liveHfp != false) {
                    val liveLinked = try { facts.linked() } catch (_: RuntimeException) { null }
                    if (linked != null && liveLinked == null) ok = false
                    if (liveLinked != null && liveLinked != target) ok = false
                }
            }
            ok
        }
        val serialWriteAccepted = facts.send(target, scope, preWriteStillFine, blockingStillFine) == true
        if (!serialWriteAccepted) {
            val postStatus = try { facts.callStatus() } catch (_: RuntimeException) { null }
            val postVendorClear = try { facts.vendorCallClear() } catch (_: RuntimeException) { false }
            val postCalling = try { facts.calling() } catch (_: RuntimeException) { null }
            if (!postVendorClear || postCalling != false || callGeneration != generation) {
                return ConfirmOutcome.CallBusy(postStatus ?: status)
            }
        }
        return ConfirmOutcome.Attempted(status, scope, link, hfpUp, serialWriteAccepted)
    }

    private fun confirmed(mine: Long, sessionGen: Long, generation: Long, peerGen: Long, outcome: ConfirmOutcome) {
        // Ended, replaced, peer changed, given up, or another request since.
        if (mine != asking || sessionGen != sessionGeneration || peerGen != peerGeneration || !policy.active) return
        val elapsed = SystemClock.elapsedRealtime() - askedAt
        if (elapsed >= CONFIRM_LIMIT_MS) {
            look() // use the same timeout path even when the answer beats a delayed tick
            return
        }
        asking = 0
        val now = SystemClock.elapsedRealtime()
        val wasBusy = vendorBusy
        when (outcome.status) {
            4, 6 -> vendorBusy = true
            0, 7 -> vendorBusy = false
        }
        val changed = callGeneration != generation
        if (outcome is ConfirmOutcome.CallBusy || vendorBusy || changed) {
            if (!wasBusy || changed) AppLog.i("CarPlayKsw: release held for call activity at ${now}ms elapsed")
            policy.deferForCall(now)
            look()
            return
        }
        when (outcome) {
            is ConfirmOutcome.Stale -> Unit
            is ConfirmOutcome.IdentityConflict -> {
                AppLog.w("CarPlayKsw: module lease and session peer disagree; skipping Bluetooth release")
                policy.notSent(now)
                if (!policy.pending && lastReleaseState == ReleaseOutcomeState.COMMAND_ISSUED_UNCONFIRMED) {
                    lastReleaseState = ReleaseOutcomeState.EXHAUSTED_UNCONFIRMED
                }
            }
            is ConfirmOutcome.OtherPhone -> {
                AppLog.i("CarPlayKsw: the calls are not let go of now: the unit's hands-free link has another phone than this session's")
                policy.notSent(now)
            }
            is ConfirmOutcome.NoTarget -> {
                AppLog.i("CarPlayKsw: the unit does not identify this session's phone; skipping untargeted release and retrying")
                policy.notSent(now)
            }
            is ConfirmOutcome.Attempted -> {
                // R3: if a previous command was issued and THIS later observation sees global HFP idle,
                // mark HFP idle observed (per-target A2DP detach remains unobservable via ksw_bluetooth).
                if (lastSentAt != Long.MIN_VALUE && outcome.hfpUp == false &&
                    lastReleaseState == ReleaseOutcomeState.COMMAND_ISSUED_UNCONFIRMED
                ) {
                    lastReleaseState = ReleaseOutcomeState.OBSERVED_HFP_IDLE_A2DP_UNCONFIRMED
                }
                if (outcome.link == CallReleasePolicy.Link.UNKNOWN) {
                    AppLog.i("CarPlayKsw: the unit's HFP link is ${if (outcome.hfpUp == false) "idle" else "unreported"}; targeting confirmed session phone")
                }
                if (outcome.serialWriteAccepted) {
                    lastSentAt = now
                    // E03 / R3 / RC10-05: a serial write proves command dispatch only, never post-write profile detach.
                    lastReleaseState = ReleaseOutcomeState.COMMAND_ISSUED_UNCONFIRMED
                }
                val label = when (outcome.scope) {
                    ReleaseScope.FULL_DEVICE -> " (calls + media)"
                    ReleaseScope.CALLS_AND_MEDIA -> " (calls + media, SPP kept)"
                    ReleaseScope.MEDIA_ONLY -> " (media only; other phone kept on HFP)"
                    ReleaseScope.CALLS_ONLY -> ""
                }
                AppLog.i(
                    "CarPlayKsw: calls let go of by this unit's Bluetooth: " +
                        "${if (outcome.serialWriteAccepted) "asked (serial write accepted; profile state pending vendor)" else "not sent, tried again in a moment"}$label"
                )
                if (!outcome.serialWriteAccepted) {
                    policy.notSent(now)
                    if (!policy.pending && lastReleaseState != ReleaseOutcomeState.OBSERVED_HFP_IDLE_A2DP_UNCONFIRMED) {
                        lastReleaseState = ReleaseOutcomeState.EXHAUSTED_UNCONFIRMED
                    }
                }
            }
            is ConfirmOutcome.CallBusy -> Unit
        }
        look()
    }

    private class UnitFacts(private val resolver: ContentResolver, private val context: Context) : Facts {
        override fun calling(): Boolean? = when (KswSettingsCallCache.readCalling(resolver)) {
            KswSettingsCallCache.CallingRead.ACTIVE -> true
            KswSettingsCallCache.CallingRead.CLEAR -> false
            KswSettingsCallCache.CallingRead.NOT_FOUND,
            KswSettingsCallCache.CallingRead.UNAVAILABLE -> null
        }

        override fun hfpConnected(): Boolean? = when (KswSettingsCallCache.readHfp(resolver)) {
            KswSettingsCallCache.HfpRead.CONNECTED -> true
            KswSettingsCallCache.HfpRead.DISCONNECTED -> false
            KswSettingsCallCache.HfpRead.NOT_FOUND,
            KswSettingsCallCache.HfpRead.UNAVAILABLE -> null
        }

        override fun linked(): String? = RecentPhones.address(KswStatus.string(CONNECTED_ADDRESS))

        override fun callStatus(): Int? {
            val sample = KswStatus.vendorCallSample(requireWhenAbsent = KswStatus.isVendorCallStatusRequired())
            return when (sample.state) {
                KswStatus.VendorCallState.ACTIVE -> sample.rawStatus?.takeIf { it == 4 || it == 6 } ?: 4
                KswStatus.VendorCallState.CLEAR -> sample.rawStatus
                KswStatus.VendorCallState.UNKNOWN_OR_STALE -> null
            }
        }

        override fun vendorCallClear(): Boolean =
            KswStatus.vendorCallState(requireWhenAbsent = KswStatus.isVendorCallStatusRequired()) == KswStatus.VendorCallState.CLEAR

        override fun leased(carPlay: Boolean): String? = RecentPhones.address(KswModule.sessionPhone(carPlay))

        override fun iphone(address: String): Boolean = runCatching {
            context.getSharedPreferences(CALL_BACK_PREFS, Context.MODE_PRIVATE).getStringSet(IPHONES, emptySet()).orEmpty()
                .any { RecentPhones.address(it) == address }
        }.getOrDefault(false)

        override fun heldBack(carPlay: Boolean): Boolean =
            (!carPlay && KswModule.iphoneConnected) || KswBluetoothLine.startingCheck()

        override fun send(stillFine: () -> Boolean): Boolean? = send(target = null, scope = ReleaseScope.CALLS_ONLY, stillFine = stillFine)

        override fun send(target: String?, dropMedia: Boolean, stillFine: () -> Boolean): Boolean? = send(
            target = target,
            scope = if (dropMedia && target != null) ReleaseScope.FULL_DEVICE else ReleaseScope.CALLS_ONLY,
            stillFine = stillFine,
        )

        override fun send(target: String?, scope: ReleaseScope, stillFine: () -> Boolean): Boolean? =
            send(target = target, scope = scope, preWriteStillFine = stillFine, blockingStillFine = { true })

        override fun send(
            target: String?,
            scope: ReleaseScope,
            preWriteStillFine: () -> Boolean,
            blockingStillFine: () -> Boolean,
        ): Boolean? {
            if (target.isNullOrEmpty()) return false
            fun sendCommand(command: String): SerialSendOutcome {
                if (!blockingStillFine() || !preWriteStillFine()) return SerialSendOutcome.VETOED
                return KswBluetoothLine.sendIf(command, beforeWrite = preWriteStillFine)
            }
            return when (scope) {
                ReleaseScope.FULL_DEVICE -> {
                    // CarPlay: AT#CD<addr> drops HFP + A2DP + SPP (iAP2 RFCOMM), and AT#DA<addr> drops AVRCP,
                    // closing the Bluetooth ACL link completely for the confirmed session iPhone.
                    // Each command is individually arbitrated at the serial pre-write boundary (R4-03).
                    val device = sendCommand(KswBluetoothLine.DISCONNECT_DEVICE + target)
                    if (device != SerialSendOutcome.SENT) return if (device == SerialSendOutcome.VETOED) null else false
                    val media = sendCommand(KswBluetoothLine.RELEASE_MEDIA + target)
                    media == SerialSendOutcome.SENT
                }
                ReleaseScope.CALLS_AND_MEDIA -> {
                    // Android Auto (Audio Sink off): drop A2DP/AVRCP first so gocsdk does not see A2DP without
                    // HFP and arm its 3 s hfp_connect timer, then drop HFP/PBAP while leaving RFCOMM SPP intact.
                    // Each command is individually arbitrated at the serial pre-write boundary (R4-03).
                    val media = sendCommand(KswBluetoothLine.RELEASE_MEDIA + target)
                    if (media != SerialSendOutcome.SENT) return if (media == SerialSendOutcome.VETOED) null else false
                    val calls = sendCommand(KswBluetoothLine.RELEASE_CALLS + target)
                    calls == SerialSendOutcome.SENT
                }
                ReleaseScope.MEDIA_ONLY -> when (sendCommand(KswBluetoothLine.RELEASE_MEDIA + target)) {
                    SerialSendOutcome.VETOED -> null
                    SerialSendOutcome.SENT -> true
                    SerialSendOutcome.FAILED_NONE_WRITTEN, SerialSendOutcome.FAILED_PARTIAL -> false
                }
                ReleaseScope.CALLS_ONLY -> when (sendCommand(KswBluetoothLine.RELEASE_CALLS + target)) {
                    SerialSendOutcome.VETOED -> null
                    SerialSendOutcome.SENT -> true
                    SerialSendOutcome.FAILED_NONE_WRITTEN, SerialSendOutcome.FAILED_PARTIAL -> false
                }
            }
        }
    }

    companion object {
        /** Sent by the unit's Bluetooth app (com.wits.ksw.bt) on a hands-free link; [HANDS_FREE_DISCONNECTED] on its end. */
        const val HANDS_FREE_CONNECTED = "net.easyconn.bt.connected"
        /** Sent by the unit's Bluetooth app when HFP disconnects or an automatic HFP connect attempt fails. */
        const val HANDS_FREE_DISCONNECTED = "net.easyconn.bt.notconnected"
        /** The vendor reports a call on its hands-free link and its end. */
        const val CALL_ON = "com.wits.bt.onCallSucceed"
        const val CALL_OFF = "com.wits.bt.onHangUp"
        /** Maintained by com.wits.ksw.bt: 1 while any phone holds HFP, 0 otherwise. */
        const val ON_PHONE = "ksw_bluetooth"
        /** The unit's status for the phone on its Bluetooth; it named the new phone about 2.5 s after a switch in the car test. */
        const val CONNECTED_ADDRESS = "connectedAddr"
        /** [KswCallBack]'s own preferences and its set of iPhones. */
        private const val CALL_BACK_PREFS = "carplay_ksw"
        private const val IPHONES = "iphones"
        /** How long the link's answer is waited for before the request counts as not sent. */
        const val CONFIRM_LIMIT_MS = 2_000L
        /** Cooldown after our own disconnect command so our own HFP drop broadcast never re-triggers release. */
        const val OWN_RELEASE_QUIET_MS = 4_000L
    }
}

/**
 * 0.30 (I-5): one line for each call event this unit's Bluetooth reports during a session, with times from the monotonic
 * clock. It records no number, name or address and reads no extras. The unit reporting a call means the call is on the
 * unit's hands-free link. Whether its audio then plays in the car or on the phone is not visible to this app, and no line
 * says it is. Calls that stay with the phone (or go to the car's own Bluetooth) never reach this unit and are not seen.
 * Main thread.
 */
internal class CallTimeline(private val log: (String) -> Unit) {
    private var handsFreeAt: Long? = null
    private var callAt: Long? = null
    private var calls = 0
    private var heldLogged = false

    fun begin() { handsFreeAt = null; callAt = null; calls = 0; heldLogged = false }

    fun handsFree(now: Long) { if (callAt == null) handsFreeAt = now }

    fun call(now: Long) {
        if (callAt != null) return
        calls++
        callAt = now
        heldLogged = false
        val after = handsFreeAt?.let { ", ${now - it} ms after the phone's calls came to this unit" } ?: ""
        log("CarPlayKsw: call $calls of the session is on this unit's hands-free link (the unit reports it)$after; " +
            "where its sound plays is not known here")
    }

    /** The release found a call on: it waits. Once per call. */
    fun held() {
        if (callAt == null || heldLogged) return
        heldLogged = true
        log("CarPlayKsw: call $calls: the phone's calls are not let go of while it lasts")
    }

    fun hungUp(now: Long) {
        val at = callAt
        if (at == null) {
            log("CarPlayKsw: this unit reports a call ended that began before this session followed it")
            return
        }
        callAt = null
        handsFreeAt = null
        log("CarPlayKsw: call $calls ended after ${now - at} ms on this unit's hands-free link; the phone's calls are let go of once the unit is idle")
    }
}
