package com.andrerinas.openheadunit.connection.carplaynative.airplay

import com.andrerinas.openheadunit.connection.carplaybox.BoxAudioSink
import com.andrerinas.openheadunit.connection.carplaybox.BoxVideoSink
import com.andrerinas.openheadunit.connection.carplaybox.CarPlayBoxAudioFormat
import com.andrerinas.openheadunit.connection.carplaynative.CarPlaySigner
import com.andrerinas.openheadunit.connection.carplaynative.ksw.KswAudioProfile
import com.andrerinas.openheadunit.connection.carplaynative.SignerException
import com.andrerinas.openheadunit.connection.carplaynative.airplay.RtspRoutes.Route
import com.andrerinas.openheadunit.connection.carplaynative.ksw.ModuleHandoff
import com.andrerinas.openheadunit.connection.carplaynative.ksw.IapNegotiation
import com.andrerinas.openheadunit.connection.carplaynative.ksw.TunnelControl
import com.andrerinas.openheadunit.connection.carplaynative.ksw.TunnelReader
import com.andrerinas.openheadunit.connection.carplaynative.iap2.Iap2Frame
import com.andrerinas.openheadunit.connection.carplaynative.codec.BinaryPlist
import com.andrerinas.openheadunit.connection.carplaynative.codec.PlistException
import com.andrerinas.openheadunit.connection.carplaynative.codec.PlistValue
import com.andrerinas.openheadunit.connection.carplaynative.codec.Rtsp
import com.andrerinas.openheadunit.connection.carplaynative.ksw.AacEld
import com.andrerinas.openheadunit.connection.carplaynative.ksw.CarPlayMicrophone
import com.andrerinas.openheadunit.connection.carplaynative.ksw.MicrophonePackets
import com.andrerinas.openheadunit.connection.carplaynative.ksw.Opus
import com.andrerinas.openheadunit.connection.carplaynative.ksw.VoiceDecoder
import com.andrerinas.openheadunit.connection.carplaynative.net.AirPlaySocketFactory
import com.andrerinas.openheadunit.connection.carplaynative.net.AirPlayTcpListener
import com.andrerinas.openheadunit.connection.carplaynative.net.AirPlayTcpStream
import com.andrerinas.openheadunit.connection.carplaynative.net.JvmAirPlaySocketFactory
import com.andrerinas.openheadunit.utils.AppLog
import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * The AirPlay receiver of one session, bound to [bindAddress] (the tunnel address only); [close] ends every thread and socket.
 * Follows xcertplay (https://github.com/shilapi/xcertplay) `airplay/AirPlaySession.kt` and `CarPlayMediaEngine.kt`,
 * with the peer check and the bounded buffers of DiPlay (https://github.com/shihabal3amri/DiPlay); the silence rule follows LIVI (https://github.com/f-io/LIVI) crate livi-cp.
 */
class AirPlayServer(
    private val bindAddress: InetAddress,
    private val info: InfoPlist.Config,
    private val identity: AirPlayIdentity,
    private val pairings: PairingStore,
    private val signer: CarPlaySigner,
    private val video: BoxVideoSink,
    private val audio: BoxAudioSink,
    private val listener: Listener,
    private val elapsed: () -> Long,
    private val acceptsPeer: (InetAddress) -> Boolean = { PeerGate.isNcmPeer(it, bindAddress) },
    private val nanoClock: () -> Long = System::nanoTime,
    private val wallClock: () -> Long = System::currentTimeMillis,
    private val sockets: AirPlaySocketFactory = JvmAirPlaySocketFactory(bindAddress),
    private val microphone: CarPlayMicrophone? = null,
    private val tunnelIdentity: Iap2Frame? = null,
    private val supportsPcm: () -> Boolean = { runCatching { KswAudioProfile.platformSupportsPcm() }.getOrDefault(false) },
    private val voiceDecoder: (AirPlayAudioRouting.Format, Int) -> VoiceDecoder = { format, frames ->
        if (format.codec == AirPlayAudioRouting.Codec.OPUS) Opus.decoder() else AacEld.decoder(format.sampleRate, format.channels, frames)
    },
    /** CR7-11: live night mode evaluated on each GET /info so the connect value always equals the live value. */
    private val currentNightMode: (() -> Boolean)? = null,
) : Closeable {

    interface Listener {
        /**
         * Gate called before accepting an incoming control connection. Returning `false` closes the
         * socket immediately without starting RTSP/video/audio or replacing an active session.
         */
        fun onControlConnectionAccepted(peer: String): Boolean = true

        /** The phone opened a control connection. [peer] is the short address text. */
        fun onControlConnection(peer: String)

        /** The size of the picture in the screen config. */
        fun onVideoSize(width: Int, height: Int)

        /** The first frame went to the decoder. */
        fun onStreaming()

        /** The user tapped the OEM "Return to Car" icon in CarPlay (`POST /command` with `type = "requestUI"`). */
        fun onRequestUi() = Unit

        /** The session ended on its own: a teardown, a silent phone or a lost channel after SETUP. Never called by [close]. */
        fun onEnded(reason: String)

        /** The current control connection ended before its SETUP. A replaced connection and [close] do not call it. */
        fun onEndedBeforeSetup(reason: String)

        // The same events with the number of the control connection they belong to: each accepted connection has its own,
        // also two of one listener. A listener that keeps state per connection overrides these; the others get the above.
        fun onControlConnectionAccepted(peer: String, connection: Int): Boolean = onControlConnectionAccepted(peer)
        fun onControlConnectionAccepted(peer: String, connection: Int, controllerId: String?): Boolean =
            onControlConnectionAccepted(peer, connection)
        fun onControlConnection(peer: String, connection: Int) = onControlConnection(peer)
        fun onVideoSize(width: Int, height: Int, connection: Int) = onVideoSize(width, height)
        fun onStreaming(connection: Int) = onStreaming()
        fun onRequestUi(connection: Int) = onRequestUi()
        fun onBootstrapComplete(connection: Int) = Unit
        fun onEnded(reason: String, connection: Int) = onEnded(reason)
        fun onEndedBeforeSetup(reason: String, connection: Int) = onEndedBeforeSetup(reason)
        /** An unverified wireless control connection was accepted (after peer check, before pair-verify) (F3). */
        fun onPendingConnectionOpened(connection: Int) = Unit
        /** A still-pending wireless control connection ended before promotion/pair-verify (F3). */
        fun onPendingConnectionEnded(connection: Int) = Unit
    }

    private val closed = AtomicBoolean(false)
    private val resources = Resources()
    private val connectionCount = AtomicInteger()
    private val throttle = KeyFrameThrottle()
    @Volatile private var current: Connection? = null
    /** An incoming connection waiting to pass pair-verify before replacing an authenticated [current]. */
    @Volatile private var pending: Connection? = null
    /** Replacing, detaching and the look at [current] and [pending] are one step under this. */
    private val currentLock = Any()
    /** Serializes listener admission and pending/current promotion outside [currentLock] (never taken by close/disconnect). */
    private val admissionLock = Any()
    @Volatile private var server: AirPlayTcpListener? = null
    private val maxX = (info.main.widthPixels and 0xffff).toInt()
    private val maxY = (info.main.heightPixels and 0xffff).toInt()
    private val touchLogged = AtomicBoolean(false)
    private val keyframeLogged = AtomicBoolean(false)

    /** Binds the control listener and returns its port. Call once. */
    fun start(): Int {
        check(!closed.get() && server == null) { "AirPlayServer is single use" }
        val listening = resources.track(
            try { sockets.bindTcp(7000, 2) } catch (_: IOException) { sockets.bindTcp(0, 2) },
        )
        server = listening
        resources.spawn("carplay-airplay-accept") { acceptLoop(listening) }
        return listening.localPort
    }

    /**
     * Sends a touch report. [contacts] are in pixels of the picture [pictureWidth] by [pictureHeight]; they are mapped to
     * the display /info declared and clamped to it. False when the event channel is not ready.
     */
    fun sendTouch(contacts: List<AirPlayTouchReport.Contact>, pictureWidth: Int, pictureHeight: Int): Boolean {
        val scaled = AirPlayTouchReport.toDisplay(contacts, pictureWidth, pictureHeight, maxX, maxY)
        val sent = current?.send(AirPlayCommands.touch(AirPlayTouchReport.touch(scaled))) == true
        if (!sent && touchLogged.compareAndSet(false, true)) AppLog.w("CarPlayNative: touch dropped, the event channel is not ready")
        return sent
    }

    /** Sends an arbitrary HID report (media, telephony, knob) on the event channel. */
    fun sendHidReport(uid: Long, report: ByteArray): Boolean =
        current?.send(AirPlayCommands.hidSendReport(uid, report)) == true

    /**
     * CR7-11: sends `setNightMode` on the active connection's event channel once RECORD has been
     * answered and `eventReady` is true; holds the last wanted value until then and deduplicates.
     */
    fun setNightMode(nightMode: Boolean) {
        current?.setNightMode(nightMode)
    }

    /** Asks the phone for a key frame of the main screen, at most once a second. [reason] goes to the log. */
    fun requestKeyframe(reason: String) {
        val connection = current
        if (connection == null || !connection.eventReady) {
            if (keyframeLogged.compareAndSet(false, true)) AppLog.i("CarPlayNative: keyframe not requested ($reason), the event channel is not ready")
            return
        }
        if (!throttle.tryAcquire(elapsed())) return
        if (connection.send(AirPlayCommands.forceKeyFrame())) AppLog.i("CarPlayNative: keyframe requested ($reason)") else throttle.release()
    }

    /** Drops the active client session (if any) without closing the listening socket. */
    fun disconnectCurrent(reason: String) {
        synchronized(currentLock) { current.also { current = null } }?.close(reason, quiet = true)
    }

    /** Drops control connection [connection] only, if it is still the current one; a newer one stays. */
    fun disconnect(connection: Int, reason: String) {
        synchronized(currentLock) { current?.takeIf { it.number == connection }?.also { current = null } }?.close(reason, quiet = true)
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        val (cur, pend) = synchronized(currentLock) {
            (current to pending).also { current = null; pending = null }
        }
        pend?.fenceNow()
        cur?.fenceNow()
        pend?.close("server closed", quiet = true)
        cur?.close("server closed", quiet = true)
        retireExecutor.shutdownNow()
        resources.close()
    }

    private fun acceptLoop(listening: AirPlayTcpListener) {
        while (!closed.get()) {
            val socket = try { listening.accept() } catch (_: IOException) { return }
            val peer = socket.peerAddress
            if (!acceptsPeer(peer)) {
                AppLog.w("CarPlayNative: AirPlay connection from a host outside the NCM link refused")
                runCatching { socket.close() }
                continue
            }
            val text = Ipv6Text.of(peer)
            AppLog.i("CarPlayNative: AirPlay connection from $text")
            val number = connectionCount.incrementAndGet()
            // Wireless control connections always prove their paired identity before claiming projection/media/WifiLock.
            val deferPromotion = info.wirelessMediaAudio
            if (deferPromotion) {
                val candidate = Connection(socket, peer, number, text, promoted = false)
                val oldPending = synchronized(admissionLock) {
                    synchronized(currentLock) {
                        if (closed.get()) null else pending.also { pending = candidate }
                    }
                }
                oldPending?.let { old ->
                    old.fenceNow()
                    retireAsync(old, "replaced by a newer pending connection")
                }
                if (closed.get()) { candidate.close("server closed", quiet = true); return }
                runCatching { listener.onPendingConnectionOpened(number) }
                candidate.start()
                continue
            }
            var connection: Connection? = null
            var replaced: Connection? = null
            var rollbackAdmission = false
            val admitted = synchronized(admissionLock) {
                if (closed.get()) return@synchronized false
                // A listener that fails while it admits refuses the connection; the loop goes on for the next one.
                val ok = try { listener.onControlConnectionAccepted(text, number) } catch (e: Exception) {
                    AppLog.w("CarPlayNative: AirPlay connection from $text failed to open (${e.javaClass.simpleName}: ${e.message})")
                    false
                }
                if (!ok) return@synchronized false
                val conn = Connection(socket, peer, number, text, promoted = true)
                conn.attachMediaLeases()
                val published = synchronized(currentLock) {
                    if (closed.get()) {
                        false
                    } else {
                        replaced = current
                        current = conn
                        true
                    }
                }
                if (!published) {
                    rollbackAdmission = true
                    false
                } else {
                    replaced?.fenceNow()
                    connection = conn
                    true
                }
            }
            if (rollbackAdmission) {
                runCatching { listener.onEndedBeforeSetup("server closed during admission", number) }
                runCatching { socket.close() }
                return
            }
            if (!admitted) {
                AppLog.w("CarPlayNative: AirPlay connection from $text refused by listener")
                runCatching { socket.close() }
                continue
            }
            runCatching { listener.onControlConnection(text, number) }
            replaced?.close("replaced by a new connection", quiet = true)
            val live = connection!!
            if (closed.get()) { live.close("server closed", quiet = true); return }
            live.start()
        }
    }

    private val activeAudioLeaseGen = java.util.concurrent.atomic.AtomicLong(0L)
    private val activeVideoLeaseGen = java.util.concurrent.atomic.AtomicLong(0L)
    private val videoLeaseLock = Any()
    /** Bounded single-thread daemon executor (0 idle threads) for retiring superseded connections off the M4 path (RC8-04). */
    private val retireExecutor = java.util.concurrent.ThreadPoolExecutor(
        0,
        1,
        30L,
        java.util.concurrent.TimeUnit.SECONDS,
        java.util.concurrent.LinkedBlockingQueue(),
    ) { r -> Thread(r, "carplay-airplay-retire").apply { isDaemon = true } }

    private fun retireAsync(old: Connection, reason: String) {
        try {
            retireExecutor.execute { old.close(reason, quiet = true) }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            old.close(reason, quiet = true)
        }
    }

    /** Promotes an authenticated pending connection to [current], replacing the older session only after pair-verify. */
    private fun promote(candidate: Connection): Boolean {
        var replaced: Connection? = null
        var rollbackAdmission = false
        var refusedPending = false
        val ok = synchronized(admissionLock) {
            if (closed.get()) return@synchronized false
            val stillPending = synchronized(currentLock) { !closed.get() && pending === candidate }
            if (!stillPending) return@synchronized false
            val admitted = try {
                listener.onControlConnectionAccepted(candidate.peerText, candidate.number, candidate.verifiedControllerId)
            } catch (e: Exception) {
                AppLog.w("CarPlayNative: AirPlay connection from ${candidate.peerText} failed to open (${e.javaClass.simpleName}: ${e.message})")
                false
            }
            if (!admitted) {
                AppLog.w("CarPlayNative: AirPlay connection from ${candidate.peerText} refused by listener")
                synchronized(currentLock) {
                    if (pending === candidate) {
                        pending = null
                        refusedPending = true
                    }
                }
                return@synchronized false
            }
            val swapped = synchronized(currentLock) {
                if (closed.get() || pending !== candidate) {
                    false
                } else {
                    pending = null
                    replaced = current
                    current = candidate
                    true
                }
            }
            if (!swapped) {
                rollbackAdmission = true
                false
            } else {
                // Fence superseded streams and rotate audio/video leases atomically before returning M4 (RC7-01 / RC8-03).
                replaced?.fenceNow()
                candidate.attachMediaLeases()
                true
            }
        }
        if (rollbackAdmission) {
            runCatching { listener.onEndedBeforeSetup("server closed during promotion", candidate.number) }
            return false
        }
        if (refusedPending && !closed.get()) {
            runCatching { listener.onPendingConnectionEnded(candidate.number) }
        }
        if (!ok) return false
        runCatching { listener.onControlConnection(candidate.peerText, candidate.number) }
        replaced?.let { old ->
            retireAsync(old, "replaced by an authenticated connection")
        }
        return true
    }

    /** Told with the connection's own number: a listener ends only that connection's session, never a newer one's. */
    private fun connectionEnded(connection: Connection, reason: String) {
        var pendingEnded = false
        synchronized(currentLock) {
            if (closed.get()) return
            if (pending === connection) {
                pending = null
                pendingEnded = true
            } else {
                if (current !== connection) return
                current = null
            }
        }
        if (pendingEnded) {
            runCatching { listener.onPendingConnectionEnded(connection.number) }
            return
        }
        if (!connection.setupDone) {
            AppLog.i("CarPlayNative: AirPlay connection ended before SETUP ($reason)")
            listener.onEndedBeforeSetup(reason, connection.number)
            return
        }
        if (connection.ended.compareAndSet(false, true)) listener.onEnded(reason, connection.number)
    }

    private class QueuedEvent(
        val cseq: Int,
        val type: String,
        val wire: ByteArray,
        val owner: Resources?,
    )

    private inner class Connection(
        private val socket: AirPlayTcpStream,
        val peer: InetAddress,
        val number: Int,
        val peerText: String,
        @Volatile private var promoted: Boolean,
    ) {
        private val own = Resources()
        private val formats = AudioChannelFormats()
        @Volatile private var audioLease: BoxAudioSink? = null
        @Volatile private var videoLease: BoxVideoSink? = null
        private val micCounters = HashMap<String, java.util.concurrent.atomic.AtomicLong>()
        private val screenLock = Any()
        private val isClosed = AtomicBoolean(false)
        private val connectedAt = elapsed()
        @Volatile private var authenticatedAt = -1L
        @Volatile private var sessionOpenAt = -1L
        @Volatile private var screenOpenAt = -1L
        @Volatile private var screenStreaming = false
        @Volatile private var verified = false
        val isAuthenticated: Boolean get() = (verified || cipher != null) && !isClosed.get()
        /** Cryptographically Ed25519-verified HAP/AirPlay controller ID from Pair-Verify M4 (N5). */
        val verifiedControllerId: String? get() = pairVerify.verifiedControllerId

        /** Instant non-blocking fence: stops new audio/video/event admissions and closes control TCP before async joins (RC8-03). */
        fun fenceNow() {
            own.fence()
            runCatching { socket.close() }
        }

        fun attachMediaLeases() {
            val rawAudio = audio.lease()
            val audioGen = activeAudioLeaseGen.incrementAndGet()
            audioLease = object : BoxAudioSink {
                private fun owned(): Boolean = activeAudioLeaseGen.get() == audioGen
                override fun open() = Unit
                override fun close() = Unit
                override fun lease(): BoxAudioSink = this
                override fun configure(channel: Int, format: CarPlayBoxAudioFormat.Format) {
                    if (owned()) rawAudio.configure(channel, format)
                }
                override fun configure(channel: Int, format: CarPlayBoxAudioFormat.Format, reserveMs: Long?) {
                    if (owned()) rawAudio.configure(channel, format, reserveMs)
                }
                override fun write(channel: Int, buf: ByteArray, off: Int, len: Int) {
                    if (owned()) rawAudio.write(channel, buf, off, len)
                }
                override fun ended(channel: Int) {
                    if (owned()) rawAudio.ended(channel)
                }
                override fun live(channel: Int): Boolean = !owned() || rawAudio.live(channel)
            }
            val rawVideo = video.lease()
            val videoGen = synchronized(videoLeaseLock) { activeVideoLeaseGen.incrementAndGet() }
            videoLease = object : BoxVideoSink by rawVideo {
                override fun decode(buf: ByteArray, off: Int, len: Int) {
                    if (activeVideoLeaseGen.get() == videoGen) rawVideo.decode(buf, off, len)
                }
                override fun selectFormat(width: Int, height: Int, fps: Int) {
                    synchronized(videoLeaseLock) {
                        if (activeVideoLeaseGen.get() == videoGen) rawVideo.selectFormat(width, height, fps)
                    }
                }
                override fun lease(): BoxVideoSink = this
            }
        }
        private val handoff = if (info.kswModule && info.wirelessMediaAudio) {
            ModuleHandoff(requireCallState = !info.disableAudioOutput) { AppLog.i(it) }
        } else null

        @Volatile private var negotiation: IapNegotiation? = null
        @Volatile private var tunnel: Resources? = null
        @Volatile private var readyTunnel: Resources? = null

        private fun checkHandoff() {
            if (handoff == null || handoff.claimed) return
            val plan = negotiation ?: return
            val active = tunnel
            val ready = active != null && active === readyTunnel && !active.isShut
            if (!plan.permits(ready, elapsed()) { AppLog.i("CarPlayNative: optional iAP tunnel wait expired") }) return
            if (!isClosed.get() && handoff.claim(eventReady, screen)) listener.onBootstrapComplete(number)
        }
        private val pairSetup = PairSetup(identity, pairings)
        private val pairVerify = PairVerify(identity, pairings)
        private val tracker = AirPlayCommandTracker()
        private val eventQueue = LinkedBlockingQueue<QueuedEvent>(EVENT_QUEUE)
        private val eventWriteLock = Any()
        private val cseq = AtomicInteger()
        private val authLogged = AtomicBoolean(false)
        private val queueLogged = AtomicBoolean(false)
        /** 0.26: the deepest the event queue was in this connection, logged at each new power of two from 8 on. */
        private val deepest = java.util.concurrent.atomic.AtomicInteger(0)
        @Volatile private var cipher: ControlCipher? = null
        @Volatile private var eventCipher: ControlCipher? = null
        @Volatile private var eventSocket: AirPlayTcpStream? = null
        @Volatile var eventReady = false
            private set
        @Volatile var setupDone = false
            private set
        private val nightModeLock = Any()
        @Volatile private var recordAnswered = false
        private var pendingNightMode: Boolean? = null
        private var lastSentNightMode: Boolean? = null

        /** Once per connection: the wireless manager keeps one server for many sessions. */
        val ended = AtomicBoolean(false)
        @Volatile private var silence: PhoneSilence? = null
        @Volatile private var screen: Resources? = null
        private val audioStreams = HashMap<Int, Resources>()
        @Volatile private var requestedAudio = false
        @Volatile private var requestedScreen = false
        @Volatile private var fullTeardownReceived = false
        private var sessionOpen = false
        // Rtsp.parse caps a header at 64 KiB and a body at 1 MiB; a record is at most 64 KiB, so both buffers stay bounded.
        private var encrypted = ByteArray(0)
        private var plain = ByteArray(0)
        private var inFlight: String? = null
        private val pcmSupported by lazy { handoff != null && KswAudioProfile.eligible(info) && supportsPcm() }

        fun start() {
            own.spawn("carplay-airplay-control-$number") { run() }
        }

        /** Queues a command for the event channel. False when the channel is not ready or the queue is full. */
        fun send(command: PlistValue.Dict, owner: Resources? = null): Boolean {
            if (!eventReady) return false
            val number = cseq.incrementAndGet()
            val type = command["type"]?.asText ?: "?"
            val queued = eventQueue.offer(QueuedEvent(number, type, AirPlayCommands.eventRequest(command, number), owner))
            if (!queued && queueLogged.compareAndSet(false, true)) AppLog.w("CarPlayNative: the event queue is full ($EVENT_QUEUE); a command was dropped")
            if (queued) noteDepth(eventQueue.size)
            return queued
        }

        /** CR7-11: holds the latest wanted night mode until both RECORD is answered and eventReady is true. */
        fun setNightMode(nightMode: Boolean) {
            synchronized(nightModeLock) {
                pendingNightMode = nightMode
                flushPendingNightModeLocked()
            }
        }

        private fun flushPendingNightModeLocked() {
            if (!recordAnswered || !eventReady) return
            val wanted = pendingNightMode ?: return
            if (lastSentNightMode == wanted) {
                pendingNightMode = null
                return
            }
            if (send(AirPlayCommands.setNightMode(wanted))) {
                lastSentNightMode = wanted
                pendingNightMode = null
            }
        }

        /**
         * For the knob (0.26): turns that wait here show as a queue that grows; the log says so at most 5 times a
         * connection (8, 16, 32, 64, 128). A queue that never reaches 8 means the commands left as fast as they came.
         */
        private fun noteDepth(depth: Int) {
            if (depth < 8) return
            while (true) {
                val before = deepest.get()
                if (depth <= before) return
                if (!deepest.compareAndSet(before, depth)) continue
                if (Integer.highestOneBit(depth) > Integer.highestOneBit(maxOf(before, 1))) AppLog.i("CarPlayNative: $depth commands wait for the event channel")
                return
            }
        }

        fun close(reason: String, quiet: Boolean) {
            val claimed = synchronized(screenLock) {
                if (!isClosed.compareAndSet(false, true)) false
                else {
                    screen = null
                    screenStreaming = false
                    screenOpenAt = -1L
                    true
                }
            }
            if (!claimed) return
            finishClose(reason, quiet)
        }

        /**
         * Derives spontaneous terminal classification centrally from authenticated full-session TEARDOWN state.
         * Explicit local stops and server shutdown pass `quiet = true` and bypass this path, preserving local precedence.
         */
        private fun spontaneousEndReason(reason: String): String =
            if (fullTeardownReceived) PHONE_TEARDOWN_REASON else reason

        private fun finishClose(reason: String, quiet: Boolean) {
            if (info.kswModule && (requestedScreen || requestedAudio)) {
                AppLog.i("CarPlayNative: session end (screen=$requestedScreen, audio=$requestedAudio)")
            }
            eventReady = false
            own.fence()
            runCatching { socket.close() }
            // Every stream group is tracked by own; walking audioStreams here could race a SETUP on the control thread.
            own.close()
            audioLease?.let { lease -> formats.releaseAll { channel -> runCatching { lease.ended(channel) } } }
            if (!quiet) connectionEnded(this, spontaneousEndReason(reason))
        }

        private fun deadlineExpired(now: Long): String? {
            if (cipher == null) {
                return if (now - connectedAt >= PRE_AUTH_DEADLINE_MS) {
                    "control connection timed out before pair-verify"
                } else null
            }
            if (!sessionOpen) {
                val authAt = authenticatedAt
                return if (authAt >= 0L && now - authAt >= PRE_SETUP_DEADLINE_MS) {
                    "control connection timed out before SETUP"
                } else null
            }
            if (!eventReady) {
                val openAt = sessionOpenAt
                return if (openAt >= 0L && now - openAt >= INCOMPLETE_SESSION_DEADLINE_MS) {
                    "session timed out before event and screen channels were ready"
                } else null
            }
            if (requestedScreen && !screenStreaming) {
                val since = screenOpenAt.takeIf { it >= 0L } ?: sessionOpenAt
                return if (since >= 0L && now - since >= INCOMPLETE_SESSION_DEADLINE_MS) {
                    "session timed out before event and screen channels were ready"
                } else null
            }
            return null
        }

        private fun run() {
            var reason = "the phone closed the control connection"
            try {
                socket.setSoTimeout(POLL_MS)
                val input = socket.inputStream
                val output = socket.outputStream
                val buffer = ByteArray(READ_BYTES)
                while (!isClosed.get()) {
                    val now = elapsed()
                    if (negotiation?.optional == true && silence?.isSilent(now) != true) checkHandoff()
                    deadlineExpired(now)?.let { reason = it; break }
                    val count = try { input.read(buffer) } catch (_: SocketTimeoutException) {
                        val after = elapsed()
                        if (silence?.isSilent(after) == true) { reason = "the phone has been silent for ${PhoneSilence.SILENT_MS / 1000} s"; break }
                        deadlineExpired(after)?.let { reason = it; break }
                        continue
                    }
                    if (count < 0) break
                    silence?.heard(elapsed())
                    val failure = onBytes(buffer, count, output)
                    if (failure != null) { reason = failure; break }
                }
            } catch (e: IOException) {
                if (!isClosed.get()) reason = failed(e)
            } catch (e: RuntimeException) {
                reason = failed(e)
            }
            close(reason, quiet = false)
        }

        /** Names the message, the request in flight and where it threw: users' logs carry no stack trace. */
        private fun failed(e: Exception): String {
            val during = inFlight?.let { ", during $it" } ?: ""
            val top = e.stackTrace.firstOrNull()?.let { " at ${it.className.substringAfterLast('.')}.${it.methodName}" } ?: ""
            val ours = e.stackTrace.firstOrNull { it.className.startsWith("com.andrerinas.") }
                ?.let { " from ${it.className.substringAfterLast('.')}.${it.methodName}" } ?: ""
            return "control connection failed (${e.javaClass.simpleName}: ${e.message}$during$top$ours)"
        }

        /** Returns a reason to end the connection, or null. */
        private fun onBytes(chunk: ByteArray, count: Int, output: java.io.OutputStream): String? {
            val active = cipher
            val authenticated = active != null
            val data = if (active == null) chunk.copyOf(count) else {
                encrypted += chunk.copyOf(count)
                val decrypted = active.decrypt(encrypted) ?: return "a control record failed its tag"
                encrypted = decrypted.rest
                decrypted.data
            }
            plain += data
            val parsed = Rtsp.parse(plain)
            if (parsed is Rtsp.Parsed.TooLarge) return "an RTSP message was too large"
            if (parsed !is Rtsp.Parsed.Ok) return "an RTSP message was malformed"
            plain = parsed.rest
            for ((index, request) in parsed.requests.withIndex()) {
                inFlight = request.method
                val route = RtspRoutes.route(request.method, request.path, authenticated)
                val response = try { handle(request, authenticated) } catch (e: SignerException) {
                    AppLog.w("CarPlayNative: the MFi signer failed (${e.message})")
                    Rtsp.Response(500)
                } catch (e: RuntimeException) {
                    AppLog.w("CarPlayNative: AirPlay ${request.method} failed (${e.javaClass.simpleName})")
                    Rtsp.Response(500)
                }
                val wire = Rtsp.buildResponse(request, response)
                if (!authenticated && cipher == null) {
                    val keys = pairVerify.controlKeys
                    if (keys != null) {
                        if (index < parsed.requests.lastIndex || plain.isNotEmpty()) {
                            inFlight = null
                            return "unexpected plaintext data after pair-verify"
                        }
                        // Mark verified before publishing current so concurrent /pair-setup requests see an authenticated session (RC7-11).
                        verified = true
                        if (!promoted) {
                            if (!promote(this)) {
                                verified = false
                                inFlight = null
                                return "pending connection was not admitted"
                            }
                            promoted = true
                        }
                        cipher = ControlCipher(keys.readKey, keys.writeKey)
                        authenticatedAt = elapsed()
                        AppLog.i("CarPlayNative: pair-verify done")
                        output.write(wire)
                        output.flush()
                        inFlight = null
                        break
                    }
                }
                output.write(active?.encrypt(wire) ?: wire)
                output.flush()
                if (route == Route.Record && response.status in 200..299) {
                    synchronized(nightModeLock) {
                        recordAnswered = true
                        flushPendingNightModeLocked()
                    }
                }
                inFlight = null
            }
            return null
        }

        private fun handle(request: Rtsp.Request, authenticated: Boolean): Rtsp.Response = when (RtspRoutes.route(request.method, request.path, authenticated)) {
            Route.NeedsPairVerify -> Rtsp.Response(RtspRoutes.STATUS_NEEDS_PAIR_VERIFY)
            Route.PairSetup -> {
                if (authenticated) {
                    Rtsp.Response(400)
                } else if (synchronized(currentLock) { current?.isAuthenticated == true && current !== this }) {
                    // Never allow an unauthenticated newcomer to enroll/overwrite controller keys while a paired session is active.
                    Rtsp.Response(RtspRoutes.STATUS_NEEDS_PAIR_VERIFY)
                } else {
                    Rtsp.Response(headers = listOf("Content-Type" to RtspRoutes.CONTENT_PAIRING), body = pairSetup.handle(request.body))
                }
            }
            Route.PairVerify -> {
                if (authenticated) {
                    Rtsp.Response(400)
                } else {
                    Rtsp.Response(headers = listOf("Content-Type" to RtspRoutes.CONTENT_PAIRING), body = pairVerify.handle(request.body))
                }
            }
            Route.AuthSetup -> {
                val body = AuthSetup.handle(request.body, signer)
                if (body == null) Rtsp.Response(400) else {
                    if (authLogged.compareAndSet(false, true)) AppLog.i("CarPlayNative: auth-setup done")
                    Rtsp.Response(headers = listOf("Content-Type" to RtspRoutes.CONTENT_OCTET), body = body)
                }
            }
            Route.Info -> {
                val effectiveInfo = currentNightMode?.invoke()?.let { info.withNightMode(it) } ?: info
                val body = if (effectiveInfo.kswMainMedia && !effectiveInfo.disableAudioOutput) {
                    KswAudioProfile.encode(effectiveInfo, pcmSupported)
                } else {
                    InfoPlist.encode(effectiveInfo)
                }
                AppLog.i("CarPlayNative: /info sent (audio=${!effectiveInfo.disableAudioOutput}, rate=${effectiveInfo.entertainmentSampleRate}, wirelessMedia=${effectiveInfo.wirelessMediaAudio}, kswLivi=$pcmSupported, night=${effectiveInfo.main.uiNight})")
                Rtsp.Response(
                    headers = listOf("Content-Type" to RtspRoutes.CONTENT_PLIST),
                    body = body,
                )
            }
            Route.Setup -> setup(request)
            Route.Record -> Rtsp.Response(headers = listOf("Audio-Latency" to "0"))
            Route.Teardown -> teardown(request)
            Route.Command -> {
                val command = decode(request.body) as? PlistValue.Dict
                val type = command?.get("type")?.asText
                val params = command?.get("params") as? PlistValue.Dict
                handoff?.command(type, params)
                checkHandoff()
                if (type == "requestUI") {
                    AppLog.i("CarPlayNative: phone requested host UI (OEM icon tapped)")
                    listener.onRequestUi(number)
                }
                Rtsp.Response()
            }
            Route.Feedback -> Rtsp.Response(
                headers = listOf("Content-Type" to RtspRoutes.CONTENT_PLIST),
                body = BinaryPlist.encode(PlistValue.Dict(emptyList())),
            )
            Route.Options -> Rtsp.Response(
                headers = listOf("Public" to "SETUP, RECORD, TEARDOWN, FLUSH, OPTIONS, GET_PARAMETER, SET_PARAMETER, POST, GET"),
            )
            Route.Other -> Rtsp.Response()
        }

        private fun decode(body: ByteArray): PlistValue? = try { BinaryPlist.decode(body) } catch (_: PlistException) { null }

        private fun rejectedSetup(): Rtsp.Response {
            if (handoff != null) AppLog.w("CarPlayNative: malformed SETUP request")
            return Rtsp.Response(400)
        }

        private fun setup(request: Rtsp.Request): Rtsp.Response {
            val body = decode(request.body) ?: return rejectedSetup()
            val shared = pairVerify.sharedSecret ?: return Rtsp.Response(500)
            val answer = when (val parsed = SetupNegotiation.parse(body)) {
                null -> return rejectedSetup()
                is SetupNegotiation.Request.SessionSetup -> openSession(parsed.session)
                is SetupNegotiation.Request.Streams -> openStreams(parsed.streams, shared)
            } ?: return Rtsp.Response(400)
            return Rtsp.Response(headers = listOf("Content-Type" to RtspRoutes.CONTENT_PLIST), body = BinaryPlist.encode(answer))
        }

        private fun openSession(session: SetupNegotiation.Session): PlistValue.Dict? {
            if (sessionOpen) { AppLog.w("CarPlayNative: a second session SETUP was refused"); return null }
            val sessionGroup = own.child()
            try {
                val now = elapsed()
                val quiet = PhoneSilence(now)
                val timingPort = TimingChannel(sockets, peer, session.peerTimingPort, sessionGroup, quiet, elapsed, nanoClock, wallClock).listen()
                val keepAlivePort = if (session.wantsKeepAlive) KeepAliveChannel(sockets, peer, sessionGroup, quiet, elapsed).listen() else null
                val eventPort = openEvent(sessionGroup)
                val eligible = handoff != null && tunnelIdentity != null
                val plan = IapNegotiation(session.offeredFeatures, eligible)
                val requested = if (plan.optional) session.offeredFeatures + IapNegotiation.CHANNEL else session.offeredFeatures
                val features = SetupNegotiation.enabledFeatures(requested, info.main.viewArea != null, tunnel = eligible)
                silence = quiet
                negotiation = plan
                sessionOpenAt = now
                sessionOpen = true
                if (handoff != null) {
                    AppLog.i("CarPlayNative: iAP tunnel offered=${plan.explicit} accepted=${plan.accepted} eligible=$eligible keepAlive=${keepAlivePort != null}")
                }
                return SetupNegotiation.sessionResponse(timingPort, eventPort, keepAlivePort, features)
            } catch (e: Exception) {
                sessionGroup.close()
                throw e
            }
        }

        private fun openEvent(group: Resources): Int {
            val listening = group.track(sockets.bindTcp(0, 1))
            group.spawn("carplay-event-accept") {
                try {
                    val accepted = group.track(listening.acceptFrom(peer) { AppLog.w("CarPlayNative: event channel refused a host outside the session") })
                    runCatching { listening.close() }
                    serveEvents(accepted, group)
                } catch (_: IOException) {
                    // closed with the connection
                } catch (e: RuntimeException) {
                    if (!isClosed.get()) close("the event accept failed (${e.javaClass.simpleName})", quiet = false)
                }
            }
            return listening.localPort
        }

        private fun serveEvents(event: AirPlayTcpStream, group: Resources) {
            var reason = "the event channel closed"
            try {
                val shared = pairVerify.sharedSecret ?: return close("pair-verify secret missing", quiet = false)
                event.setTcpNoDelay(true)
                val keys = StreamKeys.events(shared)
                val sealing = ControlCipher(keys.readKey, keys.writeKey)
                eventCipher = sealing
                eventSocket = event
                group.spawn("carplay-event-write") { writeEvents() }
                eventReady = true
                synchronized(nightModeLock) { flushPendingNightModeLocked() }
                checkHandoff()
                AppLog.i("CarPlayNative: event channel open")
                var pending = ByteArray(0)
                var framed = ByteArray(0)
                val buffer = ByteArray(READ_BYTES)
                val input = event.inputStream
                while (!isClosed.get()) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    pending += buffer.copyOf(count)
                    val decrypted = sealing.decrypt(pending)
                    if (decrypted == null) { reason = "an event record failed its tag"; break }
                    pending = decrypted.rest
                    framed += decrypted.data
                    val parsed = Rtsp.parse(framed)
                    if (parsed is Rtsp.Parsed.TooLarge) { reason = "an event message was too large"; break }
                    if (parsed !is Rtsp.Parsed.Ok) { reason = "an event message was malformed"; break }
                    framed = parsed.rest
                    parsed.requests.forEach(::onEventMessage)
                }
            } catch (e: IOException) {
                if (!isClosed.get()) reason = "the event channel failed (${e.javaClass.simpleName})"
            } catch (e: RuntimeException) {
                if (!isClosed.get()) reason = "the event channel failed (${e.javaClass.simpleName})"
            }
            close(reason, quiet = false)
        }

        private fun onEventMessage(message: Rtsp.Request) {
            if (message.method.startsWith("RTSP/") || message.method.startsWith("HTTP/")) {
                val cseq = message.headers["cseq"]?.toIntOrNull() ?: return
                val status = message.path.toIntOrNull()
                if (status != null && status in 200..299) {
                    val answered = tracker.answered(cseq) ?: return
                    if (answered.type == AirPlayCommands.TYPE_NIGHT_MODE) {
                        AppLog.i("CarPlayNative: setNightMode answered (#${answered.count})")
                    } else if (answered.shouldLog) {
                        AppLog.i("CarPlayNative: command ${answered.type} answered (#${answered.count})")
                    }
                } else {
                    val rejected = tracker.rejected(cseq) ?: return
                    if (rejected == AirPlayCommands.TYPE_NIGHT_MODE) {
                        AppLog.w("CarPlayNative: setNightMode rejected (status=${status ?: "malformed"})")
                    } else {
                        AppLog.w("CarPlayNative: command $rejected rejected (status=${status ?: "malformed"})")
                    }
                }
                return
            }
            // The phone's own requests on the event channel get an empty 200.
            val reply = Rtsp.buildResponse(message, Rtsp.Response())
            writeSealed(reply)
        }

        private fun writeEvents() {
            var sendingCseq: Int? = null
            try {
                while (!isClosed.get()) {
                    val next = eventQueue.poll(POLL_MS.toLong(), TimeUnit.MILLISECONDS) ?: continue
                    if (next.owner?.isShut == true) continue
                    sendingCseq = next.cseq
                    tracker.sent(next.cseq, next.type)
                    writeSealed(next.wire)
                    sendingCseq = null
                }
            } catch (_: InterruptedException) {
                // close() interrupts the writer.
                sendingCseq?.let { tracker.cancel(it) }
            } catch (e: IOException) {
                sendingCseq?.let { tracker.cancel(it) }
                if (!isClosed.get()) close("the event write failed (${e.javaClass.simpleName})", quiet = false)
            } catch (e: RuntimeException) {
                sendingCseq?.let { tracker.cancel(it) }
                if (!isClosed.get()) close("the event write failed (${e.javaClass.simpleName})", quiet = false)
            }
        }

        private fun writeSealed(plainBytes: ByteArray) {
            synchronized(eventWriteLock) {
                val sealing = eventCipher ?: return
                val out = (eventSocket ?: return).outputStream
                out.write(sealing.encrypt(plainBytes))
                out.flush()
            }
        }

        private fun openTunnel(seed: String, shared: ByteArray): PlistValue.Dict? {
            val id = tunnelIdentity ?: return null
            if (negotiation?.accepted != true || tunnel?.isShut == false || isClosed.get()) return null
            val group = own.child()
            val listening = try {
                group.track(sockets.bindTcp(0, 1))
            } catch (_: IOException) {
                group.close()
                AppLog.w("CarPlayNative: iAP tunnel bind failed")
                return null
            }
            val port = listening.localPort
            tunnel = group
            group.spawn("carplay-iap-tunnel") {
                try {
                    val tcp = group.track(listening.acceptFrom(peer) {})
                    listening.close()
                    tcp.setSoTimeout(100)
                    // SETUP can precede connection of the event writer.
                    for (attempt in 1..100) {
                        if (eventReady || group.isShut) break
                        Thread.sleep(50)
                    }
                    check(eventReady && !group.isShut)
                    val reader = TunnelReader(StreamKeys.dataStream(shared, seed))
                    AppLog.i("CarPlayNative: iAP tunnel connected")
                    val control = TunnelControl(signer, id, emit = { bytes ->
                        !group.isShut && send(PlistValue.dict(
                            "type" to PlistValue.Text("iAPSendMessage"),
                            "params" to PlistValue.dict("data" to PlistValue.Data(bytes)),
                        ), group)
                    }, ready = {
                        if (!group.isShut && tunnel === group) {
                            readyTunnel = group
                            AppLog.i("CarPlayNative: iAP tunnel media remote ready")
                            checkHandoff()
                        }
                    }, progress = { AppLog.i("CarPlayNative: iAP tunnel $it") }, subscribe = true)
                    val input = tcp.inputStream
                    val buffer = ByteArray(16384)
                    control.start(elapsed())
                    while (!group.isShut) {
                        val n = try { input.read(buffer) } catch (_: SocketTimeoutException) { 0 }
                        if (n < 0) break
                        if (n == 0) control.step(elapsed())
                        else reader.feed(buffer.copyOf(n)) { control.step(elapsed(), it) }
                    }
                } catch (_: Exception) {
                    if (!group.isShut) AppLog.w("CarPlayNative: iAP tunnel control failed")
                } finally {
                    group.close()
                    AppLog.i("CarPlayNative: iAP tunnel ended")
                }
            }
            AppLog.i("CarPlayNative: iAP tunnel listening")
            return PlistValue.dict("type" to PlistValue.Integer(130), "streamID" to PlistValue.Integer(1),
                "dataPort" to PlistValue.Integer(port.toLong()))
        }

        private fun openStreams(streams: List<SetupNegotiation.Stream>, shared: ByteArray): PlistValue.Dict {
            val entries = ArrayList<PlistValue>()
            var seenScreen = false
            var seenIap = false
            val seenAudioTypes = HashSet<Int>()
            for (stream in streams) {
                when (stream) {
                    is SetupNegotiation.Stream.Screen -> {
                        if (seenScreen) {
                            AppLog.w("CarPlayNative: duplicate screen stream in one SETUP refused")
                            continue
                        }
                        seenScreen = true
                        AppLog.i("CarPlayNative: SETUP stream screen (connId=${stream.connectionId != null})")
                        screenEntry(stream, shared)?.let {
                            requestedScreen = true
                            entries.add(it)
                        }
                    }
                    is SetupNegotiation.Stream.Audio -> {
                        if (!seenAudioTypes.add(stream.type)) {
                            AppLog.w("CarPlayNative: duplicate audio stream type=${stream.type} in one SETUP refused")
                            continue
                        }
                        requestedAudio = true
                        // Never echo arbitrary text from the peer into diagnostics.
                        val purpose = when (stream.audioType) {
                            "media", "telephony", "speechRecognition", "alert", "default" -> stream.audioType
                            else -> "other"
                        }
                        val entry = audioEntry(stream, shared, purpose)
                        val codec = AirPlayAudioRouting.formatFor(stream.formatBits).codec
                        AppLog.i("CarPlayNative: SETUP audio type=${stream.type} purpose=$purpose codec=$codec accepted=${entry != null}")
                        entry?.let(entries::add)
                    }
                    is SetupNegotiation.Stream.Iap -> {
                        if (seenIap) {
                            AppLog.w("CarPlayNative: duplicate iAP tunnel in one SETUP refused")
                            continue
                        }
                        seenIap = true
                        val response = openTunnel(stream.seed, shared)
                        if (response != null) entries.add(response) else if (handoff != null) AppLog.i("CarPlayNative: iAP tunnel declined")
                    }
                    is SetupNegotiation.Stream.Unsupported -> AppLog.i("CarPlayNative: stream type ${stream.type} is not served")
                }
            }
            if (entries.isNotEmpty()) fullTeardownReceived = false
            setupDone = true
            return SetupNegotiation.streamsResponse(entries)
        }

        private fun screenEntry(stream: SetupNegotiation.Stream.Screen, shared: ByteArray): PlistValue? {
            val id = stream.connectionId
            if (id == null) {
                AppLog.w("CarPlayNative: the screen stream has no streamConnectionID; refused")
                return null
            }
            val group = own.child()
            val events = object : ScreenReceiver.Events {
                override fun onVideoSize(width: Int, height: Int) {
                    val active = synchronized(screenLock) { screen === group && !isClosed.get() }
                    if (active) listener.onVideoSize(width, height, number)
                }
                override fun onFirstFrame() {
                    val active = synchronized(screenLock) {
                        if (screen !== group || isClosed.get()) false
                        else {
                            screenStreaming = true
                            true
                        }
                    }
                    if (!active) return
                    listener.onStreaming(number)
                    negotiation?.frame(elapsed())
                    handoff?.frame(group)
                    checkHandoff()
                }
                override fun onScreenEnded(reason: String) {
                    // Linearize screen-group check and terminal close claim under screenLock so an old screen
                    // callback cannot close a newly published replacement screen (RC8-02).
                    val shouldClose = synchronized(screenLock) {
                        if (screen !== group || !isClosed.compareAndSet(false, true)) false
                        else {
                            screen = null
                            screenStreaming = false
                            screenOpenAt = -1L
                            true
                        }
                    }
                    if (shouldClose) finishClose(reason, quiet = false)
                }
            }
            // Stage the replacement listener before tearing down the active screen stream.
            val sink = videoLease ?: video.lease()
            val port = try {
                ScreenReceiver(StreamKeys.dataStream(shared, id), sockets, peer, group, sink, events, own).listen()
            } catch (e: Exception) {
                group.close()
                throw e
            }
            val stillCurrentBeforeReplace = synchronized(currentLock) { current === this && !isClosed.get() }
            if (!stillCurrentBeforeReplace) {
                group.close()
                return null
            }
            if (!replaceScreen(group)) return null
            val stillCurrentAfterReplace = synchronized(currentLock) { current === this && !isClosed.get() }
            if (!stillCurrentAfterReplace) {
                replaceScreen(null)
                return null
            }
            val targetFps = (info.main.fps ?: 60L).toInt().coerceAtLeast(15)
            sink.selectFormat(info.main.widthPixels.toInt(), info.main.heightPixels.toInt(), targetFps)
            return SetupNegotiation.screenEntry(InfoPlist.STREAM_TYPE_MAIN_SCREEN, port)
        }

        private fun audioEntry(stream: SetupNegotiation.Stream.Audio, shared: ByteArray, purpose: String): PlistValue? {
            val lease = audioLease
            if (lease == null) {
                AppLog.w("CarPlayNative: audio stream ${stream.type} refused before audio session lease")
                return null
            }
            val id = stream.connectionId
            val format = AirPlayAudioRouting.formatOrNull(stream.formatBits)
            if (format == null) {
                AppLog.w("CarPlayNative: audio stream ${stream.type} has unsupported format bits 0x${stream.formatBits.toString(16)}; refused")
                return null
            }
            val channel = AirPlayAudioRouting.channelFor(stream.type, format, stream.audioType)
            if (id == null || channel == null) {
                AppLog.w("CarPlayNative: the audio stream ${stream.type} has no streamConnectionID; refused")
                return null
            }
            if (stream.framesPerPacket < 0) {
                AppLog.w("CarPlayNative: audio stream ${stream.type} has out-of-range framesPerPacket; refused")
                return null
            }
            val eldFrames = if (format.codec == AirPlayAudioRouting.Codec.AAC_ELD) {
                AacEld.framesOrNull(stream.framesPerPacket) ?: run {
                    AppLog.w("CarPlayNative: audio stream ${stream.type} requested unsupported AAC-ELD framesPerPacket=${stream.framesPerPacket}; refused")
                    return null
                }
            } else {
                AacEld.DEFAULT_FRAMES
            }
            if (format.codec == AirPlayAudioRouting.Codec.LPCM && stream.framesPerPacket > 0) {
                val pcmBytes = stream.framesPerPacket.toLong() * format.channels * 2L
                if (pcmBytes > AudioReceiver.MAX_PCM_PAYLOAD_BYTES) {
                    AppLog.w("CarPlayNative: audio stream ${stream.type} PCM framesPerPacket=${stream.framesPerPacket} exceeds datagram limit; refused")
                    return null
                }
            }
            val needsMic = microphone != null &&
                stream.type == AirPlayAudioRouting.STREAM_TYPE_AUDIO &&
                stream.microphonePort != 0 &&
                format.channels == 1 &&
                format.codec != AirPlayAudioRouting.Codec.AAC_LC
            if (needsMic && !micCounters.containsKey(id) && micCounters.size >= MAX_MIC_COUNTERS) {
                AppLog.w("CarPlayNative: microphone connectionId cap ($MAX_MIC_COUNTERS) reached; stream refused")
                return null
            }
            val voiceOwner = if (format.isVoice) {
                try {
                    java.util.concurrent.atomic.AtomicReference<VoiceDecoder?>(voiceDecoder(format, eldFrames))
                } catch (e: Exception) {
                    AppLog.w("CarPlayNative: no decoder for audio ${stream.type} $purpose (${e.message}); stream refused")
                    return null
                }
            } else null
            // Stage the replacement group completely before retiring the currently running stream of the same type.
            val group = own.child()
            if (voiceOwner != null) {
                group.track(java.io.Closeable { voiceOwner.getAndSet(null)?.let { runCatching { it.close() } } })
            }
            try {
                val reserveMs = AirPlayAudioRouting.mediaReserveMs(stream.type, format, stream.latencyMs)
                val receiver = AudioReceiver(
                    StreamKeys.dataStream(shared, id), sockets, peer, stream.type, purpose, format, channel, formats, lease, group, own,
                    voiceDecoder = { voiceDecoder(format, eldFrames) },
                    takePreopenedVoice = { voiceOwner?.getAndSet(null) },
                    reserveMs = reserveMs,
                    elapsed = elapsed,
                )
                val (data, control) = receiver.listen()
                startMicrophone(stream, id, format, StreamKeys.microphone(shared, id), group)
                audioStreams.put(stream.type, group)?.close()
                return SetupNegotiation.audioEntry(stream, data, control)
            } catch (e: Exception) {
                group.close()
                throw e
            }
        }

        /** The phone names a port when it wants to hear us. The stream's end closes the socket, which ends the recording. */
        private fun startMicrophone(
            stream: SetupNegotiation.Stream.Audio,
            connectionId: String,
            format: AirPlayAudioRouting.Format,
            key: ByteArray,
            group: Resources,
        ) {
            val source = microphone ?: return
            if (stream.type != AirPlayAudioRouting.STREAM_TYPE_AUDIO || stream.microphonePort == 0 || format.channels != 1) return
            val frames = when (format.codec) {
                AirPlayAudioRouting.Codec.AAC_LC -> return
                AirPlayAudioRouting.Codec.AAC_ELD -> AacEld.frames(stream.framesPerPacket)
                AirPlayAudioRouting.Codec.OPUS -> Opus.frames(format.microphoneRate)
                AirPlayAudioRouting.Codec.LPCM -> stream.framesPerPacket.takeIf { it > 0 } ?: (format.sampleRate / 50)
            }
            // Retain counter continuity per connectionId under the same shared secret so re-SETUP never reuses a ChaCha20 nonce.
            val counter = micCounters.getOrPut(connectionId) { java.util.concurrent.atomic.AtomicLong(0L) }
            val packets = MicrophonePackets(key, stream.type, frames, counter)
            val socket = group.track(sockets.bindUdp())
            group.spawn("carplay-audio-mic") {
                // A microphone driver may not return while it waits: the stream's end stops the recording itself.
                val me = Thread.currentThread()
                group.track(java.io.Closeable { source.retire(me) })
                source.capture(format.microphoneRate, frames, format.codec) { encoded ->
                    val packet = packets.seal(encoded.body, encoded.sample)
                    socket.send(packet, packet.size, peer, stream.microphonePort)
                }
            }
        }

        /** The new group is current before the old one closes, so the old reader's end is not taken for the stream's end. */
        private fun replaceScreen(next: Resources?): Boolean {
            val (accepted, old) = synchronized(screenLock) {
                if (next != null && isClosed.get()) {
                    false to null
                } else {
                    val prev = screen
                    screen = next
                    screenStreaming = false
                    screenOpenAt = if (next != null) elapsed() else -1L
                    true to prev
                }
            }
            if (!accepted) {
                next?.close()
                return false
            }
            old?.close()
            return true
        }

        private fun teardown(request: Rtsp.Request): Rtsp.Response {
            val types: List<Long> = if (request.body.isEmpty()) {
                emptyList()
            } else {
                val body = decode(request.body) as? PlistValue.Dict ?: return Rtsp.Response(400)
                val streamsField = body["streams"]
                if (streamsField == null) {
                    emptyList()
                } else {
                    val items = streamsField.asItems ?: return Rtsp.Response(400)
                    val parsed = ArrayList<Long>(items.size)
                    for (item in items) {
                        val type = (item as? PlistValue.Dict)?.get("type")?.asLong ?: return Rtsp.Response(400)
                        parsed.add(type)
                    }
                    parsed
                }
            }
            if (types.isEmpty()) {
                // As the references do: every stream closes and the connection stays until the phone closes it.
                fullTeardownReceived = true
                requestedScreen = false
                replaceScreen(null)
                tunnel?.close()
                audioStreams.values.forEach { it.close() }
                audioStreams.clear()
                return Rtsp.Response()
            }
            for (type in types) {
                when (type) {
                    130L,
                    InfoPlist.STREAM_TYPE_MAIN_SCREEN,
                    AirPlayAudioRouting.STREAM_TYPE_AUDIO.toLong(),
                    AirPlayAudioRouting.STREAM_TYPE_ALT_AUDIO.toLong(),
                    AirPlayAudioRouting.STREAM_TYPE_MAIN_HIGH_AUDIO.toLong() -> Unit
                    else -> return Rtsp.Response(400)
                }
            }
            for (type in types) {
                when (type) {
                    130L -> tunnel?.close()
                    InfoPlist.STREAM_TYPE_MAIN_SCREEN -> {
                        requestedScreen = false
                        replaceScreen(null)
                    }
                    AirPlayAudioRouting.STREAM_TYPE_AUDIO.toLong() -> audioStreams.remove(AirPlayAudioRouting.STREAM_TYPE_AUDIO)?.close()
                    AirPlayAudioRouting.STREAM_TYPE_ALT_AUDIO.toLong() -> audioStreams.remove(AirPlayAudioRouting.STREAM_TYPE_ALT_AUDIO)?.close()
                    AirPlayAudioRouting.STREAM_TYPE_MAIN_HIGH_AUDIO.toLong() -> audioStreams.remove(AirPlayAudioRouting.STREAM_TYPE_MAIN_HIGH_AUDIO)?.close()
                }
            }
            return Rtsp.Response()
        }
    }

    companion object {
        const val PHONE_TEARDOWN_REASON = "the phone tore down the CarPlay session"

        private const val READ_BYTES = 16 * 1024
        private const val POLL_MS = 250
        private const val PRE_AUTH_DEADLINE_MS = 20_000L
        private const val PRE_SETUP_DEADLINE_MS = 30_000L
        private const val INCOMPLETE_SESSION_DEADLINE_MS = 30_000L
        private const val MAX_MIC_COUNTERS = 64

        /** Commands waiting for the event writer. A touch is about 100 bytes, so a full queue is under 13 KiB. */
        private const val EVENT_QUEUE = 128
    }
}
