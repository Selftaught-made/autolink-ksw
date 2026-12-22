// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.connection.carplaynative.airplay

import com.andrerinas.openheadunit.aap.AapService
import com.andrerinas.openheadunit.connection.carplaynative.CarPlayNativeManager
import com.andrerinas.openheadunit.connection.carplaynative.airplay.AirPlayTouchReport.Contact
import com.andrerinas.openheadunit.connection.carplaynative.codec.BinaryPlist
import com.andrerinas.openheadunit.connection.carplaynative.codec.PlistValue
import com.andrerinas.openheadunit.connection.carplaynative.net.AirPlaySocketFactory
import com.andrerinas.openheadunit.connection.carplaynative.net.AirPlayTcpListener
import com.andrerinas.openheadunit.connection.carplaynative.net.AirPlayTcpStream
import com.andrerinas.openheadunit.connection.carplaynative.net.AirPlayUdpEndpoint
import com.andrerinas.openheadunit.connection.carplaynative.net.JvmAirPlaySocketFactory
import com.andrerinas.openheadunit.connection.carplaynative.wireless.CarPlayWirelessManager
import com.andrerinas.openheadunit.executive.DisconnectReason
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Verifies H-07 / R4-09 / R4-14 disconnect classification for phone-initiated CarPlay
 * full-session RTSP TEARDOWN vs. stream-only TEARDOWN, abrupt transport drops, I/O failures,
 * event write failures, silence timeouts, and explicit local stop/shutdown precedence —
 * driven through the real [AirPlayServer] RTSP handler and terminal paths.
 */
class AirPlayTeardownClassificationTest {

    private val loopback: InetAddress = InetAddress.getLoopbackAddress()
    private val toClose = ArrayList<AutoCloseable>()

    @After
    fun tearDown() {
        toClose.asReversed().forEach { runCatching { it.close() } }
        toClose.clear()
    }

    private class RecordingListener : AirPlayServer.Listener {
        val connections = CopyOnWriteArrayList<Int>()
        val ended = CopyOnWriteArrayList<String>()
        val beforeSetup = CopyOnWriteArrayList<String>()

        override fun onControlConnection(peer: String) = Unit
        override fun onControlConnection(peer: String, connection: Int) {
            connections.add(connection)
        }
        override fun onVideoSize(width: Int, height: Int) = Unit
        override fun onStreaming() = Unit
        override fun onEnded(reason: String) {
            ended.add(reason)
        }
        override fun onEndedBeforeSetup(reason: String) {
            beforeSetup.add(reason)
        }
    }

    private class FaultStream(
        private val delegate: AirPlayTcpStream,
        private val swallowTimeouts: Boolean,
    ) : AirPlayTcpStream {
        val readFault = AtomicReference<IOException?>(null)
        val readEof = AtomicBoolean(false)
        val writeFault = AtomicReference<IOException?>(null)

        init {
            if (swallowTimeouts) {
                runCatching { delegate.setSoTimeout(50) }
            }
        }

        override val peerAddress: InetAddress get() = delegate.peerAddress

        override val inputStream: InputStream = object : InputStream() {
            private val raw = delegate.inputStream

            override fun read(): Int {
                val one = ByteArray(1)
                val n = read(one, 0, 1)
                return if (n < 0) -1 else one[0].toInt() and 0xff
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                while (true) {
                    readFault.get()?.let { throw it }
                    if (readEof.get()) return -1
                    try {
                        val n = raw.read(b, off, len)
                        readFault.get()?.let { throw it }
                        if (readEof.get()) return -1
                        return n
                    } catch (e: SocketTimeoutException) {
                        readFault.get()?.let { throw it }
                        if (readEof.get()) return -1
                        if (!swallowTimeouts) throw e
                    }
                }
            }
        }

        override val outputStream: OutputStream = object : OutputStream() {
            private val raw = delegate.outputStream

            override fun write(b: Int) {
                writeFault.get()?.let { throw it }
                raw.write(b)
            }

            override fun write(b: ByteArray, off: Int, len: Int) {
                writeFault.get()?.let { throw it }
                raw.write(b, off, len)
            }

            override fun flush() {
                writeFault.get()?.let { throw it }
                raw.flush()
            }
        }

        override fun setSoTimeout(timeoutMs: Int) {
            if (!swallowTimeouts) delegate.setSoTimeout(timeoutMs)
        }

        override fun setTcpNoDelay(on: Boolean) = delegate.setTcpNoDelay(on)

        override fun configureLowLatency(receiveBufferBytes: Int) = delegate.configureLowLatency(receiveBufferBytes)

        override fun close() = delegate.close()
    }

