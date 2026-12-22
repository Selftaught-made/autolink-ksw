// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.connection.carplaynative.ksw

import java.io.Closeable
import java.util.concurrent.atomic.AtomicLong

/** The module's control line. [read] returns an empty array on timeout and null when the other side is gone. */
interface ZjControlPort : Closeable {
    fun read(timeoutMs: Int): ByteArray?
    fun write(bytes: ByteArray): Boolean
}

/**
 * Gives the module's data socket to CarPlay when an iPhone connects and to Android Auto otherwise.
 *
 * Android Auto does not depend on the control line: without an indication within [AA_FALLBACK_MS], or with no control
 * line at all, it gets the socket anyway. An iPhone that arrives then takes the socket over. The phone being served
 * keeps the module until it disconnects. A phone announced while the socket is closed, or still connected after its
 * protocol ended, is remembered, so that the next socket goes to the right protocol. Not thread-safe: one thread calls
 * [step] and [close].
 *
 * The module crashes, and the whole unit's Bluetooth with it, when a phone sends something after its data socket was
 * closed. A phone in Android Auto sends every second. So the socket is closed only once the phone is silent. A phone that
 * never gets silent has its channel open still, so Android Auto is tried over that one first when it is wanted again.
 * The socket is closed under a talking phone only when an iPhone waits for it or that try has failed.
 *
 * @param mayArm false while a projection session is live, so that the module is left alone
 * @param androidAutoWanted false keeps the socket for iPhones only
 * @param androidAutoLive true while an Android Auto session is live
 * @param pause waits that many milliseconds; used only by [close]
 */
