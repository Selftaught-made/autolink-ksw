package com.andrerinas.openheadunit.connection.wifi.modes.nativeaa.zjsocket

import android.os.SystemClock
import com.andrerinas.openheadunit.connection.carplaynative.ksw.IphoneFirst
import com.andrerinas.openheadunit.connection.carplaynative.ksw.KswModule
import com.andrerinas.openheadunit.connection.carplaynative.ksw.ZjLeaseHandshakeLink
import com.andrerinas.openheadunit.connection.carplaynative.ksw.ZjSharedStream
import com.andrerinas.openheadunit.connection.carplaynative.ksw.ZjSocketKeeper
import com.andrerinas.openheadunit.connection.carplaynative.ksw.ZjSocketOwner
import com.andrerinas.openheadunit.connection.wifi.modes.nativeaa.ExternalModuleCarrier
import com.andrerinas.openheadunit.connection.wifi.modes.nativeaa.HandshakeLink
import com.andrerinas.openheadunit.connection.wifi.modes.nativeaa.hct.HctLocalSocket
import com.andrerinas.openheadunit.utils.AppLog
import com.andrerinas.openheadunit.utils.ExternalBtPolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import java.io.File
import java.io.IOException

/**
 * Dials the ZJ daemon's socket and serves each link until the session ends; it sends no wake.
 * It stops only when the manager does. [onPhoneEvidence] runs at each connect so silent
 * attempts in an empty car never reach the handshake hard stop.
 *
 * While CarPlay listens on a KSW unit, [KswModule] owns the socket and hands it over for Android phones.
 */