    private class FaultInjectingSocketFactory(
        override val localAddress: InetAddress,
    ) : AirPlaySocketFactory {
        private val jvm = JvmAirPlaySocketFactory(localAddress)
        private val bindIndex = AtomicInteger(0)
        val controlStream = AtomicReference<FaultStream?>(null)
        val eventStream = AtomicReference<FaultStream?>(null)

        override fun bindTcp(port: Int, backlog: Int): AirPlayTcpListener {
            val idx = bindIndex.getAndIncrement()
            // Always bind ephemeral port 0 so parallel test JVMs never collide on port 7000.
            val delegate = jvm.bindTcp(0, backlog)
            if (idx > 1) return delegate
            val isEvent = idx == 1
            return object : AirPlayTcpListener {
                override val localPort: Int get() = delegate.localPort
                override fun accept(): AirPlayTcpStream {
                    val wrapped = FaultStream(delegate.accept(), swallowTimeouts = isEvent)
                    if (isEvent) eventStream.set(wrapped) else controlStream.set(wrapped)
                    return wrapped
                }
                override fun close() = delegate.close()
            }
        }

        override fun bindUdp(port: Int, receiveBufferBytes: Int): AirPlayUdpEndpoint =
            jvm.bindUdp(port, receiveBufferBytes)

        override fun close() = jvm.close()
    }

    private class Harness(
        val server: AirPlayServer,
        val phone: FakeAirPlayPhone,
        val sockets: FaultInjectingSocketFactory,
        val listener: RecordingListener,
        val clock: AtomicLong,
        val connectionId: Int,
    )

    private fun testInfo() = InfoPlist.Config(
        deviceName = "OHU",
        deviceId = "02:00:00:00:00:02",
        btMac = "02:00:00:00:00:02",
        sourceVersion = "1.0",
        model = "OHU",
        manufacturer = "OHU",
        hevc = false,
        main = InfoPlist.Display(1280, 720, viewArea = InfoPlist.Insets()),
        entertainmentSampleRate = 48_000,
        disableAudioOutput = false,
        oemLabel = "OHU",
        rightHandDrive = false,
        appearanceSetting = 1,
        offerMainHighMedia = false,
        offerOpus = false,
        wirelessMediaAudio = false,
        kswMainMedia = false,
    )

    private fun startActiveSession(): Harness {
        val clock = AtomicLong(0L)
        val identity = AirPlayIdentity.generate()
        val sockets = FaultInjectingSocketFactory(loopback)
        val listener = RecordingListener()
        val server = AirPlayServer(
            bindAddress = loopback,
            info = testInfo(),
            identity = identity,
            pairings = PairingStore(),
            signer = StubSigner(),
            video = RecordingVideoSink(),
            audio = RecordingAudioSink(),
            listener = listener,
            elapsed = { clock.get() },
            acceptsPeer = { true },
            sockets = sockets,
        ).also { toClose.add(it) }
        val port = server.start()
        val phone = FakeAirPlayPhone(loopback, port).also { toClose.add(it) }
        phone.pair(identity)
        assertEquals(200, phone.authSetup().status)
        val timing = DatagramSocket(0, loopback).also { toClose.add(it) }
        val ports = phone.setupSession(timing)
        phone.connectEvents(ports.event)
        assertTrue("event stream should connect", awaitTrue { sockets.eventStream.get() != null })
        val streams = phone.setupStreams(
            phone.stream(110, 5),
            phone.stream(100, 6, "media", 0x8000),
        )
        assertEquals(2, streams.size)
        assertTrue("control connection should be reported", awaitTrue { listener.connections.isNotEmpty() })
        assertNotNull("control stream must be captured", sockets.controlStream.get())
        // Wait until serveEvents finishes marking eventReady = true so sendTouch can queue writes immediately.
        assertTrue("event channel must become ready", awaitTrue {
            val probeReady = server.sendTouch(emptyList(), 320, 240)
            probeReady
        })
        // Drain the readiness touch event so the event channel stays clean for the test trigger.
        phone.answerEvent(phone.nextEvent())
        return Harness(server, phone, sockets, listener, clock, listener.connections.single())
    }

