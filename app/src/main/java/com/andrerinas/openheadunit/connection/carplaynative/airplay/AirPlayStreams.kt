package com.andrerinas.openheadunit.connection.carplaynative.airplay

import com.andrerinas.openheadunit.connection.carplaybox.BoxAudioSink
import com.andrerinas.openheadunit.connection.carplaybox.BoxVideoSink
import com.andrerinas.openheadunit.connection.carplaybox.CarPlayBoxAudioFormat
import com.andrerinas.openheadunit.connection.carplaynative.ksw.VoiceDecoder
import com.andrerinas.openheadunit.connection.carplaynative.net.AirPlaySocketFactory
import com.andrerinas.openheadunit.connection.carplaynative.net.AirPlayTcpListener
import com.andrerinas.openheadunit.connection.carplaynative.net.AirPlayTcpStream
import com.andrerinas.openheadunit.connection.carplaynative.net.AirPlayUdpEndpoint
import com.andrerinas.openheadunit.decoder.video.ParameterSetInspector
import com.andrerinas.openheadunit.utils.AppLog
import java.io.Closeable
import java.io.IOException
import java.net.InetAddress

/**
 * The sockets and threads of one AirPlay connection. [close] closes every socket, newest first, then ends and joins the threads.
 * A resource added after [close] is closed at once, so a thread that starts late leaves nothing open. A thread leaves
 * the list when it ends, and a [child] group when it closes, so a connection that lives long does not keep them all.
 */
internal class Resources(private val onClosed: (Resources) -> Unit = {}) : Closeable {
    private val closeables = ArrayList<Closeable>()
    private val threads = ArrayList<Thread>()
    private var closed = false
    private var finished = false
    /** Held by each [whileOpen]; taken by [close], so none runs after it and none is still under way when it is done. */
    private val use = java.util.concurrent.locks.ReentrantReadWriteLock()
    @Volatile private var shut = false

    /** Closed to new work: true from the first moment of [fence] or [close]. */
    val isShut: Boolean get() = shut

    /** Non-blocking retirement fence: prevents any new [whileOpen] admission immediately before asynchronous [close] joins (RC8-03). */
    fun fence() { shut = true }

    /** Fully retired: its own threads and every group of its own have ended. */
    val isRetired: Boolean get() = synchronized(this) { finished }

    /**
     * [action] only while this is open, null after. [close] waits for one under way, up to [SHUT_WAIT_MS]: what a stream
     * of a closed connection does never reaches the sink of the next session.
     */
    fun <T> whileOpen(action: () -> T): T? {
        if (shut || !use.readLock().tryLock()) return null
        try { return if (shut) null else action() } finally { use.readLock().unlock() }
    }

    fun <T : Closeable> track(resource: T): T {
        val late = synchronized(this) { if (closed) true else { closeables.add(resource); false } }
        if (late) runCatching { resource.close() }
        return resource
    }

    /** A group of its own, held here until it closes. */
    fun child(): Resources = track(Resources { done ->
        val last = synchronized(this) { closeables.remove(done); closed && threads.isEmpty() && closeables.isEmpty() }
        if (last) finish()
    })

    fun spawn(name: String, body: () -> Unit) {
        val thread = Thread({
            try { body() } finally {
                val last = synchronized(this) { threads.remove(Thread.currentThread()); closed && threads.isEmpty() && closeables.isEmpty() }
                if (last) finish()
            }
        }, name).apply { isDaemon = true }
        // Started under the lock: a close between the two would find a thread that is not running yet, and miss it.
        synchronized(this) { if (!closed) { threads.add(thread); thread.start() } }
    }

    /** Resources held, and threads that still run, also ones that did not end when this closed: for tests. */
    internal fun held(): Pair<Int, Int> = synchronized(this) { closeables.size to threads.size }