class ZjSocketCarrier(
    private val socketPath: String = ExternalBtPolicy.ZJ_SOCKET_PATHS.first(),
    private val serve: suspend (HandshakeLink) -> Unit,
    private val isRunning: () -> Boolean,
    private val isSessionConnected: () -> Boolean,
    private val isHandshakeInFlight: () -> Boolean,
    private val isSettling: () -> Boolean,
    private val mayServeHandshake: () -> Boolean,
    private val onPhoneEvidence: () -> Unit,
    private val servedRefusals: () -> Int,
    /** Pre-lease / pre-dial admission check receiving the exact observed module MAC (R4-01 / H-01). */
    private val mayAdmitBeforeDial: (observedModuleMac: String?) -> Boolean = { true },
    /** Optional route-aware admission check distinguishing shared control line vs direct ZJ socket (R4-01). */
    private val mayAdmitForRoute: ((observedModuleMac: String?, hasSharedControlLine: Boolean) -> Boolean)? = null,
) : ExternalModuleCarrier {

    internal data class DirectDialResult(
        val stream: ZjSharedStream?,
        val outcome: ZjSocketPolicy.Outcome,
        val detail: String?,
    )

    @Volatile internal var directDialForTest: ((String) -> DirectDialResult)? = null

    companion object {
        const val POLL_INTERVAL_MS = 2_000L
        private const val WAKE_CHECK_MS = 250L
    }

    private val stateLock = Any()
    @Volatile private var stopped = false
    @Volatile private var activeStream: ZjSharedStream? = null
    @Volatile private var activeLink: HandshakeLink? = null
    @Volatile private var carrierJob: Job? = null
    @Volatile private var dialNow = false
    @Volatile private var wakeNoteLogged = false

    /** One object, so that only the carrier that set it clears it. */
    private val holdsModule: () -> Boolean =
        { ZjSocketOwner.heldBy(this) || activeStream != null || isSessionConnected() || isHandshakeInFlight() || isSettling() }

    private var attempts = 0
    private var refusedConnects = 0

    /** The daemon wakes the phone on its own; nothing is sent. */
    override val sendsWake: Boolean get() = false

    override fun requestWake(userAsked: Boolean) {
        if (!wakeNoteLogged) {
            wakeNoteLogged = true
            AppLog.i("NativeAA: [ZJ] this route sends no wake; the module brings the phone's link up by itself.")
        }
        if (userAsked) dialNow = true
    }

    private fun admits(observedModuleMac: String?, hasSharedControlLine: Boolean): Boolean =
        mayAdmitForRoute?.invoke(observedModuleMac, hasSharedControlLine)
            ?: mayAdmitBeforeDial(observedModuleMac)

    suspend fun run() {
        carrierJob = currentCoroutineContext()[Job]
        AppLog.i("NativeAA: [ZJ] Carrier started, watching $socketPath")
        KswModule.carrierStarted(
            holds = holdsModule,
            live = isSessionConnected,
            admitted = { observedAndroidMac -> admits(observedAndroidMac, hasSharedControlLine = true) },
        )
        try {
            serveUntilStopped()
        } finally {
            KswModule.carrierStopped(holdsModule)
            ZjSocketOwner.give(this)
            AppLog.i("NativeAA: [ZJ] Carrier stopped after $attempts attempts.")
        }
    }

    private suspend fun serveUntilStopped() {
        var socketMissingLogged = false
        while (true) {
            when (ZjSocketPolicy.decide(running(), isSessionConnected(), isHandshakeInFlight(), isSettling(), mayServeHandshake())) {
                ZjSocketPolicy.Action.STOP -> break
                ZjSocketPolicy.Action.WAIT -> { delay(POLL_INTERVAL_MS); continue }
                ZjSocketPolicy.Action.DIAL -> Unit
            }
            val shared = KswModule.shared()
            if (shared != null) {
                // R4-01: Revalidate the exact immutable LeaseOffer (observedMac + generation) at claim time;
                // denied offers are retired cleanly without disarming/closing a still-talking data socket.
                val offer = shared.takeAndroidAutoOffer { candidate ->
                    admits(candidate.observedMac, hasSharedControlLine = true)
                }
                if (offer == null) {
                    dialNow = false
                    delay(WAKE_CHECK_MS)
                    continue
                }
                dialNow = false
                val leaseLink = ZjLeaseHandshakeLink(
                    lease = offer.lease,
                    observedModuleMac = offer.observedMac,
                    offerGeneration = offer.generation,
                )
                val published = synchronized(stateLock) {
                    if (stopped || !running()) false else {
                        activeLink = leaseLink
                        true
                    }
                }
                if (!published) {
                    shared.discardAndroidAutoOffer(offer)
                    break
                }
                attempts++
                AppLog.i("NativeAA: [ZJ] serving over the socket shared with CarPlay (attempt #$attempts)")
                serveLink(leaseLink) { link ->
                    if (IphoneFirst.serve({ !offer.lease.active }) { serve(link) }) {
                        if (KswModule.iphoneConnected) {
                            AppLog.i("NativeAA: [ZJ] the phone is an iPhone; Android Auto's attempt ended for CarPlay")
                        } else {
                            AppLog.i("NativeAA: [ZJ] the module's shared socket closed; Android Auto's speculative attempt ended")
                        }
                    }
                }
                continue
            }
            if (!admits(observedModuleMac = null, hasSharedControlLine = false)) {
                dialNow = false
                pause(WAKE_CHECK_MS)
                continue
            }
            dialNow = false
            if (!File(socketPath).exists()) {
                if (!socketMissingLogged) {
                    AppLog.w("NativeAA: [ZJ] Socket $socketPath does not exist yet. Waiting...")
                    socketMissingLogged = true
                }
                delay(POLL_INTERVAL_MS)
                continue
            }
            socketMissingLogged = false

            // The socket's one owner: while a module, also one that still lets go of it, or the probe holds it, nothing is dialled.
            var unpublished = false
            val attempt = if (!ZjSocketOwner.take(this)) null else try {
                // Asked again now that the module holds off, so that the two never both open the socket.
                if (KswModule.shared() != null) null else dialDirectStream(socketPath).also { result ->
                    val stream = result.stream
                    if (stream != null) {
                        ZjSocketKeeper.newerOpened()
                        val published = synchronized(stateLock) {
                            if (stopped || !running()) false else {
                                activeStream = stream
                                true
                            }
                        }
                        if (!published) {
                            unpublished = true
                            ZjSocketKeeper.keep(stream, false)
                        }
                    }
                }
            } finally { if (activeStream == null) ZjSocketOwner.give(this) }
            if (unpublished) break
            if (attempt == null) { delay(WAKE_CHECK_MS); continue }
            val stream = attempt.stream
            if (stream == null) {
                refusedConnects++
                val gap = ZjSocketPolicy.retryDelayMs(afterServed = false, count = refusedConnects)
                val line = "NativeAA: [ZJ] connect to $socketPath failed (${attempt.outcome}: ${attempt.detail}); next try in ${gap}ms"
                if (refusedConnects == 1) AppLog.i(line) else AppLog.d(line)
                pause(gap)
                continue
            }
            val lease = stream.tryLease(fresh = false, waitMs = Long.MAX_VALUE)
            if (lease == null) {
                detachActiveStream(stream)?.let { ZjSocketKeeper.keep(it, false) }
                ZjSocketOwner.give(this)
                continue
            }
            val directLink = ZjLeaseHandshakeLink(lease)
            val published = synchronized(stateLock) {
                if (stopped || !running() || activeStream !== stream) false else {
                    activeLink = directLink
                    true
                }
            }
            if (!published) {
                runCatching { directLink.close() }
                detachActiveStream(stream)?.let { ZjSocketKeeper.keep(it, false) }
                ZjSocketOwner.give(this)
                break
            }
            refusedConnects = 0
            attempts++
            AppLog.i("NativeAA: [ZJ] Connected to $socketPath (attempt #$attempts)")
            try {
                serveLink(directLink)
            } finally {
                detachActiveStream(stream)?.let { ZjSocketKeeper.keep(it, false) }
                ZjSocketOwner.give(this)
            }
        }
    }

    private fun dialDirectStream(path: String): DirectDialResult {
        directDialForTest?.let { return it(path) }
        val result = ZjSocketConnector.connect(path)
        val sock = result.socket ?: return DirectDialResult(null, result.outcome, result.detail)
        val stream = try {
            ZjSharedStream(sock.inputStream, sock.outputStream, drains = false) { HctLocalSocket.close(sock) }
        } catch (e: IOException) {
            HctLocalSocket.close(sock)
            return DirectDialResult(null, ZjSocketPolicy.Outcome.TIMED_OUT, "stream setup failed: ${e.message}")
        }
        return DirectDialResult(stream, result.outcome, result.detail)
    }

    private fun detachActiveStream(expected: ZjSharedStream? = null): ZjSharedStream? =
        synchronized(stateLock) {
            val s = activeStream
            if (s != null && (expected == null || s === expected)) {
                activeStream = null
                s
            } else null
        }

    private suspend fun serveLink(link: HandshakeLink, exchange: suspend (HandshakeLink) -> Unit = serve) {
        try {
            // Re-check under stateLock so a concurrent close() never triggers a late onPhoneEvidence() callback (RC5-35).
            val stillActive = synchronized(stateLock) { !stopped && running() && activeLink === link }
            if (!stillActive) return
            // In here, so that a fault in it still closes the link.
            onPhoneEvidence()
            exchange(link)
        } catch (e: CancellationException) {
            // A session-end rearm cancels the handshake's own job, not this one.
            if (ZjSocketPolicy.cancellationEndsCarrier(stopped, currentCoroutineContext().isActive)) throw e
            AppLog.i("NativeAA: [ZJ] handshake was cancelled; the carrier keeps watching for the next drive.")
        } catch (e: Exception) {
            AppLog.w("NativeAA: [ZJ] handshake ended with ${e.javaClass.simpleName}: ${e.message}")
        } finally {
            link.close()
            synchronized(stateLock) {
                if (activeLink === link) activeLink = null
            }
        }
        // Cleared, handed to the keeper, and given back before the pause, so that a module or the probe is not held off
        // through it and the open socket is never closed directly. A no-op on the shared lease, which the module owns.
        detachActiveStream()?.let { ZjSocketKeeper.keep(it, false) }
        ZjSocketOwner.give(this)
        val gap = if (dialNow) 0L else ZjSocketPolicy.retryDelayMs(afterServed = true, count = servedRefusals())
        if (gap > 0L) pause(gap)
    }

    override fun close() {
        val (stream, link) = synchronized(stateLock) {
            stopped = true
            val s = activeStream
            val l = activeLink
            activeStream = null
            activeLink = null
            s to l
        }
        link?.close()
        stream?.let { ZjSocketKeeper.keep(it, false) }
    }

    private fun running(): Boolean = !stopped && isRunning() && carrierJob?.isActive != false

    /** Waits [ms], or less when the WiFi button asked for a dial now or the carrier stopped. */
    private suspend fun pause(ms: Long) {
        val until = SystemClock.elapsedRealtime() + ms
        while (running() && !dialNow && SystemClock.elapsedRealtime() < until) {
            delay(minOf(WAKE_CHECK_MS, maxOf(1L, until - SystemClock.elapsedRealtime())))
        }
    }
}