    private fun sendFullTeardown(phone: FakeAirPlayPhone) {
        assertEquals(200, phone.request("TEARDOWN", "/s", ByteArray(0)).status)
    }

    private fun sendStreamOnlyTeardown(phone: FakeAirPlayPhone, streamType: Long) {
        val body = BinaryPlist.encode(
            PlistValue.dict("streams" to PlistValue.Items(listOf(phone.stream(streamType, null)))),
        )
        assertEquals(200, phone.request("TEARDOWN", "/s", body, RtspRoutes.CONTENT_PLIST).status)
    }

    private fun awaitEndedReason(listener: RecordingListener): String {
        assertTrue("AirPlayServer must emit onEnded", awaitTrue(timeoutMs = 5_000L) { listener.ended.isNotEmpty() })
        return listener.ended.single()
    }

    private enum class SpontaneousExit {
        CONTROL_EOF,
        CONTROL_RESET,
        EVENT_EOF,
        EVENT_RESET,
        EVENT_WRITE_FAILURE,
        SILENCE_TIMEOUT,
    }

    private fun triggerSpontaneousExit(h: Harness, exit: SpontaneousExit) {
        when (exit) {
            SpontaneousExit.CONTROL_EOF -> h.phone.close()
            SpontaneousExit.CONTROL_RESET -> h.sockets.controlStream.get()!!.readFault.set(SocketException("Connection reset"))
            SpontaneousExit.EVENT_EOF -> h.sockets.eventStream.get()!!.readEof.set(true)
            SpontaneousExit.EVENT_RESET -> h.sockets.eventStream.get()!!.readFault.set(SocketException("Connection reset"))
            SpontaneousExit.EVENT_WRITE_FAILURE -> {
                h.sockets.eventStream.get()!!.writeFault.set(SocketException("Broken pipe"))
                assertTrue(
                    "touch command should enqueue for event writer",
                    h.server.sendTouch(listOf(Contact(0, 160.0, 120.0, true)), 320, 240),
                )
            }
            SpontaneousExit.SILENCE_TIMEOUT -> h.clock.set(PhoneSilence.SILENT_MS + 1_000L)
        }
    }

    // -------------------------------------------------------------------------
    // Classifier mapping unit tests
    // -------------------------------------------------------------------------

    @Test
    fun `full phone teardown maps to REMOTE_END_UNCLASSIFIED`() {
        assertEquals(
            DisconnectReason.REMOTE_END_UNCLASSIFIED,
            AapService.classifyCarPlayDisconnectReason(
                reason = AirPlayServer.PHONE_TEARDOWN_REASON,
                stoppedByUser = false,
            ),
        )
    }

    @Test
    fun `stoppedByUser still takes precedence over phone teardown`() {
        assertEquals(
            DisconnectReason.USER_DISCONNECT,
            AapService.classifyCarPlayDisconnectReason(
                reason = AirPlayServer.PHONE_TEARDOWN_REASON,
                stoppedByUser = true,
            ),
        )
    }

    @Test
    fun `abrupt EOF, IOException, and silence timeout remain TRANSIENT_TRANSPORT_LOSS`() {
        val transientReasons = listOf(
            "the phone closed the control connection",
            "the event channel closed",
            "control connection failed (IOException: Connection reset)",
            "the event channel failed (IOException)",
            "the event write failed (SocketException)",
            "the phone has been silent for 10 s",
        )
        for (reason in transientReasons) {
            assertEquals(
                "Expected TRANSIENT_TRANSPORT_LOSS for '$reason'",
                DisconnectReason.TRANSIENT_TRANSPORT_LOSS,
                AapService.classifyCarPlayDisconnectReason(
                    reason = reason,
                    stoppedByUser = false,
                ),
            )
        }
    }