    override fun close() {
        shut = true
        val got = try { use.writeLock().tryLock(SHUT_WAIT_MS, java.util.concurrent.TimeUnit.MILLISECONDS) } catch (_: InterruptedException) { Thread.currentThread().interrupt(); false }
        if (got) use.writeLock().unlock()
        val (resources, running) = synchronized(this) {
            if (closed) return
            closed = true
            closeables.asReversed().toList() to threads.toList()
        }
        resources.forEach { runCatching { it.close() } }
        running.forEach { if (it !== Thread.currentThread()) it.interrupt() }
        running.forEach {
            if (it !== Thread.currentThread()) try { it.join(JOIN_MS) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
        }
        // A thread that ignored its interrupt stays here until it ends, and so does this group in its parent, so that
        // nobody takes it for gone while it may still use what it had. A group of its own that has not ended yet stays
        // too: this one is retired only once that one is.
        val done = synchronized(this) {
            closeables.retainAll { it is Resources && !it.isRetired }
            threads.retainAll { it.isAlive }
            threads.isEmpty() && closeables.isEmpty()
        }
        if (done) finish()
    }

    private fun finish() {
        if (synchronized(this) { finished.also { finished = true } }) return
        onClosed(this)
    }

    private companion object {
        const val JOIN_MS = 1500L
        /** A sink call takes milliseconds; one that hangs in the decoder holds the close only this long. */
        const val SHUT_WAIT_MS = 1000L
    }
}

/** Accepts until the connection comes from [expected]; any other host is closed unread. */
internal fun AirPlayTcpListener.acceptFrom(expected: InetAddress, onRejected: (InetAddress?) -> Unit): AirPlayTcpStream {
    while (true) {
        val socket = accept()
        if (PeerGate.accepts(expected, socket.peerAddress)) return socket
        onRejected(socket.peerAddress)
        runCatching { socket.close() }
    }
}

/**
 * The screen data stream: one TCP connection from the phone. Reads 16 KiB at a time; the reader holds at most one
 * message (8 MiB cap). A decode call blocks this thread, so the phone's TCP window is the bound on queued frames.
 * Follows xcertplay (https://github.com/shilapi/xcertplay) `airplay/ScreenStream.kt` and DiPlay (https://github.com/shihabal3amri/DiPlay) `airplay/ScreenStream.kt`.
 */
internal class ScreenReceiver(
    key: ByteArray,
    private val sockets: AirPlaySocketFactory,
    private val peer: InetAddress,
    private val resources: Resources,
    private val video: BoxVideoSink,
    private val events: Events,
    /** The connection's own group: once it closed, this stream reaches the decoder and the events no more. */
    private val connection: Resources = resources,
) {
    interface Events {
        fun onVideoSize(width: Int, height: Int)
        fun onFirstFrame()
        fun onScreenEnded(reason: String)
    }

    private val reader = ScreenPacketReader(key)
    private var lengthSize = 0
    private var lastSize: Pair<Int, Int>? = null
    private var firstFrame = false
    private var droppedLogged = false
    private var consecutiveAuthFailures = 0

    fun listen(): Int {
        val server = resources.track(sockets.bindTcp(port = 0, backlog = 1))
        resources.spawn("carplay-screen") { serve(server) }
        return server.localPort
    }

    private fun serve(server: AirPlayTcpListener) {
        runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DISPLAY) }
        var reason = "screen stream closed"
        try {
            val socket = resources.track(server.acceptFrom(peer) { AppLog.w("CarPlayNative: screen stream refused a host outside the session") })
            runCatching { server.close() }
            socket.configureLowLatency(SCREEN_RECEIVE_BUFFER_BYTES)
            val input = socket.inputStream
            val buffer = ByteArray(READ_BYTES)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                for (event in reader.push(buffer, count)) handle(event)
            }
        } catch (e: ScreenStreamException) {
            reason = "screen stream broken (${e.message})"
        } catch (e: IOException) {
            reason = "screen stream closed (${e.javaClass.simpleName})"
        } catch (e: RuntimeException) {
            reason = "screen stream failed (${e.javaClass.simpleName})"
        }
        events.onScreenEnded(reason)
    }

    private fun handle(event: ScreenPacketReader.Event) {
        when (event) {
            is ScreenPacketReader.Event.Config -> config(event)
            is ScreenPacketReader.Event.Frame -> {
                consecutiveAuthFailures = 0
                frame(event.payload)
            }
            is ScreenPacketReader.Event.AuthFailed -> {
                if (event.first) AppLog.w("CarPlayNative: a screen frame failed its tag; dropped")
                consecutiveAuthFailures++
                if (consecutiveAuthFailures >= MAX_CONSECUTIVE_AUTH_FAILURES) {
                    throw ScreenStreamException("screen stream auth desynchronized ($consecutiveAuthFailures consecutive failures)")
                }
            }
        }
    }

    private fun config(event: ScreenPacketReader.Event.Config) {
        if (event.codec != ScreenCodec.H264) {
            AppLog.w("CarPlayNative: the screen stream is ${event.codec}; only H.264 is served")
            return
        }
        val avcc = AnnexB.parseAvcc(event.record)
        if (avcc == null) {
            AppLog.w("CarPlayNative: the screen config is not a readable avcC")
            return
        }
        lengthSize = avcc.nalLengthSize
        val size = AnnexB.firstSpsSize(avcc.parameterSets)
        mine {
            video.decode(avcc.parameterSets, 0, avcc.parameterSets.size)
            // Looked at again after the decoder: one that held it until the stream was replaced tells nothing.
            if (size != null && size != lastSize && open()) {
                lastSize = size
                AppLog.i("CarPlayNative: video ${size.first}x${size.second}")
                events.onVideoSize(size.first, size.second)
            }
        }
    }

    private fun open(): Boolean = !resources.isShut && !connection.isShut

    /** [action] only while both this stream and its connection are open: a stream that was replaced or ended does nothing. */
    private fun mine(action: () -> Unit) {
        connection.whileOpen { resources.whileOpen { if (open()) action() } }
    }

    private fun frame(payload: ByteArray) {
        val annexB = if (lengthSize == 0) null else AnnexB.convert(payload, lengthSize)
        if (annexB == null) {
            if (!droppedLogged) { droppedLogged = true; AppLog.w("CarPlayNative: a screen frame was dropped (no config or bad NAL lengths)") }
            return
        }
        mine {
            video.decode(annexB, 0, annexB.size)
            if (!firstFrame && open()) { firstFrame = true; events.onFirstFrame() }
        }
    }

    private companion object {
        const val READ_BYTES = 64 * 1024
        const val SCREEN_RECEIVE_BUFFER_BYTES = 512 * 1024
        const val MAX_CONSECUTIVE_AUTH_FAILURES = 5
    }
}