class ZjModuleRouter(
    private val openControl: () -> ZjControlPort?,
    private val openData: () -> ZjSharedStream?,
    private val mayArm: () -> Boolean,
    private val carPlayWanted: (address: String?) -> Boolean,
    private val onAndroidAuto: (ZjSharedStream.Lease) -> Unit,
    private val onCarPlay: (ZjSharedStream.Lease, address: String) -> Unit,
    private val log: (String) -> Unit,
    private val androidAutoWanted: (address: String?) -> Boolean = { true },
    private val onAndroidPhone: () -> Unit = {},
    private val androidAutoLive: () -> Boolean = { false },
    private val pause: (Long) -> Unit = Thread::sleep,
    /** True while a CarPlay session is live. */
    private val carPlayLive: () -> Boolean = { false },
    private val onIphone: () -> Unit = {},
    /** Optional offer callback carrying the exact observed Android MAC and monotonic lease generation (R4-01). */
    private val onAndroidAutoOffered: ((lease: ZjSharedStream.Lease, observedAddress: String?, generation: Long) -> Unit)? = null,
    /** Optional callback when an active speculative AA lease learns the newly announced Android MAC before claim. */
    private val onAndroidAutoUpdated: ((lease: ZjSharedStream.Lease, observedAddress: String, generation: Long) -> Unit)? = null,
    /** Optional notification when the router retires an AA lease without disarming the socket (R4-01). */
    private val onAndroidAutoRetired: ((generation: Long) -> Unit)? = null,
    /** Optional notification when the control line reopens after a disconnect (module/BT restart evidence). */
    private val onControlRestarted: (() -> Unit)? = null,
    /** Optional notification when the module emits a phone-disconnected (`DT`) indication. */
    private val onDisconnected: (() -> Unit)? = null,
) : Closeable {
    private class Backoff {
        var at = 0L
        private var delay = RETRY_MIN_MS
        fun failed(now: Long) { at = now + delay; delay = minOf(delay * 2, RETRY_MAX_MS) }
        fun worked() { delay = RETRY_MIN_MS }
    }

    private val controlRetry = Backoff()
    private val dataRetry = Backoff()
    private var control: ZjControlPort? = null
    private var controlEverOpened = false
    private var draining = false
    private var parser = ZjIndicationParser()

    @Volatile private var data: ZjSharedStream? = null

    /** The data socket is open now; read from any thread. */
    val dataOpen: Boolean get() = data != null
    private var drainUntil = 0L
    private var armedAt = 0L
    private var commandsSent = false
    private var phone: ZjIndication.Connected? = null
    /** Announced while [phone] was still being served, so it is the one that is there once that ends. */
    private var next: ZjIndication.Connected? = null
    /**
     * The user closed CarPlay on this iPhone. It is not served until [release], also when it leaves and comes back, or
     * until another phone had a session since, as the iPhone is then wanted again when it comes.
     */
    private var heldAddress: String? = null
    private val held get() = phone?.let { it.carPlay && it.address == heldAddress } == true
    private var lease: ZjSharedStream.Lease? = null
    private var leaseIsCarPlay = false
    /** The phone the current lease was given to, or null for one given before any phone was announced. Not for any log. */
    var leaseAddress: String? = null
        private set
    /** Whether the current lease is CarPlay's. */
    val leaseCarPlay: Boolean get() = leaseIsCarPlay
    /** Monotonic generation of the current lease, or 0 when no lease is active. */
    var leaseGeneration: Long = 0L
        private set
    private var nextLeaseGeneration = 0L
    /** Thread-safe highest AA lease generation discarded before serving (retired without closing a talking socket). */
    private val discardedLeaseGen = AtomicLong(0L)
    /** Suppresses repeated deferred logs while an unadmitted iPhone waits on the open data socket. */
    private var carPlayDeferredLoggedFor: String? = null

    /** Why the data socket is being let go. Until it is closed nobody is served over it. */
    private var lettingGo: String? = null
    private var lettingGoSince = 0L
    /** Android Auto was tried again over the channel that its phone kept open. Once, until a session comes of it. */
    private var lentAgain = false
    /** Since when a new lease waits for a write of the one before. */
    private var leaseStuckSince: Long? = null
    /** A phone whose lease waits for a write of the one before; asked for again at each step. */
    private var leaseFor: ZjIndication.Connected? = null
    private var rearmAt = 0L
    private var heard = 0L
    private var heardAt: Long? = null
    private var steppedAt = 0L

    /** An iPhone is connected to the module, served or not. */
    val iphoneConnected: Boolean get() = phone?.carPlay == true

    /** An Android phone has its projection channel open. */
    val androidConnected: Boolean get() = phone?.carPlay == false

    /** The currently connected iPhone's address, or null when no iPhone is the active phone (never overwritten by queued next). */
    val activeIphoneAddress: String? get() = phone?.takeIf { it.carPlay }?.address

    /** The currently connected Android phone's address, or null when no Android phone is the active phone (never overwritten by queued next). */
    val activeAndroidAddress: String? get() = phone?.takeIf { !it.carPlay }?.address

    /** The iPhone that was announced last, also after it left. */
    var iphoneAddress: String? = null
        private set

    /** The Android phone that was announced last, also after it left. */
    var androidAddress: String? = null
        private set

    /**
     * Thread-safe signal from [KswModule] / carrier that an offered AA lease of [generation] was
     * denied or discarded before serving, so [step] clears it without disarming a talking data socket (R4-01).
     */
    fun discardLease(generation: Long) {
        if (generation <= 0L) return
        while (true) {
            val prev = discardedLeaseGen.get()
            if (prev >= generation) return
            if (discardedLeaseGen.compareAndSet(prev, generation)) return
        }
    }

    /** One turn. Blocks for at most [READ_MS], and only with the control line open; false means it did not block. */
    fun step(now: Long): Boolean {
        steppedAt = now
        if ((heldAddress != null || lentAgain) && androidAutoLive()) {
            // 0.46: switching from a held iPhone to Android Auto (e.g. via AT#CC after AT#SE) can leave
            // no DT on /dev/zj_bt_serial; clear the stale held iPhone so KswCallRelease is not held back.
            if (held) phone = null
            heldAddress = null
            lentAgain = false
        }
        openControlIfDue(now)
        readControl(now)
        if (!draining) serveData(now)
        return control != null
    }

    /** Leaves the iPhone that was announced last alone. Its Bluetooth may have left before its CarPlay was closed. */
    fun hold(now: Long) {
        heldAddress = iphoneAddress
        if (held) disarm(now, "CarPlay closed by the user")
    }

    /** Ends [hold], and the wait before a still connected iPhone is served again. */
    fun release(now: Long) {
        heldAddress = null
        if (!iphoneConnected) return
        if (lease?.active == false) disarm(now, "protocol finished with the data socket")
        dataRetry.at = minOf(dataRetry.at, now + REARM_MS)
        rearmAt = minOf(rearmAt, now + REARM_MS)
    }

    /**
     * Clears a remembered iPhone when the unit's Bluetooth explicitly switched to an Android phone
     * (AT#CC disconnects all prior links without always emitting DT on /dev/zj_bt_serial).
     * Keeps [heldAddress] intact so a stopped iPhone still stays out if it reconnects before AA starts.
     */
    fun clearIphone() {
        if (phone?.carPlay == true) phone = null
        if (next?.carPlay == true) next = null
    }

    private fun mayServe() = !held && mayArm()

    private fun openControlIfDue(now: Long) {
        if (control != null || now < controlRetry.at) return
        control = openControl()
        if (control == null) {
            controlRetry.failed(now)
            return
        }
        val wasOpenedBefore = controlEverOpened
        controlEverOpened = true
        if (wasOpenedBefore) onControlRestarted?.invoke()
        log("control line open")
        // What was queued before this belongs to connections that are gone.
        draining = true
        // A line that never goes quiet still ends its drain: what follows is read then.
        drainUntil = now + MAX_DRAIN_MS
        parser = ZjIndicationParser()
        commandsSent = false
    }

    private fun readControl(now: Long) {
        val bytes = (control ?: return).read(READ_MS)
        if (bytes == null) {
            phone = null
            next = null
            dropControl(now, "control line closed by the module")
            return
        }
        if (draining) {
            if (bytes.isEmpty() || now >= drainUntil) draining = false
            return
        }
        controlRetry.worked()
        for (i in if (bytes.isEmpty()) parser.quiet() else parser.feed(bytes)) onIndication(i, now)
    }

    private fun dropControl(now: Long, why: String) {
        log(why)
        control?.close()
        control = null
        draining = false
        controlRetry.failed(now)
    }

    private fun serveData(now: Long) {
        if (lease != null && !leaseIsCarPlay && leaseGeneration > 0L && discardedLeaseGen.get() >= leaseGeneration) {
            retireCurrentAndroidLeaseWithoutDisarm()
        }
        data?.let { d ->
            val silent = silent(d, now)
            when {
                lettingGo != null -> if (silent || d.ended) shut(now) else stillTalking(d, now)
                d.ended -> { phone = null; disarm(now, "data socket closed by the module") }
                // Not at once for an iPhone whose own exchange ended; one that only waited for its turn gets it.
                lease?.active == false -> disarm(now, "protocol finished with the data socket", if (leaseIsCarPlay && iphoneConnected && next == null) IPHONE_RETRY_MS else REARM_MS)
                lease == null && !mayServe() -> disarm(now, "not needed now")
            }
        }
        if (data == null && now >= dataRetry.at && mayServe()) {
            data = openData()
            if (data == null) dataRetry.failed(now) else {
                dataRetry.worked()
                lentAgain = false
                heard = 0L
                heardAt = null
                armedAt = now
                commandsSent = false
            }
        }
        val d = data?.takeIf { lettingGo == null } ?: return
        val c = control
        if (c != null && !commandsSent) {
            // The socket comes first: the module starts its RFCOMM side on AT#IR.
            commandsSent = c.write(VERSION_QUERY) && c.write(READY)
            if (commandsSent) log("armed, waiting for a phone") else dropControl(now, "control line refused the commands")
        }
        val p = phone
        leaseFor?.let { if (it === p) { serve(d, it, now); return } else leaseFor = null }
        when {
            lease != null -> Unit
            // Once the module has its commands: a phone remembered from before needs them too.
            p != null -> if (control == null || commandsSent) serve(d, p, now)
            now - armedAt >= AA_FALLBACK_MS && androidAutoWanted(null) -> {
                if (leaseAndroidAuto(d, now)) log("no phone announced; Android Auto tries")
            }
        }
    }

    /** The phone has its channel open after its protocol ended. */
    private fun stillTalking(d: ZjSharedStream, now: Long) {
        if (!mayServe()) return
        val p = phone
        val since = now - lettingGoSince
        if (p?.carPlay == true) {
            // R4-08: an unadmitted iPhone retains the shared socket without forced close and never leaks to AA.
            if (!carPlayWanted(p.address)) return
            if (since < LET_GO_MAX_MS) return
            log("the phone still talks, but the data socket is needed")
            shut(now)
            return
        }
        val candidateAndroid = p?.address
        if (!androidAutoWanted(candidateAndroid)) return
        // Who still talks is the phone that was served last, and an iPhone never gets Android Auto bytes.
        if (lentAgain || leaseIsCarPlay) {
            if (since < LET_GO_MAX_MS) return
            log("the phone still talks, but the data socket is needed")
            shut(now)
        } else if (since >= AGAIN_MS) {
            log("the phone still talks, so Android Auto tries again over the open data socket")
            lettingGo = null
            if (leaseAndroidAuto(d, now, fresh = true, address = candidateAndroid)) lentAgain = true else lettingGo = "a write of the one before is still under way"
        }
    }

    /** The phone sent nothing for a while, or never did. */
    private fun silent(d: ZjSharedStream, now: Long): Boolean {
        if (d.received != heard) {
            heard = d.received
            heardAt = now
        }
        return heardAt.let { it == null || now - it >= SILENT_MS }
    }

    private fun onIndication(i: ZjIndication, now: Long) {
        log("module: $i")
        when (i) {
            is ZjIndication.Connected -> { if (i.carPlay) onIphone() else onAndroidPhone(); onPhone(i, now) }
            ZjIndication.Disconnected -> {
                phone = null
                next = null
                carPlayDeferredLoggedFor = null
                onDisconnected?.invoke()
                // The module says this also when only the calls ended, which this app asks for in each session of
                // either kind. The phone's channel stays open then, and the end of the session is what ends the lease.
                if (lease?.active != true || !(if (leaseIsCarPlay) carPlayLive() else androidAutoLive())) disarm(now, "phone disconnected")
            }
            is ZjIndication.Other -> Unit
        }
    }

    private fun onPhone(i: ZjIndication.Connected, now: Long) {
        if (i.carPlay) iphoneAddress = i.address else androidAddress = i.address
        if (lease != null && !leaseIsCarPlay && leaseGeneration > 0L && discardedLeaseGen.get() >= leaseGeneration) {
            retireCurrentAndroidLeaseWithoutDisarm()
        }
        // R4-01: A speculative/guessing AA lease (no phone announced yet, not live) must be revalidated
        // immediately against the newly announced Android phone so a wrong phone never inherits it.
        if (!i.carPlay && phone == null && lease != null && !leaseIsCarPlay && leaseAddress == null && !androidAutoLive()) {
            phone = i
            if (androidAutoWanted(i.address)) {
                leaseAddress = i.address
                lease?.let { activeLease -> onAndroidAutoUpdated?.invoke(activeLease, i.address, leaseGeneration) }
            } else {
                log("Android Auto is not admitted for this phone; retiring speculative lease without closing data socket")
                retireCurrentAndroidLeaseWithoutDisarm()
            }
            return
        }
        if (phone != null && lease != null) {
            next = i.takeIf { it.address != phone?.address }
            return
        }
        val switchedFromIphone = phone?.carPlay == true && !i.carPlay
        phone = i
        if (i.carPlay) {
            // Its calls came back during its own session: the session keeps its lease.
            if (leaseIsCarPlay && lease?.active == true && carPlayLive()) return
            if (androidAutoLive()) return
            // An iPhone takes the socket from a guessing Android Auto, but not from a session.
            if (held) disarm(now, "this iPhone stays closed until the user asks for it")
            else if (lettingGo == null) data?.let { serve(it, i, now) }
        } else {
            carPlayDeferredLoggedFor = null
            if (switchedFromIphone) {
                // Strict routing fence: never carry buffered iPhone bytes into an Android Auto lease.
                data?.clearBuffered()
            }
        }
    }

    private fun serve(d: ZjSharedStream, p: ZjIndication.Connected, now: Long) {
        if (p.carPlay) {
            // R4-08: Pre-lease CarPlay admission predicate using the exact newly observed iPhone address,
            // while retaining a strict routing fence so iPhone bytes NEVER leak to Android Auto.
            if (!carPlayWanted(p.address)) {
                leaseFor = null
                if (lease != null && !leaseIsCarPlay) {
                    retireCurrentAndroidLeaseWithoutDisarm()
                    d.clearBuffered()
                }
                if (carPlayDeferredLoggedFor != p.address) {
                    carPlayDeferredLoggedFor = p.address
                    log("CarPlay is off or not admitted; this iPhone waits on the open data socket")
                }
                return
            }
            carPlayDeferredLoggedFor = null
            leaseFor = p
            val l = takeLease(d, false, now) ?: return
            leaseFor = null
            val gen = ++nextLeaseGeneration
            lease = l
            leaseIsCarPlay = true
            leaseAddress = p.address
            leaseGeneration = gen
            // Another iPhone has its turn, so the closed one may have its own again.
            heldAddress = null
            onCarPlay(l, p.address)
        } else if (androidAutoWanted(p.address)) {
            leaseAndroidAuto(d, now, address = p.address)
        }
    }

    /** [address]: the Android phone it is for, null when none was announced; a lease given again keeps its phone. */
    private fun leaseAndroidAuto(d: ZjSharedStream, now: Long, fresh: Boolean = false, address: String? = if (fresh) leaseAddress else null): Boolean {
        val l = takeLease(d, fresh, now) ?: return false
        val gen = ++nextLeaseGeneration
        leaseIsCarPlay = false
        leaseAddress = address
        leaseGeneration = gen
        lease = l
        if (onAndroidAutoOffered != null) {
            onAndroidAutoOffered.invoke(l, address, gen)
        } else {
            onAndroidAuto(l)
        }
        return true
    }

    private fun retireCurrentAndroidLeaseWithoutDisarm() {
        val gen = leaseGeneration
        leaseFor = null
        lease?.close()
        lease = null
        leaseAddress = null
        leaseGeneration = 0L
        next?.let { phone = it; next = null }
        if (gen > 0L) onAndroidAutoRetired?.invoke(gen)
    }

    /**
     * A new lease, or null while a write of the one before is still under way; the next step asks again. A write that
     * does not end within [WRITE_STUCK_MS] lets the socket go, and its close ends that write.
     */
    private fun takeLease(d: ZjSharedStream, fresh: Boolean, now: Long): ZjSharedStream.Lease? {
        d.tryLease(fresh, LEASE_WAIT_MS)?.let { leaseStuckSince = null; return it }
        val since = leaseStuckSince ?: now.also { leaseStuckSince = it; log("a write of the one before is still under way") }
        if (now - since >= WRITE_STUCK_MS) {
            leaseStuckSince = null
            disarm(now, "a write of the one before did not end")
        }
        return null
    }

    /** Ends what is served now, and closes the data socket as soon as the phone is silent. */
    private fun disarm(now: Long, why: String, rearmMs: Long = REARM_MS) {
        val prevGen = if (!leaseIsCarPlay) leaseGeneration else 0L
        leaseFor = null
        lease?.close()
        lease = null
        leaseAddress = null
        leaseGeneration = 0L
        carPlayDeferredLoggedFor = null
        next?.let { phone = it }
        next = null
        if (prevGen > 0L) onAndroidAutoRetired?.invoke(prevGen)
        val d = data ?: return
        if (lettingGo != null) return
        lettingGo = why
        lettingGoSince = now
        rearmAt = now + rearmMs
        if (d.ended || silent(d, now)) shut(now) else log("the phone still talks, so the data socket stays open for now: $why")
    }

    private fun shut(now: Long) {
        log("released: $lettingGo")
        data?.close()
        data = null
        lettingGo = null
        dataRetry.at = maxOf(rearmAt, now + REARM_MS)
    }

    /**
     * Ends what is served and gives the control line free; [close] does the rest. Each part is let go of before it is
     * closed and on its own: a close that throws is not tried again, and the other part is closed all the same. On Linux
     * close(2) frees the descriptor also when it reports an error, so a part let go of is free. The first failure is
     * thrown at the end.
     */
    fun stop() {
        val l = lease
        val c = control
        val prevGen = if (!leaseIsCarPlay) leaseGeneration else 0L
        lease = null
        leaseAddress = null
        leaseGeneration = 0L
        carPlayDeferredLoggedFor = null
        control = null
        phone = null
        next = null
        if (prevGen > 0L) onAndroidAutoRetired?.invoke(prevGen)
        var failure: Exception? = null
        try { l?.close() } catch (e: Exception) { failure = e }
        try { c?.close() } catch (e: Exception) { failure?.addSuppressed(e) ?: run { failure = e } }
        failure?.let { throw it }
    }

    /** Takes a while when a phone still talks into the data socket. The data socket is closed also when [stop] throws. */
    override fun close() {
        try { stop() } finally { closeData() }
    }

    private fun closeData() {
        val d = data ?: return
        data = null
        lettingGo = null
        try {
            var now = steppedAt
            while (!d.ended && !silent(d, now) && now - steppedAt < LET_GO_MAX_MS) {
                pause(READ_MS.toLong())
                now += READ_MS
            }
        } finally {
            d.close()
        }
    }

    companion object {
        const val READ_MS = 50
        const val REARM_MS = 2_000L
        /** The longest drain of what was queued before the control line opened. */
        const val MAX_DRAIN_MS = 2_000L
        /** Before a still connected iPhone whose exchange ended is served again. */
        const val IPHONE_RETRY_MS = 10_000L
        const val AA_FALLBACK_MS = 6_000L
        /** A phone in Android Auto sends every second, and was seen to take up to 2.6 s. */
        const val SILENT_MS = 3_500L
        /** Before Android Auto is tried again over the channel of a phone that still sends; most close it by themselves. */
        const val AGAIN_MS = 5_000L
        /** A phone that still sends after this gives way to one that waits, and the module may crash. */
        const val LET_GO_MAX_MS = 10_000L
        /** How long one step waits for a write of the lease before. */
        const val LEASE_WAIT_MS = 200L
        /** How long a write of the lease before may go on before the socket is let go. */
        const val WRITE_STUCK_MS = 5_000L
        const val RETRY_MIN_MS = 1_000L
        const val RETRY_MAX_MS = 30_000L
        private val VERSION_QUERY = "AT#VR\r\n".toByteArray()
        private val READY = "AT#IR\r\n".toByteArray()
    }
}