    @Test
    fun `explicit exit, internal executive stop, and manager shutdown classifications remain intact`() {
        assertEquals(
            DisconnectReason.USER_DISCONNECT,
            AapService.classifyCarPlayDisconnectReason(
                reason = CarPlayNativeManager.USER_EXIT,
                stoppedByUser = false,
            ),
        )
        assertEquals(
            DisconnectReason.SUPERSEDED,
            AapService.classifyCarPlayDisconnectReason(
                reason = CarPlayWirelessManager.EXECUTIVE_INTERNAL_STOP,
                stoppedByUser = false,
            ),
        )
        assertEquals(
            DisconnectReason.POWER_OR_SETTINGS_RESTART,
            AapService.classifyCarPlayDisconnectReason(
                reason = "wireless manager stopped",
                stoppedByUser = false,
            ),
        )
    }

    // -------------------------------------------------------------------------
    // R4-09 / R4-14: Real AirPlayServer RTSP handler & terminal path tests
    // -------------------------------------------------------------------------

    @Test
    fun `R4-09 full TEARDOWN emits PHONE_TEARDOWN_REASON across all spontaneous exits`() {
        for (exit in SpontaneousExit.values()) {
            val h = startActiveSession()
            sendFullTeardown(h.phone)
            assertTrue("full TEARDOWN keeps control open until exit ($exit)", h.listener.ended.isEmpty())

            triggerSpontaneousExit(h, exit)
            val reason = awaitEndedReason(h.listener)
            assertEquals(
                "Full TEARDOWN followed by $exit must emit PHONE_TEARDOWN_REASON",
                AirPlayServer.PHONE_TEARDOWN_REASON,
                reason,
            )
            assertEquals(
                "Full TEARDOWN followed by $exit must classify as REMOTE_END_UNCLASSIFIED (manual hold)",
                DisconnectReason.REMOTE_END_UNCLASSIFIED,
                AapService.classifyCarPlayDisconnectReason(reason, stoppedByUser = false),
            )
            tearDown()
        }
    }

    @Test
    fun `R4-09 transport loss without full TEARDOWN stays TRANSIENT_TRANSPORT_LOSS across all spontaneous exits`() {
        for (exit in SpontaneousExit.values()) {
            val h = startActiveSession()
            triggerSpontaneousExit(h, exit)
            val reason = awaitEndedReason(h.listener)
            assertNotEquals(
                "Spontaneous $exit without TEARDOWN must NOT emit PHONE_TEARDOWN_REASON",
                AirPlayServer.PHONE_TEARDOWN_REASON,
                reason,
            )
            assertEquals(
                "Spontaneous $exit without TEARDOWN must classify as TRANSIENT_TRANSPORT_LOSS (road recovery)",
                DisconnectReason.TRANSIENT_TRANSPORT_LOSS,
                AapService.classifyCarPlayDisconnectReason(reason, stoppedByUser = false),
            )
            tearDown()
        }
    }

    @Test
    fun `R4-09 stream-only TEARDOWN followed by transport loss stays TRANSIENT_TRANSPORT_LOSS`() {
        val exits = listOf(
            SpontaneousExit.CONTROL_EOF,
            SpontaneousExit.CONTROL_RESET,
            SpontaneousExit.EVENT_RESET,
            SpontaneousExit.EVENT_WRITE_FAILURE,
            SpontaneousExit.SILENCE_TIMEOUT,
        )
        for (exit in exits) {
            val h = startActiveSession()
            sendStreamOnlyTeardown(h.phone, 100L)
            sendStreamOnlyTeardown(h.phone, 110L)
            assertTrue("stream-only TEARDOWN keeps session alive ($exit)", h.listener.ended.isEmpty())

            triggerSpontaneousExit(h, exit)
            val reason = awaitEndedReason(h.listener)
            assertNotEquals(
                "Stream-only TEARDOWN followed by $exit must NOT emit PHONE_TEARDOWN_REASON",
                AirPlayServer.PHONE_TEARDOWN_REASON,
                reason,
            )
            assertEquals(
                "Stream-only TEARDOWN followed by $exit must classify as TRANSIENT_TRANSPORT_LOSS",
                DisconnectReason.TRANSIENT_TRANSPORT_LOSS,
                AapService.classifyCarPlayDisconnectReason(reason, stoppedByUser = false),
            )
            tearDown()
        }
    }