/**
 * One audio stream: an RTP data socket and a control socket that is only drained. Supports LPCM, AAC-LC,
 * AAC-ELD and Opus, with 16 KiB datagram capacity and 512 KiB kernel receive buffer.
 * Follows xcertplay (https://github.com/shilapi/xcertplay) `airplay/AudioStream.kt`.
 */
internal class AudioReceiver(
    key: ByteArray,
    private val sockets: AirPlaySocketFactory,
    private val peer: InetAddress,
    private val streamType: Int,
    private val audioType: String,
    private val format: AirPlayAudioRouting.Format,
    private val channel: Int,
    private val formats: AudioChannelFormats,
    private val sink: BoxAudioSink,
    private val resources: Resources,
    /** The connection's own group: once it closed, this stream reaches the sink no more, also from a thread that lingers. */
    private val connection: Resources = resources,
    private val voiceDecoder: () -> VoiceDecoder,
    private val takePreopenedVoice: () -> VoiceDecoder? = { null },
    private val reserveMs: Long? = null,
    private val elapsed: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    private val opener = AudioPacketOpener(key)
    private val replay = AudioReplayFilter()
    private val rtp = AudioRtpTracker(format.sampleRate)
    private var foreignLogged = false
    private var faultLogged = false
    private var sinkLogged = false

    /** The data port and the control port. */
    fun listen(): Pair<Int, Int> {
        val data = resources.track(sockets.bindUdp(port = 0, receiveBufferBytes = RECEIVE_BUFFER_BYTES))
        val control = resources.track(sockets.bindUdp(port = 0, receiveBufferBytes = RECEIVE_BUFFER_BYTES))
        resources.spawn("carplay-audio") { receive(data) }
        resources.spawn("carplay-audio-control") { drain(control) }
        return data.localPort to control.localPort
    }

    private fun receive(socket: AirPlayUdpEndpoint) {
        runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO) }
        val voice = if (format.isVoice) {
            takePreopenedVoice() ?: if (resources.isShut || connection.isShut) return else try { voiceDecoder() } catch (e: Exception) {
                AppLog.w("CarPlayNative: no decoder for audio $streamType $audioType (${e.message}); its packets are dropped")
                return drain(socket)
            }
        } else null
        try { receive(socket, voice) } finally {
            rtp.summaryOrNull()?.let { AppLog.i("CarPlayNative: audio $streamType $audioType rtp end $it") }
            try {
                voice?.close()
            } catch (e: Exception) {
                AppLog.w("CarPlayNative: the decoder of audio $streamType $audioType did not close (${e.javaClass.simpleName})")
            } finally {
                // A call or directions that end while music goes on: the music gets the audio focus back.
                connection.whileOpen { formats.release(channel, this) { runCatching { sink.ended(channel) } } }
            }
        }
    }

    private fun receive(socket: AirPlayUdpEndpoint, voice: VoiceDecoder?) {
        val offered = format.sinkFormat
        val buffer = ByteArray(DATAGRAM_BYTES)
        while (true) {
            val packet = try { socket.receive(buffer) } catch (_: IOException) { return }
            if (!PeerGate.accepts(peer, packet.address)) {
                if (!foreignLogged) { foreignLogged = true; AppLog.w("CarPlayNative: audio datagram from a host outside the session dropped") }
                continue
            }
            val opened = opener.open(buffer, packet.length)
            when (opened) {
                // One packet that cannot be played must not end the app, and the call with it.
                is AudioPacketOpener.Result.Opened -> {
                    rtp.observe(opened.sequence, opened.sample, elapsed())?.let {
                        AppLog.i("CarPlayNative: audio $streamType $audioType rtp $it")
                    }
                    if (!replay.accept(opened.sequence)) continue
                    try { play(opened.payload, offered, voice) } catch (e: RuntimeException) {
                        if (!faultLogged) { faultLogged = true; AppLog.w("CarPlayNative: audio $streamType $audioType did not play (${e.javaClass.simpleName}: ${e.message})") }
                    }
                }
                is AudioPacketOpener.Result.AuthFailed -> if (opened.first) AppLog.w("CarPlayNative: an audio packet failed its tag; dropped")
                AudioPacketOpener.Result.TooShort -> Unit
            }
        }
    }

    private fun play(payload: ByteArray, offered: CarPlayBoxAudioFormat.Format, voice: VoiceDecoder?) {
        if (voice != null) {
            for (chunk in voice.decodeChunks(payload)) {
                writeChunk(
                    bytes = chunk.bytes,
                    sinkFormat = CarPlayBoxAudioFormat.Format(chunk.sampleRate, chunk.channels),
                    configuredReserve = null,
                    fromVoice = true,
                )
            }
            return
        }
        val bytes = if (format.codec == AirPlayAudioRouting.Codec.LPCM) {
            AudioPacketOpener.swapS16InPlace(payload)
        } else {
            payload
        }
        writeChunk(bytes = bytes, sinkFormat = offered, configuredReserve = reserveMs, fromVoice = false)
    }

    private fun writeChunk(
        bytes: ByteArray,
        sinkFormat: CarPlayBoxAudioFormat.Format,
        configuredReserve: Long?,
        fromVoice: Boolean,
    ) {
        // The mixer refuses half a sample.
        val size = if (sinkFormat.isAac) bytes.size else bytes.size - bytes.size % (2 * sinkFormat.channels)
        if (size == 0) return
        connection.whileOpen {
            // In one step on the channel with the look at this stream: one that was replaced or torn down, also one that
            // got here before its close and waited past it, neither configures nor writes.
            formats.play(
                channel, sinkFormat, this,
                live = { !resources.isShut && !connection.isShut },
                playerLive = { sink.live(channel) },
                reserveMs = configuredReserve,
                configure = {
                    val codecTag = if (sinkFormat.isAac) " AAC" else if (fromVoice) " from ${format.codec}" else ""
                    val reserveTag = configuredReserve?.let { " reserve=${it}ms" } ?: ""
                    AppLog.i("CarPlayNative: audio $streamType $audioType ${sinkFormat.sampleRate}Hz/${sinkFormat.channels}$codecTag$reserveTag")
                    sink.configure(channel, sinkFormat, configuredReserve)
                },
            ) {
                sink.write(channel, bytes, 0, size)
                if (!sinkLogged) {
                    sinkLogged = true
                    AppLog.i("CarPlayNative: first audio write type=$streamType codec=${format.codec}")
                }
            }
        }
    }

    private fun drain(socket: AirPlayUdpEndpoint) {
        val buffer = ByteArray(DATAGRAM_BYTES)
        while (true) try { socket.receive(buffer) } catch (_: IOException) { return }
    }

    internal companion object {
        /** Fits up to 4096 stereo S16 PCM frames (16,384 bytes) plus 36-byte RTP/tag/nonce framing without truncation. */
        const val DATAGRAM_BYTES = 16 * 1024 + 64
        const val MAX_PCM_PAYLOAD_BYTES = DATAGRAM_BYTES - 36
        const val RECEIVE_BUFFER_BYTES = 512 * 1024
    }
}

