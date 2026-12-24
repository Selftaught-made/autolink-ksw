// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.connection.carplaynative.ksw

import java.io.Closeable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Runs [ZjModuleRouter] on its own thread for as long as wireless CarPlay listens. While one is [current], the Android
 * Auto carrier takes its links from [takeAndroidAuto] instead of dialling the module's socket itself.
 *
 * It starts by listening only: the control line is read so that a phone is not missed, but the data socket stays
 * untouched until [ready].
 *
 * @param busy true while a CarPlay session is live
 * @param stopContacts ends the unit's own copy of the iPhone's contacts, false when that could not be sent; on the module's thread
 * @param onCarPlayLive told when a CarPlay session goes live, and when it ends or this closes; on the module's thread
 */
class KswModule(
    openControl: () -> ZjControlPort?,
    openData: () -> ZjSharedStream?,
    private val busy: () -> Boolean,
    onCarPlay: (ZjSharedStream.Lease) -> Unit,
    private val log: (String) -> Unit,
    private val clock: () -> Long,
    private val stopContacts: () -> Boolean = { true },
    private val onCarPlayLive: (Boolean) -> Unit = {},
    private val carPlayAdmitted: (observedIphoneMac: String?) -> Boolean = {
        KswModule.carPlayAdmitted?.invoke(it) != false
    },
) : Closeable {
    enum class LeaseProtocol {
        ANDROID_AUTO,
        CARPLAY,
    }

    /**
     * Single immutable offer published when [ZjModuleRouter] lends the shared socket (R4-01).
     * Carries the exact [observedMac] and monotonic [generation] from the router step so the
     * carrier revalidates the exact offer instead of reading a stale global snapshot.
     */
    data class LeaseOffer(
        val lease: ZjSharedStream.Lease,
        val protocol: LeaseProtocol,
        val observedMac: String?,
        val generation: Long,
    ) {
        val active: Boolean get() = lease.active
    }

    private data class RouterSnapshot(
        val iphoneConnected: Boolean = false,
        val androidConnected: Boolean = false,
        val activeIphone: String? = null,
        val activeAndroid: String? = null,
        val leasedCarPlay: Boolean = false,
        val leasedAddress: String? = null,
        val leaseGeneration: Long = 0L,
        val carPlayActive: Boolean = false,
    ) {
        // Preserve 7-arg reflective constructor used by existing test suites.
        constructor(
            iphoneConnected: Boolean,
            androidConnected: Boolean,
            activeIphone: String?,
            activeAndroid: String?,
            leasedCarPlay: Boolean,
            leasedAddress: String?,
            leaseGeneration: Long,
        ) : this(
            iphoneConnected = iphoneConnected,
            androidConnected = androidConnected,
            activeIphone = activeIphone,
            activeAndroid = activeAndroid,
            leasedCarPlay = leasedCarPlay,
            leasedAddress = leasedAddress,
            leaseGeneration = leaseGeneration,
            carPlayActive = leasedCarPlay && leaseGeneration != 0L,
        )
    }

    private val startedAt = clock()
    @Volatile private var ready = false
    @Volatile private var stopped = false
    /** Atomic snapshot of router link/lease state published once per turn (R4-01). */
    @Volatile private var snapshot = RouterSnapshot()
    /** The module accepted a connection since this started. */
    @Volatile var socketOpened = false
        private set

    /** The data socket is open now, not only once before. */
    val socketLive: Boolean get() = !stopped && router.dataOpen
    private var offeredOffer: LeaseOffer? = null
    // Closing the bootstrap lease clears router.leaseAddress. Keep the same call veto until session end.
    @Volatile private var projectionPhone: String? = null
    internal fun preservePhone(): Boolean {
        val snap = snapshot
        val phone = snap.takeIf { it.leasedCarPlay }?.leasedAddress ?: return false
        projectionPhone = phone
        return true
    }
    internal fun forgetPhone() { projectionPhone = null }
    /** Test-only hook invoked on the module thread between [ZjModuleRouter.step] and snapshot publication (R4-14). */
    @Volatile internal var onBeforeSnapshotPublishForTest: (() -> Unit)? = null
    private var slowLogged = false
    private val contactStop = ContactStopPolicy()
    /** For the module's thread: true puts the iPhone on hold, false serves it again. */
    private val holdAsked = AtomicReference<Boolean?>()
    /** For the module's thread: clears a stale remembered iPhone after Bluetooth switched to an Android phone. */
    private val clearIphoneAsked = AtomicBoolean(false)

    private val router: ZjModuleRouter = ZjModuleRouter(
        openControl = openControl,
        // Only with the socket's one owner: a module before this one, the Android Auto carrier or the probe may hold it.
        openData = {
            if (!ZjSocketOwner.take(this)) null
            // A failed replacement keeps the owner: the socket before it is still open.
            else openData().also { if (it != null) { socketOpened = true; ZjSocketKeeper.newerOpened() } else if (!router.dataOpen) ZjSocketOwner.give(this) }
        },
        mayArm = { ready && !busy() && androidAuto?.invoke() != true && previousGone() },
        mayOpen = { ready && previousGone() },
        retire = ZjSocketKeeper::keep,
        carPlayWanted = { observedIphoneMac -> carPlayAdmitted(observedIphoneMac) },
        onAndroidAuto = {},
        onCarPlay = { lease, _ ->
            lease.markClaimed()
            onCarPlay(lease)
        },
        log = log,
        androidAutoWanted = { observedAndroidMac ->
            androidAuto != null && (androidAutoAdmitted?.invoke(observedAndroidMac) != false)
        },
        onAndroidPhone = { onAndroidPhone?.invoke() },
        androidAutoLive = { androidAutoLive?.invoke() == true },
        carPlayLive = busy,
        onIphone = { onIphonePhone?.invoke() },
        onAndroidAutoOffered = { lease, observedMac, generation ->
            val previous = synchronized(lock) {
                val prev = offeredOffer
                offeredOffer = LeaseOffer(
                    lease = lease,
                    protocol = LeaseProtocol.ANDROID_AUTO,
                    observedMac = observedMac,
                    generation = generation,
                )
                prev
            }
            if (previous != null && previous.lease !== lease) {
                runCatching { previous.lease.close() }
            }
        },
        onAndroidAutoUpdated = { lease, observedMac, generation ->
            synchronized(lock) {
                val currentOffer = offeredOffer
                if (currentOffer != null && currentOffer.generation == generation && currentOffer.lease === lease) {
                    offeredOffer = currentOffer.copy(observedMac = observedMac)
                }
            }
        },
        onAndroidAutoRetired = { generation ->
            synchronized(lock) {
                if (offeredOffer?.generation == generation) {
                    offeredOffer = null
                }
            }
        },
        onControlRestarted = {
            controlRestartGen.incrementAndGet()
        },
        onDisconnected = {
            lastIphoneProbe.set(null)
            disconnectGen.incrementAndGet()
            for (listener in disconnectListeners) {
                runCatching { listener() }
            }
        },
        onIphoneAnnounced = { address ->
            recordIphoneAnnouncement(address, clock())
        },
        onReadySent = {
            markAtIrSent(clock())
        },
    )
    private var live = false

    private val controlFree = CountDownLatch(1)
    /** Counted down once this one's thread let go of everything: control line, data socket and its share of the owner. */
    private val retired = CountDownLatch(1)
    /** Every module made before this one whose thread had not ended yet when this one was made, also closed ones. */
     private var older: List<KswModule> = emptyList()

    /** True once this one's thread has ended and let go of the module. */
    internal val gone: Boolean get() = retired.count == 0L

    /** Deterministic test helper: true once the module thread has applied `hold()` to the router. */
    internal val isHoldingForTest: Boolean get() = router.held

    /** Every one before keeps its data socket for as long as a phone still talks into it, not only the newest. */
    private fun previousGone(): Boolean {
        if (older.all { it.gone }) { older = emptyList(); return true }
        if (!slowLogged && clock() - startedAt >= PREVIOUS_MS) { slowLogged = true; log("the module before still holds the data socket") }
        return false
    }

    private val thread: Thread = Thread({
        try {
            // Two readers of one device would each get half of what the module says, so this waits as long as it takes.
            // All of them, not only the newest: one that was closed while it still waited holds nothing, but the one before it may.
            for (before in older) {
                before.close()
                while (!stopped && !before.controlFree.await(CLOSE_MS, TimeUnit.MILLISECONDS)) log("the module before has not let go of the control line yet")
            }
            while (!stopped) {
                try { turn() } catch (e: RuntimeException) {
                    // Whatever it was, the app and a running session go on, and the module is opened anew.
                    log("a fault, starting over: ${e.javaClass.simpleName} at ${e.stackTrace.firstOrNull()}")
                    runCatching { router.close() }.onFailure { log("closing after the fault failed: ${it.javaClass.simpleName}") }
                    Thread.sleep(AFTER_FAULT_MS)
                }
            }
        } catch (_: InterruptedException) {
            // Closed.
        } finally {
            // Each step on its own: one that throws does not skip the ones after it. A close that throws still lets the
            // next one go on, as the descriptor is gone either way (see [ZjModuleRouter.stop]).
            try {
                runCatching { router.stop() }.onFailure { log("closing the control line failed: ${it.javaClass.simpleName}") }
                controlFree.countDown()
                runCatching { router.close() }.onFailure { log("closing the data socket failed: ${it.javaClass.simpleName}") }
                ZjSocketOwner.give(this)
                if (live) { live = false; runCatching { onCarPlayLive(false) }.onFailure { log("the end of CarPlay's hold was not told: ${it.javaClass.simpleName}") } }
            } finally {
                controlFree.countDown()
                val leftover = synchronized(lock) {
                    val o = offeredOffer
                    offeredOffer = null
                    alive.remove(this)
                    if (current === this) current = null
                    o
                }
                leftover?.let { runCatching { it.lease.close() } }
                retired.countDown()
            }
        }
    }, "carplay-ksw-module").apply { isDaemon = true }

    private fun turn() {
        holdAsked.getAndSet(null)?.let { if (it) router.hold(clock()) else router.release(clock()) }
        if (clearIphoneAsked.getAndSet(false)) router.clearIphone()
        // Retire any still-unclaimed offer whose admission flipped false before the carrier polled (R4-01).
        val pendingUnclaimed = synchronized(lock) { offeredOffer }
        if (pendingUnclaimed != null &&
            (!pendingUnclaimed.active || androidAuto == null || androidAutoAdmitted?.invoke(pendingUnclaimed.observedMac) == false)
        ) {
            val retired = synchronized(lock) {
                if (offeredOffer === pendingUnclaimed) { offeredOffer = null; pendingUnclaimed } else null
            }
            retired?.let { retireDeniedOffer(it) }
        }
        val waited = router.step(clock())
        // The router opens and closes the data socket only in its step, on this thread.
        if (!router.dataOpen) ZjSocketOwner.give(this)
        onBeforeSnapshotPublishForTest?.invoke()
        val nextSnapshot = RouterSnapshot(
            iphoneConnected = router.iphoneConnected,
            androidConnected = router.androidConnected,
            activeIphone = router.activeIphoneAddress,
            activeAndroid = router.activeAndroidAddress,
            leasedCarPlay = router.leaseCarPlay,
            leasedAddress = router.leaseAddress,
            leaseGeneration = router.leaseGeneration,
            carPlayActive = busy() || (router.leaseCarPlay && router.leaseGeneration != 0L),
        )
        snapshot = nextSnapshot
        router.iphoneAddress?.let { iphoneAddress = it }
        router.androidAddress?.let { androidAddress = it }
        // Clean up any unclaimed offer whose router generation is no longer current.
        val staleOffer = synchronized(lock) {
            offeredOffer?.takeIf { !it.active || it.generation != nextSnapshot.leaseGeneration }?.also {
                offeredOffer = null
            }
        }
        staleOffer?.let { runCatching { it.lease.close() } }
        // A stop that did not go out is tried again soon, a few times; suppressed while Android Auto holds the module (F2).
        if (contactStop.due(clock(), nextSnapshot.iphoneConnected && androidAuto?.invoke() != true) && !stopContacts()) contactStop.notSent(clock())
        busy().let { if (it != live) { live = it; onCarPlayLive(it) } }
        if (!waited) Thread.sleep(IDLE_MS)
    }

    /** CarPlay can serve a phone from now on, also one on [hold]. */
    fun ready() { ready = true; release() }

    /** As after a [ready] that was followed by [hold]: for a start of CarPlay that the user ended before it was through. */
    private fun readyOnHold() { ready = true }

    /**
     * The user closed CarPlay. An iPhone that is connected stays known, so Android Auto does not talk to it and the
     * contact copy stays stopped, but it is not served, also when it leaves and comes back, until [release] or until
     * another phone had a session.
     */
    fun hold() = holdAsked.set(true)

    /**
     * A start of CarPlay that uses this module did not get through. Closes the module and returns false, unless it is
     * still needed: a newer start uses it already, or the user closed CarPlay, after which it goes on listening.
     *
     * @param current whether this is still the module in use
     */
    fun startFailed(current: Boolean, listening: Boolean, stoppedByUser: Boolean, shutDown: Boolean): Boolean {
        val needed = current && !shutDown && (listening || stoppedByUser)
        if (!needed) close() else if (!listening) readyOnHold()
        return needed
    }

    /** The user wants the connected iPhone back, at once. */
    fun release(hfpConnectedAtProbe: Boolean = false) {
        val snap = snapshot
        if (snap.iphoneConnected) {
            val bare = RecentPhones.address(snap.activeIphone)
            if (bare != null) {
                lastIphoneProbe.set(
                    IphoneProbe(
                        bareAddress = bare,
                        baselineSeq = iphoneAnnouncementGeneration,
                        startedAtMs = clock(),
                        atIrSentAtMs = -1L,
                        hfpConnectedAtProbe = hfpConnectedAtProbe,
                    )
                )
            }
        }
        holdAsked.set(false)
    }

    /**
     * Atomically inspects and revalidates the current immutable Android Auto [LeaseOffer] (R4-01).
     *
     * Evaluates [admit] strictly outside [lock] against the offer's exact [LeaseOffer.observedMac]
     * and [LeaseOffer.generation]. Denied or inactive offers are retired cleanly without disarming
     * or closing a still-talking data socket.
     */
    fun takeAndroidAutoOffer(admit: (LeaseOffer) -> Boolean = { true }): LeaseOffer? {
        while (true) {
            val candidate = synchronized(lock) {
                val offer = offeredOffer ?: return null
                if (!offer.active) {
                    offeredOffer = null
                    return null
                }
                offer
            }
            val allowed = admit(candidate)
            var toRetire: LeaseOffer? = null
            var retryUpdated = false
            val claimed = synchronized(lock) {
                val currentOffer = offeredOffer
                if (currentOffer !== candidate) {
                    // If the same lease generation was updated in-place with a newly observed MAC before claim,
                    // revalidate immediately against the updated offer instead of dropping or claiming stale null MAC.
                    if (currentOffer != null && currentOffer.active && currentOffer.generation == candidate.generation) {
                        retryUpdated = true
                    }
                    null
                } else if (!allowed || !candidate.active) {
                    offeredOffer = null
                    toRetire = candidate
                    null
                } else {
                    offeredOffer = null
                    candidate.lease.markClaimed()
                    candidate
                }
            }
            toRetire?.let { retireDeniedOffer(it) }
            if (retryUpdated) continue
            return claimed
        }
    }

    /** Cleanly discards a denied or unclaimed AA offer without closing a still-talking data socket (R4-01). */
    fun discardAndroidAutoOffer(offer: LeaseOffer) {
        synchronized(lock) {
            if (offeredOffer === offer) offeredOffer = null
        }
        retireDeniedOffer(offer)
    }

    /** Signals the router to retire an already-claimed AA lease of [generation] without disarming a talking socket. */
    fun discardLeaseGeneration(generation: Long) {
        if (generation <= 0L) return
        synchronized(lock) {
            if (offeredOffer?.generation == generation) offeredOffer = null
        }
        router.discardLease(generation)
    }

    private fun retireDeniedOffer(offer: LeaseOffer) {
        router.discardLease(offer.generation)
        runCatching { offer.lease.close() }
    }

    /** The socket for Android Auto, once per offer, or null while there is none. */
    fun takeAndroidAuto(): ZjSharedStream.Lease? = takeAndroidAutoOffer()?.lease

    // Last in the class: nobody sees this one, and its thread does not run, before all of it is made.
    init {
        synchronized(lock) {
            older = alive.toList()
            alive.add(this)
            current = this
        }
        thread.start()
    }

    /** Its thread gives the control line free within moments, and the socket once the phone is silent. */
    override fun close() {
        synchronized(lock) { if (current === this) current = null }
        stopped = true
    }

    companion object {
        private const val IDLE_MS = 50L
        private const val CLOSE_MS = 3_000L
        private const val AFTER_FAULT_MS = 1_000L
        private const val PREVIOUS_MS = 15_000L
        /** How long Android Auto waits for CarPlay to come up before it dials the module itself, as without CarPlay. */
        const val READY_WAIT_MS = 15_000L

        private val lock = Any()
        private val controlRestartGen = java.util.concurrent.atomic.AtomicLong(0L)
        /** Monotonic counter incremented whenever a live KswModule control line reconnects after a drop. */
        val controlRestartGeneration: Long get() = controlRestartGen.get()
        internal fun bumpControlRestartGenerationForTest() { controlRestartGen.incrementAndGet() }
        internal fun resetControlRestartGenerationForTest() { controlRestartGen.set(0L) }
        @Volatile private var current: KswModule? = null
        /** In the order they were made, until each one's thread has ended. */
        private val alive = ArrayList<KswModule>()

        /** Some module, maybe one that was closed and still lets go, opened the data socket since it started. */
        val socketOpenedByAny: Boolean get() = synchronized(lock) { alive.any { it.socketOpened } }

        /**
         * The phone of the session that holds the module now: the one the lease was given to, never one that was only
         * announced meanwhile. Null when the lease is not of that kind or no phone was announced for it. Not for any log.
         */
        fun sessionPhone(carPlay: Boolean): String? = current?.let { module ->
            val pinned = module.projectionPhone
            val snap = module.snapshot
            if (carPlay && pinned != null) pinned
            else snap.takeIf { it.leasedCarPlay == carPlay }?.leasedAddress
        }

        /** Puts [back] as what is told when a phone of that kind is announced. */
        fun setPhoneCallback(iphone: Boolean, back: () -> Unit) = synchronized(lock) {
            if (iphone) onIphonePhone = back else onAndroidPhone = back
        }

        /** Takes [back] off again, only where it is still the one that is set. */
        fun clearPhoneCallback(back: () -> Unit) = synchronized(lock) {
            if (onIphonePhone === back) onIphonePhone = null
            if (onAndroidPhone === back) onAndroidPhone = null
        }

        /** Registers [gate] as the pre-lease CarPlay admission predicate (R4-08). */
        fun setCarPlayAdmitted(gate: (observedIphoneMac: String?) -> Boolean) = synchronized(lock) {
            carPlayAdmitted = gate
        }

        /** Clears [gate] only when it is still the active pre-lease CarPlay admission predicate (R4-08). */
        fun clearCarPlayAdmitted(gate: (observedIphoneMac: String?) -> Boolean) = synchronized(lock) {
            if (carPlayAdmitted === gate) carPlayAdmitted = null
        }

        /** For the Android Auto carrier: all set at once. */
        fun carrierStarted(
            holds: () -> Boolean,
            live: () -> Boolean,
            admitted: (observedAndroidMac: String?) -> Boolean = { true },
        ) = synchronized(lock) {
            androidAutoLive = live
            androidAutoAdmitted = admitted
            androidAuto = holds
        }

        /** For the Android Auto carrier: clears all, only when they are still the ones that [holds] set. */
        fun carrierStopped(holds: () -> Boolean) = synchronized(lock) {
            if (androidAuto === holds) {
                androidAuto = null
                androidAutoLive = null
                androidAutoAdmitted = null
            }
        }

        /**
         * Set by the Android Auto carrier while it runs; null means Android Auto does not want the module. Answers true
         * while that carrier holds the socket itself, its phone is joining, or its session is live.
         */
        @Volatile var androidAuto: (() -> Boolean)? = null

        /** Set together with [androidAuto]; true only while that carrier's session is live. */
        @Volatile var androidAutoLive: (() -> Boolean)? = null

        /** Set together with [androidAuto]; receives the router's exact observed Android MAC (R4-01). */
        @Volatile var androidAutoAdmitted: ((observedAndroidMac: String?) -> Boolean)? = null

        /** Pre-lease CarPlay admission predicate receiving the router's exact observed iPhone MAC (R4-08). */
        @Volatile var carPlayAdmitted: ((observedIphoneMac: String?) -> Boolean)? = null
            private set

        /** Told each time the module announces an Android phone; on the module's thread. */
        @Volatile var onAndroidPhone: (() -> Unit)? = null

        /** Told each time the module announces an iPhone; on the module's thread. */
        @Volatile var onIphonePhone: (() -> Unit)? = null

        /** An iPhone is on the module, as far as anyone listens to it. */
        val iphoneConnected: Boolean get() = current?.snapshot?.iphoneConnected == true

        /** True while CarPlay is live or holds an active CarPlay lease on the module (F1). */
        val carPlayActive: Boolean
            get() = current?.let { it.snapshot.carPlayActive || it.busy() } == true

        /** Test-only visibility into the raw router leaseCarPlay flag (documents the stale-flag trap). */
        internal val snapshotLeasedCarPlayForTest: Boolean
            get() = current?.snapshot?.leasedCarPlay == true

        /** Clears a stale remembered iPhone when the unit's Bluetooth switches to an Android phone. */
        fun clearIphone() { current?.clearIphoneAsked?.set(true) }

        /** An Android phone has its Android Auto channel open on the module. */
        val androidConnected: Boolean get() = current?.snapshot?.androidConnected == true

        /** The address of the currently connected iPhone, or null when disconnected (atomic link snapshot). */
        val activeIphoneAddress: String? get() = current?.snapshot?.activeIphone

        /** The address of the currently connected Android phone, or null when disconnected (atomic link snapshot). */
        val activeAndroidAddress: String? get() = current?.snapshot?.activeAndroid

        /** The address of the iPhone that was announced last. Not for any log. */
        @Volatile var iphoneAddress: String? = null
            private set

        /** The address of the Android phone that was announced last. Not for any log. */
        @Volatile var androidAddress: String? = null
            private set

        private val disconnectGen = java.util.concurrent.atomic.AtomicLong(0L)
        private val disconnectListeners = java.util.concurrent.CopyOnWriteArrayList<() -> Unit>()

        private data class IphoneAnnouncement(val seq: Long, val bareAddress: String)
        private data class IphoneProbe(
            val bareAddress: String,
            val baselineSeq: Long,
            val startedAtMs: Long,
            val atIrSentAtMs: Long = -1L,
            val hfpConnectedAtProbe: Boolean = false,
        )
        private const val AT_IR_REPLY_WINDOW_MS = 500L
        private val lastIphoneAnnouncement = AtomicReference(IphoneAnnouncement(0L, ""))
        private val lastIphoneProbe = AtomicReference<IphoneProbe?>(null)
        private val atIrReannounced = java.util.concurrent.atomic.AtomicBoolean(false)
        private val iphoneAnnounceListeners = java.util.concurrent.CopyOnWriteArrayList<() -> Unit>()

        /** True once this unit has re-announced a connected iPhone in response to an `AT#IR` probe (CR7-02). */
        val atIrReannounceObserved: Boolean get() = atIrReannounced.get()

        /** Monotonic counter incremented each time the ZJ module announces an iPhone (`IS10`/`IS11`) (CR7-02). */
        val iphoneAnnouncementGeneration: Long get() = lastIphoneAnnouncement.get().seq

        internal fun clearIphoneProbe() {
            lastIphoneProbe.set(null)
        }

        internal fun markAtIrSent(nowMs: Long) {
            val probe = lastIphoneProbe.get() ?: return
            if (probe.atIrSentAtMs < 0L && (nowMs - probe.startedAtMs) in 0L..1_000L) {
                lastIphoneProbe.compareAndSet(probe, probe.copy(atIrSentAtMs = nowMs))
            }
        }

        internal fun clearIphonePresenceProbe() {
            lastIphoneProbe.set(null)
        }

        internal fun recordIphoneAnnouncement(
            rawAddress: String,
            nowMs: Long = runCatching { current?.clock?.invoke() }.getOrNull()
                ?: android.os.SystemClock.elapsedRealtime(),
        ) {
            val bare = RecentPhones.address(rawAddress) ?: return
            var nextSeq = 0L
            while (true) {
                val prev = lastIphoneAnnouncement.get()
                nextSeq = prev.seq + 1L
                val next = IphoneAnnouncement(nextSeq, bare)
                if (lastIphoneAnnouncement.compareAndSet(prev, next)) break
            }
            val probe = lastIphoneProbe.get()
            // CR8-08: only permanently confirm AT#IR support when HFP was ALREADY connected at probe start,
            // AT#IR was actually written on the control line after release(), and the matching re-announcement
            // arrived immediately within AT_IR_REPLY_WINDOW_MS (cannot be explained by a phone connecting by itself).
            if (probe != null &&
                probe.bareAddress == bare &&
                nextSeq > probe.baselineSeq &&
                probe.hfpConnectedAtProbe &&
                probe.atIrSentAtMs >= 0L &&
                (nowMs - probe.atIrSentAtMs) in 0L..AT_IR_REPLY_WINDOW_MS
            ) {
                atIrReannounced.set(true)
                lastIphoneProbe.compareAndSet(probe, null)
            }
            for (listener in iphoneAnnounceListeners) {
                runCatching { listener() }
            }
        }

        /** True when a NEW announcement of [bareAddress] arrived strictly after [baselineSeq] (CR7-02). */
        fun hasNewIphoneAnnouncement(bareAddress: String, baselineSeq: Long): Boolean {
            val ann = lastIphoneAnnouncement.get()
            return ann.seq > baselineSeq && ann.bareAddress == bareAddress
        }

        /**
         * Returns the `(baselineSeq, startedAtMs)` of a recent `release()` presence probe for [bareAddress],
         * or null when no probe for that iPhone is in flight (CR7-02).
         */
        internal fun recentIphoneProbeFor(bareAddress: String, nowMs: Long): Pair<Long, Long>? {
            val p = lastIphoneProbe.get() ?: return null
            if (p.bareAddress != bareAddress) return null
            val age = nowMs - p.startedAtMs
            return if (age in 0L..2_000L) p.baselineSeq to p.startedAtMs else null
        }

        /** Asks the current module to probe whether a believed-connected iPhone is still present via `AT#IR` (CR7-02 / CR8-08). */
        fun requestIphonePresenceProbe(hfpConnected: Boolean = false) {
            current?.release(hfpConnectedAtProbe = hfpConnected)
        }

        fun addIphoneAnnouncementListener(listener: () -> Unit) {
            iphoneAnnounceListeners.add(listener)
        }

        fun removeIphoneAnnouncementListener(listener: () -> Unit) {
            iphoneAnnounceListeners.remove(listener)
        }

        internal fun resetIphonePresenceForTest() {
            lastIphoneProbe.set(null)
            atIrReannounced.set(false)
        }

        /** Monotonic counter incremented each time the ZJ module emits a `DT` (phone disconnected) indication. */
        val disconnectGeneration: Long get() = disconnectGen.get()

        /** Registers a listener notified on the module thread whenever a `DT` indication arrives. */
        fun addDisconnectListener(listener: () -> Unit) {
            disconnectListeners.add(listener)
        }

        /** Removes a previously registered disconnect listener. */
        fun removeDisconnectListener(listener: () -> Unit) {
            disconnectListeners.remove(listener)
        }

        /** Test/internal hook to simulate a module `DT` disconnect notification. */
        internal fun notifyDisconnectForTest() {
            disconnectGen.incrementAndGet()
            for (listener in disconnectListeners) {
                runCatching { listener() }
            }
        }

        /** The module to ask for a link, or null when the carrier has to dial the socket itself. */
        fun shared(): KswModule? =
            current?.takeIf { !it.gone && (it.ready || it.snapshot.iphoneConnected || it.clock() - it.startedAt < READY_WAIT_MS) }
    }
}