    @Test
    fun `R4-09 full TEARDOWN is cleared only by subsequent successful stream SETUP`() {
        // 1) Refused/unsupported stream SETUP after full TEARDOWN must NOT clear fullTeardownReceived.
        val refused = startActiveSession()
        sendFullTeardown(refused.phone)
        assertTrue(refused.phone.setupStreams(refused.phone.stream(111, 9)).isEmpty())
        triggerSpontaneousExit(refused, SpontaneousExit.CONTROL_RESET)
        val refusedReason = awaitEndedReason(refused.listener)
        assertEquals(AirPlayServer.PHONE_TEARDOWN_REASON, refusedReason)
        assertEquals(
            DisconnectReason.REMOTE_END_UNCLASSIFIED,
            AapService.classifyCarPlayDisconnectReason(refusedReason, stoppedByUser = false),
        )
        tearDown()

        // 2) Successful stream SETUP after full TEARDOWN clears fullTeardownReceived so a later drop recovers.
        val recovered = startActiveSession()
        sendFullTeardown(recovered.phone)
        assertEquals(1, recovered.phone.setupStreams(recovered.phone.stream(110, 7)).size)
        triggerSpontaneousExit(recovered, SpontaneousExit.CONTROL_RESET)
        val recoveredReason = awaitEndedReason(recovered.listener)
        assertNotEquals(AirPlayServer.PHONE_TEARDOWN_REASON, recoveredReason)
        assertEquals(
            DisconnectReason.TRANSIENT_TRANSPORT_LOSS,
            AapService.classifyCarPlayDisconnectReason(recoveredReason, stoppedByUser = false),
        )
    }

    @Test
    fun `R4-09 explicit local stop and server close take precedence over prior full TEARDOWN`() {
        // Case 1: explicit local disconnect(connection, USER_EXIT) after full TEARDOWN suppresses spontaneous onEnded.
        val localStop = startActiveSession()
        sendFullTeardown(localStop.phone)
        localStop.server.disconnect(localStop.connectionId, CarPlayNativeManager.USER_EXIT)
        // Follow with socket faults/closes to prove no delayed spontaneous PHONE_TEARDOWN_REASON fires.
        localStop.sockets.controlStream.get()!!.readFault.set(SocketException("Connection reset"))
        localStop.sockets.eventStream.get()!!.readFault.set(SocketException("Connection reset"))
        localStop.phone.close()
        Thread.sleep(300L)
        assertTrue("local disconnect must stay quiet and never emit PHONE_TEARDOWN_REASON", localStop.listener.ended.isEmpty())
        assertEquals(
            DisconnectReason.USER_DISCONNECT,
            AapService.classifyCarPlayDisconnectReason(CarPlayNativeManager.USER_EXIT, stoppedByUser = true),
        )
        tearDown()

        // Case 2: server.close() after full TEARDOWN stays quiet and never emits PHONE_TEARDOWN_REASON.
        val serverClose = startActiveSession()
        sendFullTeardown(serverClose.phone)
        serverClose.server.close()
        serverClose.sockets.controlStream.get()!!.readFault.set(SocketException("Connection reset"))
        serverClose.phone.close()
        Thread.sleep(300L)
        assertTrue("server close must stay quiet and never emit PHONE_TEARDOWN_REASON", serverClose.listener.ended.isEmpty())
        assertEquals(
            DisconnectReason.POWER_OR_SETTINGS_RESTART,
            AapService.classifyCarPlayDisconnectReason("wireless manager stopped", stoppedByUser = false),
        )
    }
}