/**
 * Monotonic 16-bit RTP sequence filter: rejects exact duplicates and late/backwards packets (including 16-bit wraparound)
 * so retransmissions or reordered packets never play twice or backwards into a live audio stream.
 */
internal class AudioReplayFilter {
    private var initialized = false
    private var highestSeq = 0

    fun accept(sequence: Int): Boolean {
        val seq = sequence and 0xffff
        if (!initialized) {
            initialized = true
            highestSeq = seq
            return true
        }
        val forward = (seq - highestSeq) and 0xffff
        if (forward == 0 || forward >= 0x8000) return false
        highestSeq = seq
        return true
    }
}

/** Bounded periodic RTP sequence and timestamp diagnostics for one AirPlay audio stream. */
internal class AudioRtpTracker(
    private val sampleRate: Int,
    private val reportIntervalMs: Long = 30_000L,
) {
    private var totalPackets = 0L
    private var missingPackets = 0L
    private var dupOrOutOfOrder = 0L
    private var lastSeq = -1
    private var firstSample = 0L
    private var lastSample = 0L
    private var firstWallMs = -1L
    private var lastWallMs = -1L
    private var lastReportMs = -1L
    private var maxGapMs = 0L

    fun observe(sequence: Int, sample: Long, nowMs: Long): String? {
        val seq = sequence and 0xffff
        val advance = if (totalPackets == 0L) {
            firstSample = sample
            firstWallMs = nowMs
            lastReportMs = nowMs
            true
        } else {
            val gap = (nowMs - lastWallMs).coerceAtLeast(0L)
            if (gap > maxGapMs) maxGapMs = gap
            val delta = (seq - lastSeq) and 0xffff
            when {
                delta == 0 || delta >= 0x8000 -> { dupOrOutOfOrder++; false }
                delta > 1 -> { missingPackets += (delta - 1); true }
                else -> true
            }
        }
        totalPackets++
        if (advance) {
            lastSeq = seq
            lastSample = sample
        }
        lastWallMs = nowMs
        if (nowMs - lastReportMs >= reportIntervalMs) {
            lastReportMs = nowMs
            return summary()
        }
        return null
    }

    fun summaryOrNull(): String? = if (totalPackets > 0L) summary() else null

    private fun summary(): String {
        val rtpSamples = (lastSample - firstSample) and 0xffff_ffffL
        val rtpMs = if (sampleRate > 0) rtpSamples * 1000L / sampleRate else 0L
        val wallMs = if (firstWallMs >= 0L) (lastWallMs - firstWallMs).coerceAtLeast(0L) else 0L
        return "packets=$totalPackets missing=$missingPackets dupOrOos=$dupOrOutOfOrder maxGapMs=$maxGapMs rtpMs=$rtpMs wallMs=$wallMs"
    }
}

/**
 * The timing channel: answers the phone's PT 210 packets and asks for the clock once a second.
 * Only the phone's address is answered or believed. A reply from any other host changes nothing.
 * Follows xcertplay (https://github.com/shilapi/xcertplay) `airplay/NtpClock.kt` and DiPlay (https://github.com/shihabal3amri/DiPlay) `airplay/NtpClock.kt`.
 */
internal class TimingChannel(
    private val sockets: AirPlaySocketFactory,
    private val peer: InetAddress,
    private val peerPort: Int,
    private val resources: Resources,
    private val silence: PhoneSilence,
    private val elapsed: () -> Long,
    private val nanoClock: () -> Long,
    wallClock: () -> Long,
) {
    private val sync = NtpSync(nanoClock(), wallClock())
    fun listen(): Int {
        val socket = resources.track(sockets.bindUdp(port = 0))
        resources.spawn("carplay-timing-rx") { receive(socket) }
        if (peerPort > 0) resources.spawn("carplay-timing-tx") { send(socket) }
        return socket.localPort
    }

    private fun receive(socket: AirPlayUdpEndpoint) {
        val buffer = ByteArray(RECEIVE_BYTES)
        while (true) {
            val packet = try { socket.receive(buffer) } catch (_: IOException) { return }
            val fromPeer = PeerGate.accepts(peer, packet.address)
            if (!fromPeer) continue
            val bytes = buffer.copyOf(packet.length)
            when (NtpPacket.type(bytes)) {
                NtpPacket.PT_REQUEST -> {
                    silence.heard(elapsed())
                    val reply = synchronized(sync) { sync.answer(bytes, nanoClock()) } ?: continue
                    try { socket.send(reply, reply.size, packet.address, packet.port) } catch (_: IOException) { return }
                }
                NtpPacket.PT_RESPONSE -> {
                    silence.heard(elapsed())
                    synchronized(sync) { sync.onResponse(bytes, fromPeer, nanoClock()) }
                }
            }
        }
    }

    private fun send(socket: AirPlayUdpEndpoint) {
        try {
            while (true) {
                val request = synchronized(sync) { sync.nextRequest(nanoClock()) }
                try { socket.send(request, request.size, peer, peerPort) } catch (_: IOException) { return }
                Thread.sleep(REQUEST_INTERVAL_MS)
            }
        } catch (_: InterruptedException) {
            // close() interrupts the sender.
        }
    }

    private companion object {
        const val RECEIVE_BYTES = 2048
        const val REQUEST_INTERVAL_MS = 1000L
    }
}

/** The keep-alive port only listens: a datagram from the phone tells us it is there. */
internal class KeepAliveChannel(
    private val sockets: AirPlaySocketFactory,
    private val peer: InetAddress,
    private val resources: Resources,
    private val silence: PhoneSilence,
    private val elapsed: () -> Long,
) {
    fun listen(): Int {
        val socket = resources.track(sockets.bindUdp(port = 0))
        resources.spawn("carplay-keepalive") {
            val buffer = ByteArray(512)
            while (true) {
                val packet = try { socket.receive(buffer) } catch (_: IOException) { return@spawn }
                if (PeerGate.accepts(peer, packet.address)) silence.heard(elapsed())
            }
        }
        return socket.localPort
    }
}
