package com.andrerinas.openheadunit.connection.carplaynative.airplay

import com.andrerinas.openheadunit.aap.protocol.Channel
import com.andrerinas.openheadunit.connection.carplaynative.CarPlayNativeInfo
import com.andrerinas.openheadunit.connection.carplaynative.ksw.Encoded
import com.andrerinas.openheadunit.connection.carplaybox.CarPlayBoxAudioFormat
import com.andrerinas.openheadunit.connection.carplaynative.airplay.AirPlayTouchReport.Contact
import com.andrerinas.openheadunit.connection.carplaynative.codec.BinaryPlist
import com.andrerinas.openheadunit.connection.carplaynative.codec.PlistValue
import com.andrerinas.openheadunit.connection.carplaynative.net.AirPlaySocketFactory
import com.andrerinas.openheadunit.connection.carplaynative.net.JvmAirPlaySocketFactory
import com.andrerinas.openheadunit.connection.carplaynative.iap2.Iap2Link
import com.andrerinas.openheadunit.connection.carplaynative.iap2.Iap2Messages as M
import com.andrerinas.openheadunit.connection.carplaynative.iap2.Iap2Csm
import java.net.DatagramSocket
import java.net.SocketException
import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** The server on the loopback address with a phone that speaks the wire layout. Cases follow LIVI `stack/tests.rs`. */
class AirPlayServerTest {

    private class Events : AirPlayServer.Listener {
        val peers = CopyOnWriteArrayList<String>()
        val sizes = CopyOnWriteArrayList<Pair<Int, Int>>()
        val releases = java.util.concurrent.atomic.AtomicInteger()
        override fun onBootstrapComplete(connection: Int) { releases.incrementAndGet() }
        val streaming = java.util.concurrent.atomic.AtomicInteger()
        val ended = CopyOnWriteArrayList<String>()
        val beforeSetup = CopyOnWriteArrayList<String>()
        override fun onControlConnection(peer: String) { peers.add(peer) }
        override fun onVideoSize(width: Int, height: Int) { sizes.add(width to height) }
        override fun onStreaming() { streaming.incrementAndGet() }
        override fun onEnded(reason: String) { ended.add(reason) }
        override fun onEndedBeforeSetup(reason: String) { beforeSetup.add(reason) }
    }

    private val loopback: InetAddress = InetAddress.getLoopbackAddress()
    private val clock = AtomicLong(0)
    private val identity = AirPlayIdentity.generate()
    private val video = RecordingVideoSink()
    private val audio = RecordingAudioSink()
    private val events = Events()
    private val log = LogCapture()
    private val toClose = ArrayList<AutoCloseable>()
    private lateinit var server: AirPlayServer
    private var port = 0

    private fun info(width: Long = 1280, height: Long = 720, module: Boolean = false, offerOpus: Boolean = false) = InfoPlist.Config(
        deviceName = "OHU", deviceId = "02:00:00:00:00:02", btMac = "02:00:00:00:00:02", sourceVersion = "1.0",
        model = "OHU", manufacturer = "OHU", hevc = false,
        main = InfoPlist.Display(width, height, viewArea = InfoPlist.Insets()),
        entertainmentSampleRate = 48000, disableAudioOutput = false, oemLabel = "OHU", rightHandDrive = false,
        appearanceSetting = 1, offerMainHighMedia = module, offerOpus = offerOpus,
        wirelessMediaAudio = module, kswMainMedia = module,
    )

    private var pcmSupported = true

    @Test fun moduleAdvertisesControlEvenWithNoOffer() {
        server = newServer(info(module = true))
        val p = session(offerTunnel = false).phone
        assertEquals(1, p.negotiated.count { it == "iAPChannel" })
        assertEquals(130L, p.setupStreams(tunnel()).single()["type"]!!.asLong)
    }

    @Test fun nonModuleDoesNotAdvertiseIapChannel() {
        val p = session(offerTunnel = false).phone
        assertFalse("iAPChannel" in p.negotiated)
        assertTrue(p.setupStreams(tunnel()).isEmpty())
    }

    @Test fun moduleInfoUsesLiviProfileWhenPcmSupportedAndNonModuleStaysUntouched() {
        val plain = session().phone.info()
        assertEquals("1.0", plain["sourceVersion"]?.asText)
        assertEquals(InfoPlist.FEATURES, plain["features"]?.asLong)

        server = newServer(info(module = true, offerOpus = true))
        val modInfo = session().phone.info()
        assertEquals("950.7.1", modInfo["sourceVersion"]?.asText)
        assertEquals(InfoPlist.FEATURES, modInfo["features"]?.asLong)
        assertEquals(true, modInfo["keepAliveLowPower"]?.asBool)
        assertEquals(null, modInfo["protocolVersion"])
        assertEquals(null, modInfo["limitedUI"])
    }

    private fun newServer(config: InfoPlist.Config = info(), acceptsPeer: (InetAddress) -> Boolean = { true }): AirPlayServer {
        val made = AirPlayServer(
            loopback, config, identity, PairingStore(), StubSigner(), video, audio, events, { clock.get() }, acceptsPeer,
            supportsPcm = { pcmSupported },
            tunnelIdentity = com.andrerinas.openheadunit.connection.carplaynative.iap2.Iap2Frame(0x1D01, byteArrayOf()),
        )
        toClose.add(made)
        port = made.start()
        return made
    }

    private fun phone(): FakeAirPlayPhone = FakeAirPlayPhone(loopback, port).also { toClose.add(it) }

    // Threads alive before this test began, so a slow thread of another test is not counted here.
    private lateinit var baseline: Set<Thread>

    @Before fun setUp() {
        baseline = Thread.getAllStackTraces().keys.toSet()
        server = newServer()
    }

    @After fun tearDown() {
        toClose.asReversed().forEach { runCatching { it.close() } }
        log.close()
    }

    private fun threadsAlive() = Thread.getAllStackTraces().keys.filter {
        it.isAlive && it !in baseline && listOf("carplay-airplay", "carplay-screen", "carplay-audio", "carplay-timing", "carplay-keepalive", "carplay-event").any { p -> it.name.startsWith(p) }
    }

    /** A paired phone with a session, an open event channel and a timing socket. */
    private class Session(val phone: FakeAirPlayPhone, val ports: FakeAirPlayPhone.Ports, val timing: DatagramSocket)

    private fun session(offerTunnel: Boolean = true): Session {
        val p = phone()
        p.pair(identity)
        assertEquals(200, p.authSetup().status)
        val timing = DatagramSocket(0, loopback).also { toClose.add(it) }
        val ports = p.setupSession(timing, offerTunnel = offerTunnel)
        p.connectEvents(ports.event)
        assertTrue(awaitTrue { log.count("event channel open") == 1 })
        return Session(p, ports, timing)
    }

    @Test fun infoIsOpenAndTheRestNeedsPairVerify() {
        val p = phone()
        val info = p.info()
        assertNotNull(info["displays"])
        assertEquals(470, p.request("SETUP", "/s", ByteArray(0)).status)
        assertEquals(470, p.request("RECORD", "/s").status)
        assertEquals(470, p.request("POST", "/command", ByteArray(0)).status)
        assertEquals(200, p.request("OPTIONS", "*").status)
    }

    @Test fun pairingAuthSetupAndSetupRunOverTheWire() {
        val s = session()
        assertEquals(1, log.count("pair-verify done"))
        assertEquals(1, log.count("auth-setup done"))
        assertEquals(1, events.peers.size)
        assertTrue(s.ports.keepAlive != null && s.ports.keepAlive!! > 0)
        assertTrue(s.ports.timing > 0 && s.ports.event > 0)
        assertTrue(awaitTrue { threadsAlive().isNotEmpty() })
    }

    @Test fun aSessionSetupWithoutKeepAliveGetsNoKeepAlivePort() {
        val p = phone()
        p.pair(identity)
        assertEquals(null, p.setupSession(null, keepAlive = false).keepAlive)
    }

    @Test fun aSecondSessionSetupIsRefused() {
        val s = session()
        assertEquals(400, s.phone.request("SETUP", "/s", BinaryPlist.encode(PlistValue.dict("name" to PlistValue.Text("x"))), RtspRoutes.CONTENT_PLIST).status)
    }

    @Test fun screenConfigAndFramesReachTheVideoSinkAsAnnexBWithParameterSetsFirst() {
        val s = session()
        val answer = s.phone.setupStreams(s.phone.stream(110, 42))
        assertEquals(110L, answer.single()["type"]!!.asLong)
        val screen = s.phone.connectScreen(answer.single()["dataPort"]!!.asLong!!.toInt())
        val sps = H264Fixtures.sps(320, 240)
        s.phone.sendScreenConfig(screen, H264Fixtures.avcc(sps))
        s.phone.sendScreenFrame(screen, 42, byteArrayOf(0, 0, 0, 3, 0x65, 1, 2))
        s.phone.sendScreenFrame(screen, 42, byteArrayOf(0, 0, 0, 2, 0x41, 9, 0, 0, 0, 1, 0x06))
        assertTrue(awaitTrue { video.decoded.size == 3 })
        val start = byteArrayOf(0, 0, 0, 1)
        assertArrayEquals(start + sps + start + H264Fixtures.pps, video.decoded[0])
        assertArrayEquals(start + byteArrayOf(0x65, 1, 2), video.decoded[1])
        assertArrayEquals(start + byteArrayOf(0x41, 9) + start + byteArrayOf(0x06), video.decoded[2])
        assertEquals(listOf(320 to 240), events.sizes)
        assertEquals(1, events.streaming.get())
        assertEquals(1, log.count("video 320x240"))
    }

    @Test fun aFrameWithABadTagIsDroppedAndLoggedOncePerSession() {
        val s = session()
        val answer = s.phone.setupStreams(s.phone.stream(110, 7))
        val screen = s.phone.connectScreen(answer.single()["dataPort"]!!.asLong!!.toInt())
        s.phone.sendScreenConfig(screen, H264Fixtures.avcc(H264Fixtures.sps(320, 240)))
        s.phone.sendScreenFrame(screen, 7, byteArrayOf(0, 0, 0, 2, 0x65, 1), tamper = true)
        s.phone.sendScreenFrame(screen, 7, byteArrayOf(0, 0, 0, 2, 0x65, 1), tamper = true)
        s.phone.sendScreenFrame(screen, 7, byteArrayOf(0, 0, 0, 2, 0x41, 2))
        assertTrue(awaitTrue { video.decoded.size == 2 })
        assertEquals(1, log.count("failed its tag"))
        assertEquals(1, events.streaming.get())
    }

    @Test fun aScreenStreamWithoutAConnectionIdIsRefused() {
        val s = session()
        assertTrue(s.phone.setupStreams(s.phone.stream(110, null)).isEmpty())
        assertEquals(1, log.count("no streamConnectionID; refused"))
    }

    @Test fun anUnservedStreamTypeStaysOutOfTheAnswer() {
        val s = session()
        val answer = s.phone.setupStreams(s.phone.stream(130, 1), s.phone.stream(111, 2))
        assertTrue(answer.isEmpty())
    }

    private fun tunnel(seed: Long = -1, uuid: String = "E9459FD0-BCAD-4C45-820F-1E72447EF2F2") =
        PlistValue.dict("type" to PlistValue.Integer(130), "seed" to PlistValue.Integer(seed),
            "clientTypeUUID" to PlistValue.Text(uuid))

    @Test fun encryptedTunnelEstablishesRemoteBeforeReleasingBootstrap() = verifyTunnel(true)

    @Test fun compatibilityCanEstablishRemoteAndNowPlayingWithoutOffer() = verifyTunnel(false)

    private fun verifyTunnel(explicit: Boolean) {
        server = newServer(info(module = true))
        val p = session(offerTunnel = explicit).phone
        val videoReply = p.setupStreams(p.stream(110, 7)).single()
        val screen = p.connectScreen(videoReply["dataPort"]!!.asLong!!.toInt())
        p.sendScreenConfig(screen, H264Fixtures.avcc(H264Fixtures.sps(320, 240)))
        p.sendScreenFrame(screen, 7, byteArrayOf(0, 0, 0, 2, 0x65, 1))
        assertTrue(awaitTrue { events.streaming.get() == 1 })
        val modes = PlistValue.dict(
            "resources" to PlistValue.Items(listOf(PlistValue.dict(
                "resourceID" to PlistValue.Integer(1), "entity" to PlistValue.Integer(1)))),
            "appStates" to PlistValue.Items(listOf(PlistValue.dict(
                "appStateID" to PlistValue.Integer(2), "entity" to PlistValue.Integer(0)))),
        )
        for (type in listOf("modesChanged", "disableBluetooth")) {
            val body = BinaryPlist.encode(PlistValue.dict("type" to PlistValue.Text(type), "params" to modes))
            assertEquals(200, p.request("POST", "/command", body).status)
        }
        assertEquals(0, events.releases.get())
        val answer = p.setupStreams(tunnel()).single()
        assertTrue(p.setupStreams(tunnel(2)).isEmpty())
        val socket = p.connectScreen(answer["dataPort"]!!.asLong!!.toInt())
        val cipher = ControlCipher(ByteArray(32), StreamKeys.dataStream(p.shared!!, "18446744073709551615"))
        val peer = Iap2Link()
        val framer = Iap2Csm.Framer()
        val received = mutableListOf<Int>()
        fun transmit() {
            val data = peer.takeOutput()
            if (data.isEmpty()) return
            val size = data.size + 32
            val packet = java.nio.ByteBuffer.allocate(size).putInt(0, size).putInt(16, 0x636f6d6d)
            packet.position(32)
            packet.put(data)
            socket.getOutputStream().write(cipher.encrypt(packet.array()))
        }
        fun receive() {
            val event = p.nextEvent()
            assertEquals("iAPSendMessage", p.eventType(event))
            val params = (BinaryPlist.decode(event.body) as PlistValue.Dict)["params"] as PlistValue.Dict
            peer.feed(params["data"]!!.asBytes!!, 0)
            p.answerEvent(event)
            while (true) {
                val msg = peer.pollEvent() ?: break
                if (msg is Iap2Link.Event.Control) received.addAll(framer.offer(msg.bytes).map { it.messageId })
            }
        }
        peer.start(true, 0)
        transmit()
        receive()
        transmit()
        receive()
        assertEquals(Iap2Link.State.Normal, peer.state)
        fun request(id: Int) {
            peer.send(10, Iap2Csm.build(id) {
                if (id == M.REQUEST_CHALLENGE) bytes(0, ByteArray(32))
            }.encode(), 0)
            transmit()
        }
        request(M.START_IDENTIFICATION)
        while (M.IDENTIFICATION_INFORMATION !in received) receive()
        request(M.IDENTIFICATION_ACCEPTED)
        request(M.REQUEST_CERTIFICATE)
        request(M.REQUEST_CHALLENGE)
        while (M.RESPONSE !in received) receive()
        assertTrue(M.CERTIFICATE in received)
        assertEquals(0, events.releases.get())
        request(M.AUTHENTICATION_SUCCEEDED)
        while (M.START_HID !in received) receive()
        peer.advanceTime(500)
        transmit()
        assertTrue(awaitTrue { events.releases.get() == 1 })
        assertEquals(1, log.count("CarPlayNative: iAP tunnel media remote ready"))
        while (M.START_NOW_PLAYING !in received) receive()
        assertEquals(1, received.count { it == M.START_NOW_PLAYING })
        request(M.NOW_PLAYING_UPDATE)
        assertTrue(awaitTrue { log.count("CarPlayNative: iAP tunnel now playing received") == 1 })
        socket.close()
        assertTrue(awaitTrue { log.count("CarPlayNative: iAP tunnel ended") == 1 })
        val music = p.setupStreams(p.stream(102, 20, "media", 0x80_0000)).single()
        p.sendAudio(music["dataPort"]!!.asLong!!.toInt(), 20, byteArrayOf(2, 7, 1))
        assertTrue(awaitTrue { audio.written.size == 1 })
    }

    @Test fun tunnelFailureIsLocalAndAllowsFreshSetup() {
        server = newServer(info(module = true))
        val p = session().phone
        val first = p.setupStreams(tunnel()).single()
        val socket = p.connectScreen(first["dataPort"]!!.asLong!!.toInt())
        val outbound = p.nextEvent()
        assertEquals("iAPSendMessage", p.eventType(outbound))
        p.answerEvent(outbound)
        socket.getOutputStream().write(ByteArray(18))
        assertTrue(awaitTrue { log.count("CarPlayNative: iAP tunnel ended") == 1 })
        assertEquals(0, events.releases.get())
        assertEquals(0, log.count("CarPlayNative: iAP tunnel media remote ready"))
        assertTrue(p.setupStreams(tunnel(123)).isNotEmpty())
        val body = BinaryPlist.encode(PlistValue.dict("streams" to PlistValue.Items(listOf(tunnel(123)))))
        assertEquals(200, p.request("TEARDOWN", "/s", body).status)
        assertTrue(awaitTrue { log.count("CarPlayNative: iAP tunnel ended") == 2 })
        assertTrue(p.setupStreams(p.stream(100, 11, "media", 0x8000)).isNotEmpty())
    }

    @Test fun moduleNegotiatesOnlyExplicitIapOffer() {
        server = newServer(info(module = true))
        val p = session().phone
        assertTrue("iAPChannel" in p.negotiated)
        assertTrue(p.setupStreams(tunnel(uuid = "unknown")).isEmpty())
        assertTrue(p.setupStreams(PlistValue.Dict(tunnel().entries.filterNot { it.first == "seed" })).isEmpty())
        val reply = p.setupStreams(tunnel()).single()
        assertEquals(130L, reply["type"]!!.asLong)
        assertEquals(1L, reply["streamID"]!!.asLong)
        assertTrue(reply["dataPort"]!!.asLong!! > 0)
    }

    @Test fun ordinarySessionDeclinesEvenValidTunnel() {
        val p = session().phone
        assertFalse("iAPChannel" in p.negotiated)
        assertTrue(p.setupStreams(tunnel()).isEmpty())
    }

    @Test fun unansweredCompatibilityFallsBackWithoutAnotherPhoneCommand() {
        server = newServer(info(module = true))
        val p = session(offerTunnel = false).phone
        val port = p.setupStreams(p.stream(110, 7)).single()["dataPort"]!!.asLong!!.toInt()
        val screen = p.connectScreen(port)
        p.sendScreenConfig(screen, H264Fixtures.avcc(H264Fixtures.sps(320, 240)))
        p.sendScreenFrame(screen, 7, byteArrayOf(0, 0, 0, 2, 0x65, 1))
        assertTrue(awaitTrue { events.streaming.get() == 1 })
        val modes = PlistValue.dict(
            "resources" to PlistValue.Items(listOf(PlistValue.dict(
                "resourceID" to PlistValue.Integer(1), "entity" to PlistValue.Integer(1)))),
            "appStates" to PlistValue.Items(listOf(PlistValue.dict(
                "appStateID" to PlistValue.Integer(2), "entity" to PlistValue.Integer(0)))),
        )
        for (type in listOf("modesChanged", "disableBluetooth")) {
            val body = BinaryPlist.encode(PlistValue.dict("type" to PlistValue.Text(type), "params" to modes))
            assertEquals(200, p.request("POST", "/command", body).status)
        }
        assertEquals(0, events.releases.get())
        clock.set(5000)
        p.info()
        clock.set(11000)
        assertTrue(awaitTrue { events.releases.get() == 1 })
        assertEquals(1, log.count("CarPlayNative: optional iAP tunnel wait expired"))
        assertTrue(p.setupStreams(tunnel()).isNotEmpty())
    }

    @Test fun compatibilityTimeoutStillWaitsForIdleAndPreservesPcm() {
        server = newServer(info(module = true))
        val p = session(offerTunnel = false).phone
        assertTrue("iAPChannel" in p.negotiated)
        fun command(type: String, call: Long) {
            fun entry(key: String, id: Long, entity: Long) =
                PlistValue.dict(key to PlistValue.Integer(id), "entity" to PlistValue.Integer(entity))
            val params = PlistValue.dict(
                "resources" to PlistValue.Items(listOf(entry("resourceID", 1, 1), entry("resourceID", 2, 2))),
                "appStates" to PlistValue.Items(listOf(entry("appStateID", 2, call))),
                "deviceID" to PlistValue.Text("private-value"),
            )
            val body = BinaryPlist.encode(PlistValue.dict("type" to PlistValue.Text(type), "params" to params))
            assertEquals(200, p.request("POST", "/command", body).status)
        }
        command("disableBluetooth", 0)
        command("modesChanged", 0)
        assertEquals(0, events.releases.get())
        command("modesChanged", 1)
        val port = p.setupStreams(p.stream(110, 7)).single()["dataPort"]!!.asLong!!.toInt()
        val screen = p.connectScreen(port)
        p.sendScreenConfig(screen, H264Fixtures.avcc(H264Fixtures.sps(320, 240)))
        p.sendScreenFrame(screen, 7, byteArrayOf(0, 0, 0, 2, 0x65, 1))
        assertTrue(awaitTrue { events.streaming.get() == 1 })
        command("disableBluetooth", 0)
        clock.set(5000)
        command("modesChanged", 1)
        clock.set(11000)
        assertTrue(awaitTrue { log.count("CarPlayNative: optional iAP tunnel wait expired") == 1 })
        assertEquals(0, events.releases.get())
        command("modesChanged", 0)
        command("disable-bluetooth", 0)
        assertTrue(awaitTrue { events.releases.get() == 1 })
        assertEquals(0, log.count("private-value"))
        assertTrue(log.count("CarPlayNative: modes screen=PHONE audio=UNIT") > 0)
        val media = p.setupStreams(p.stream(100, 11, "media", 0x8000)).single()
        p.sendAudio(media["dataPort"]!!.asLong!!.toInt(), 11, byteArrayOf(1, 2, 3, 4))
        assertTrue(awaitTrue { audio.written.size == 1 })
        assertEquals(Channel.ID_AUD, audio.written.single().first)
        assertEquals(listOf<Byte>(2, 1, 4, 3), audio.written.single().second.toList())
    }

    @Test fun mediaDiagnosticsSeparateRequestsFromWritesAndNeverLogUnknownPurposeText() {
        val s = session()
        val answer = s.phone.setupStreams(s.phone.stream(100, 17, "untrusted-purpose", 0x80_0000))
        assertEquals(1, log.count("CarPlayNative: SETUP audio type=100 purpose=other codec=AAC_LC accepted=true"))
        assertEquals(0, log.count("CarPlayNative: first audio write"))
        val port = answer.single()["dataPort"]!!.asLong!!.toInt()
        repeat(2) { i -> s.phone.sendAudio(port, 17, byteArrayOf(2, 7, 1), sequence = i) }
        assertTrue(awaitTrue { audio.written.size == 2 })
        assertEquals(1, log.count("CarPlayNative: first audio write type=100 codec=AAC_LC"))
        assertEquals(0, log.count("untrusted-purpose"))
    }

    @Test fun mainStreamStereoAacReachesMediaWithoutPcmSwapping() {
        val s = session()
        val answer = s.phone.setupStreams(s.phone.stream(100, 17, "media", 0x80_0000))
        val payload = byteArrayOf(0x21, 0, 3, 0x40, 0x68)
        s.phone.sendAudio(answer.single()["dataPort"]!!.asLong!!.toInt(), 17, payload)
        assertTrue(awaitTrue { audio.written.size == 1 })
        assertEquals(Channel.ID_AUD, audio.written.single().first)
        assertArrayEquals(payload, audio.written.single().second)
        assertEquals(CarPlayBoxAudioFormat.Format(48_000, 2, isAac = true), audio.configured.single().second)
    }

    @Test fun aacAudioOnStream102IsPassedThroughUnswappedOnTheMediaChannel() {
        val s = session()
        val answer = s.phone.setupStreams(s.phone.stream(102, 13, "media", 0x40_0000))
        assertEquals(1, answer.size)
        val payload = byteArrayOf(0x21, 0x00, 0x03, 0x40, 0x68, 0x1c)
        s.phone.sendAudio(answer.single()["dataPort"]!!.asLong!!.toInt(), 13, payload)
        assertTrue(awaitTrue { audio.written.size == 1 })
        assertEquals(Channel.ID_AUD, audio.written.single().first)
        assertArrayEquals(payload, audio.written.single().second)
        assertEquals(CarPlayBoxAudioFormat.Format(44_100, 2, isAac = true), audio.configured.single().second)
    }

    @Test fun pcmAudioIsSwappedToLittleEndianOnTheMediaChannelWhateverItsAudioType() {
        val s = session()
        val answer = s.phone.setupStreams(
            s.phone.stream(100, 11, "alert", 0x8000), s.phone.stream(101, 12, "media", 0x8000),
        )
        assertEquals(2, answer.size)
        s.phone.sendAudio(answer[0]["dataPort"]!!.asLong!!.toInt(), 11, byteArrayOf(1, 2, 3, 4))
        s.phone.sendAudio(answer[1]["dataPort"]!!.asLong!!.toInt(), 12, byteArrayOf(5, 6, 7, 8), sequence = 1)
        assertTrue(awaitTrue { audio.written.size == 2 })
        val byChannel = audio.written.associate { it.first to it.second.toList() }
        assertEquals(listOf<Byte>(2, 1, 4, 3), byChannel[Channel.ID_AUD])
        assertEquals(listOf<Byte>(6, 5, 8, 7), byChannel[Channel.ID_AU1])
        assertEquals(setOf(Channel.ID_AUD, Channel.ID_AU1), audio.configured.map { it.first }.toSet())
        assertEquals(CarPlayBoxAudioFormat.Format(48_000, 2), audio.configured.first().second)
        assertEquals(1, log.count("audio 100 alert 48000Hz/2"))
    }

    @Test fun aStreamWhoseFormatThePlayerCannotPlayIsRefusedAtSetup() {
        val s = session()
        val answer = s.phone.setupStreams(s.phone.stream(100, 21, "telephony", 0x1000_0000L))
        assertTrue(answer.isEmpty())
        assertTrue(audio.written.isEmpty())
        assertTrue(audio.configured.isEmpty())
        assertEquals(1, log.count("stream refused"))
    }

    private class FakeVoice(override val sampleRate: Int = 24_000, private val out: (ByteArray) -> ByteArray) : com.andrerinas.openheadunit.connection.carplaynative.ksw.VoiceDecoder {
        override val channels = 1
        override fun decode(packet: ByteArray) = out(packet)
        override fun close() = Unit
    }

    @Test fun aWirelessCallIsDecodedBesideTheMusicAndOurMicrophoneGoesBackSealed() {
        server.close()
        val asked = CopyOnWriteArrayList<List<Any>>()
        val phoneMic = DatagramSocket(0, loopback).also { toClose.add(it); it.soTimeout = 5000 }
        val decoded = byteArrayOf(1, 2, 3, 4)
        server = AirPlayServer(
            loopback, info(), identity, PairingStore(), StubSigner(), video, audio, events, { clock.get() }, { true },
            // The encoder dropped one block between the two: the time says so, the sequence does not.
            microphone = { rate, frames, codec, send -> asked += listOf(rate, frames, codec); send(Encoded(byteArrayOf(5, 6), 0)); send(Encoded(byteArrayOf(7), 2L * frames)) },
            // An odd last byte, as one from a packet cut short, must not reach the mixer.
            voiceDecoder = { format, frames -> asked += listOf(format.sampleRate, format.channels, frames); FakeVoice { if (it.size == 1) error("broken") else decoded + 9 } },
        ).also { toClose.add(it); port = it.start() }
        val s = session()
        val call = PlistValue.Dict(s.phone.stream(100, 77, "telephony", 1L shl 27).entries + ("dataPort" to PlistValue.Integer(phoneMic.localPort.toLong())))
        val entry = s.phone.setupStreams(call).single()
        val packets = (0..1).map { java.net.DatagramPacket(ByteArray(200), 200).also(phoneMic::receive) }
        val opener = AudioPacketOpener(StreamKeys.microphone(s.phone.shared!!, "77"))
        val opened = packets.map { opener.open(it.data, it.length) as AudioPacketOpener.Result.Opened }
        assertEquals(listOf(listOf<Byte>(5, 6), listOf<Byte>(7)), opened.map { it.payload.toList() })
        assertEquals(listOf(0 to 0L, 1 to 960L), opened.map { it.sequence to it.sample })
        val data = entry["dataPort"]!!.asLong!!.toInt()
        s.phone.sendAudio(data, 77, byteArrayOf(1), 1)
        s.phone.sendAudio(data, 77, byteArrayOf(1, 1), 2)
        assertTrue(awaitTrue { audio.written.size == 1 })
        assertEquals(Channel.ID_AU2, audio.written.single().first)
        assertArrayEquals(decoded, audio.written.single().second)
        assertEquals(CarPlayBoxAudioFormat.Format(24_000, 1), audio.configured.single().second)
        assertEquals(1, log.count("did not play"))
        assertEquals(setOf(listOf<Any>(24_000, 480, AirPlayAudioRouting.Codec.AAC_ELD), listOf<Any>(24_000, 1, 480)), asked.toSet())
    }

    @Test fun anOpusCallPlaysAt48KHzAndOurMicrophoneCountsAtTheRateThePhoneChose() {
        server.close()
        val asked = CopyOnWriteArrayList<List<Any>>()
        val phoneMic = DatagramSocket(0, loopback).also { toClose.add(it); it.soTimeout = 5000 }
        server = AirPlayServer(
            loopback, info(), identity, PairingStore(), StubSigner(), video, audio, events, { clock.get() }, { true },
            microphone = { rate, frames, codec, send -> asked += listOf(rate, frames, codec); send(Encoded(byteArrayOf(5), 0)); send(Encoded(byteArrayOf(7), frames.toLong())) },
            voiceDecoder = { format, _ -> asked += listOf(format.sampleRate, format.codec); FakeVoice(48_000) { it + it } },
        ).also { toClose.add(it); port = it.start() }
        val s = session()
        val call = PlistValue.Dict(s.phone.stream(100, 78, "telephony", 1L shl 29).entries + ("dataPort" to PlistValue.Integer(phoneMic.localPort.toLong())))
        val entry = s.phone.setupStreams(call).single()
        val packets = (0..1).map { java.net.DatagramPacket(ByteArray(200), 200).also(phoneMic::receive) }
        val opener = AudioPacketOpener(StreamKeys.microphone(s.phone.shared!!, "78"))
        assertEquals(listOf(0L, 480L), packets.map { (opener.open(it.data, it.length) as AudioPacketOpener.Result.Opened).sample })
        s.phone.sendAudio(entry["dataPort"]!!.asLong!!.toInt(), 78, byteArrayOf(1, 2), 1)
        assertTrue(awaitTrue { audio.written.size == 1 })
        assertEquals(Channel.ID_AU2, audio.written.single().first)
        assertArrayEquals(byteArrayOf(1, 2, 1, 2), audio.written.single().second)
        assertEquals(CarPlayBoxAudioFormat.Format(48_000, 1), audio.configured.single().second)
        assertEquals(1, log.count("audio 100 telephony 48000Hz/1 from OPUS"))
        assertEquals(setOf(listOf<Any>(24_000, 480, AirPlayAudioRouting.Codec.OPUS), listOf<Any>(48_000, AirPlayAudioRouting.Codec.OPUS)), asked.toSet())
    }

    @Test fun aMicrophoneThatNeverReturnsIsStoppedWhenItsStreamEnds() {
        server.close()
        val recording = java.util.concurrent.CountDownLatch(1)
        val retired = java.util.concurrent.CountDownLatch(1)
        val stuck = object : com.andrerinas.openheadunit.connection.carplaynative.ksw.CarPlayMicrophone {
            override fun capture(sampleRate: Int, frames: Int, codec: AirPlayAudioRouting.Codec, send: (Encoded) -> Unit) {
                recording.countDown()
                // Like a driver that waits: deaf to interrupts, it ends only when it is stopped.
                while (true) try { if (retired.await(10, java.util.concurrent.TimeUnit.SECONDS)) return } catch (_: InterruptedException) {}
            }
            override fun retire(thread: Thread) = retired.countDown()
        }
        val phoneMic = DatagramSocket(0, loopback).also { toClose.add(it) }
        server = AirPlayServer(
            loopback, info(), identity, PairingStore(), StubSigner(), video, audio, events, { clock.get() }, { true },
            microphone = stuck, voiceDecoder = { _, _ -> FakeVoice { it } },
        ).also { toClose.add(it); port = it.start() }
        val s = session()
        val call = PlistValue.Dict(s.phone.stream(100, 79, "telephony", 1L shl 27).entries + ("dataPort" to PlistValue.Integer(phoneMic.localPort.toLong())))
        s.phone.setupStreams(call)
        assertTrue(recording.await(5, java.util.concurrent.TimeUnit.SECONDS))
        server.close()
        assertTrue("the recording was stopped from outside", retired.await(5, java.util.concurrent.TimeUnit.SECONDS))
    }

    @Test fun aTouchWritesOneHidReportAtTheDeclaredDisplayAndTheAnswerIsLogged() {
        val s = session()
        assertTrue(server.sendTouch(listOf(Contact(0, 160.0, 120.0, true)), 320, 240))
        val message = s.phone.nextEvent()
        assertEquals("hidSendReport", s.phone.eventType(message))
        val dict = BinaryPlist.decode(message.body) as PlistValue.Dict
        assertEquals("2a2a2a2a", dict["uuid"]!!.asText)
        assertArrayEquals(byteArrayOf(0, 1, 0x80.toByte(), 0x02, 0x68, 0x01, 1, 0, 0, 0, 0, 0), dict["hidReport"]!!.asBytes)
        s.phone.answerEvent(message)
        assertTrue(awaitTrue { log.count("command hidSendReport answered (#1)") == 1 })
    }

    @Test fun aTouchOutsideThePictureIsClampedToTheDeclaredDisplay() {
        val s = session()
        server.sendTouch(listOf(Contact(0, 400.0, 300.0, true)), 320, 240)
        val dict = BinaryPlist.decode(s.phone.nextEvent().body) as PlistValue.Dict
        assertArrayEquals(byteArrayOf(0, 1, 0x00, 0x05, 0xd0.toByte(), 0x02), dict["hidReport"]!!.asBytes!!.copyOf(6))
    }

    @Test fun aTouchBeforeTheEventChannelIsOpenIsDroppedAndLoggedOnce() {
        val p = phone()
        p.pair(identity)
        assertFalse(server.sendTouch(listOf(Contact(0, 1.0, 1.0, true)), 320, 240))
        assertFalse(server.sendTouch(listOf(Contact(0, 1.0, 1.0, true)), 320, 240))
        assertEquals(1, log.count("touch dropped"))
    }

    @Test fun twoKeyframeRequestsInOneSecondWriteOneAndADroppedOneDoesNotMoveTheWindow() {
        val s = session()
        clock.set(100)
        server.requestKeyframe("new surface")
        clock.set(600)
        server.requestKeyframe("decoder error: x")
        clock.set(1_100)
        server.requestKeyframe("keyframe starved")
        server.sendTouch(listOf(Contact(0, 1.0, 1.0, false)), 320, 240)
        val types = (1..3).map { s.phone.eventType(s.phone.nextEvent()) }
        assertEquals(listOf("forceKeyFrame", "forceKeyFrame", "hidSendReport"), types)
        assertEquals(1, log.count("keyframe requested (new surface)"))
        assertEquals(0, log.count("keyframe requested (decoder error: x)"))
        assertEquals(1, log.count("keyframe requested (keyframe starved)"))
    }

    @Test fun theKeyframeCommandHasNoUuidSoTheMainScreenRestarts() {
        val s = session()
        server.requestKeyframe("frame dropped")
        val dict = BinaryPlist.decode(s.phone.nextEvent().body) as PlistValue.Dict
        assertEquals("forceKeyFrame", dict["type"]!!.asText)
        assertEquals(PlistValue.Dict(emptyList()), dict["params"])
    }

    @Test fun aKeyframeRequestBeforeTheEventChannelIsOpenWritesNothingAndKeepsTheWindowFree() {
        val p = phone()
        p.pair(identity)
        server.requestKeyframe("new surface")
        assertEquals(0, log.count("keyframe requested"))
        val timing = DatagramSocket(0, loopback).also { toClose.add(it) }
        val ports = p.setupSession(timing)
        p.connectEvents(ports.event)
        assertTrue(awaitTrue { log.count("event channel open") == 1 })
        server.requestKeyframe("new surface")
        assertEquals("forceKeyFrame", p.eventType(p.nextEvent()))
    }

    @Test fun aPhoneThatFallsSilentEndsTheSessionOnce() {
        val s = session()
        s.phone.setupStreams(s.phone.stream(110, 5))
        clock.set(5_000)
        Thread.sleep(400)
        assertTrue(events.ended.isEmpty())
        clock.set(11_000)
        assertTrue(awaitTrue { events.ended.size == 1 })
        assertTrue(events.ended.single().contains("silent"))
        Thread.sleep(500)
        assertEquals(1, events.ended.size)
    }

    @Test fun aPhoneThatKeepsTalkingIsNotSilent() {
        val s = session()
        s.phone.setupStreams(s.phone.stream(110, 5))
        clock.set(9_000)
        s.phone.request("POST", "/feedback")
        clock.set(18_000)
        Thread.sleep(500)
        assertTrue(events.ended.isEmpty())
        clock.set(19_500)
        assertTrue(awaitTrue { events.ended.size == 1 })
    }

    @Test fun aTeardownClosesOneStreamOrAllAndKeepsTheControlConnection() {
        val s = session()
        val answer = s.phone.setupStreams(s.phone.stream(110, 5), s.phone.stream(100, 6, "media", 0x8000))
        val screenPort = answer[0]["dataPort"]!!.asLong!!.toInt()
        val one = BinaryPlist.encode(PlistValue.dict("streams" to PlistValue.Items(listOf(s.phone.stream(100, null)))))
        assertEquals(200, s.phone.request("TEARDOWN", "/s", one, RtspRoutes.CONTENT_PLIST).status)
        assertEquals(200, s.phone.request("POST", "/feedback").status)
        assertEquals(200, s.phone.request("TEARDOWN", "/s", ByteArray(0)).status)
        assertTrue(awaitTrue { !canConnect(screenPort) })
        assertEquals(200, s.phone.request("POST", "/feedback").status)
        assertTrue(events.ended.isEmpty())
    }

    private fun canConnect(port: Int) = try { java.net.Socket(loopback, port).use { true } } catch (_: java.io.IOException) { false }

    @Test fun theScreenStreamClosingAfterSetupEndsTheSessionEachTimeOnOneServer() {
        for (count in 1..2) {
            val s = session()
            val answer = s.phone.setupStreams(s.phone.stream(110, 5))
            s.phone.connectScreen(answer.single()["dataPort"]!!.asLong!!.toInt()).close()
            assertTrue("session $count ended", awaitTrue { events.ended.size == count })
        }
    }

    @Test fun aControlConnectionThatEndsBeforeSetupIsReportedOnceAndEndsNothing() {
        val p = phone()
        p.info()
        p.close()
        assertTrue(awaitTrue { events.beforeSetup.size == 1 })
        Thread.sleep(200)
        assertEquals(1, events.beforeSetup.size)
        assertTrue(events.ended.isEmpty())
        val again = phone()
        assertNotNull(again.info()["name"])
    }

    @Test fun aSocketFaultInSetupNamesTheMessageTheRequestAndTheCall() {
        val jvm = JvmAirPlaySocketFactory(loopback)
        val failingUdp = object : AirPlaySocketFactory by jvm {
            override fun bindUdp(port: Int, receiveBufferBytes: Int) = throw SocketException("bind failed: EINVAL (Invalid argument)")
        }
        val faulty = AirPlayServer(
            loopback, info(), identity, PairingStore(), StubSigner(), video, audio, events, { clock.get() }, { true }, sockets = failingUdp,
        ).also { toClose.add(it) }
        val p = FakeAirPlayPhone(loopback, faulty.start()).also { toClose.add(it) }
        p.pair(identity)
        runCatching { p.setupSession(null) }
        assertTrue(awaitTrue { events.beforeSetup.size == 1 })
        val reason = events.beforeSetup.single()
        assertTrue(reason, reason.contains("SocketException: bind failed: EINVAL (Invalid argument), during SETUP"))
        assertTrue(reason, reason.contains(".bindUdp"))
        assertTrue(reason, reason.contains("from AirPlayServerTest"))
    }

    @Test fun aNewControlConnectionReplacesTheOldOneWithoutEndingTheSession() {
        val first = phone()
        first.pair(identity)
        val second = phone()
        assertNotNull(second.info()["name"])
        assertTrue(first.isClosedByServer())
        assertTrue(events.ended.isEmpty())
        assertTrue("a replaced connection is not reported", events.beforeSetup.isEmpty())
        assertEquals(2, events.peers.size)
    }

    @Test fun closeEndsTheSessionQuietlyAndLeavesNoThreadOrSocket() {
        val s = session()
        val answer = s.phone.setupStreams(s.phone.stream(110, 5), s.phone.stream(100, 6, "media", 0x8000))
        s.phone.connectScreen(answer[0]["dataPort"]!!.asLong!!.toInt())
        assertTrue(threadsAlive().isNotEmpty())
        server.close()
        assertTrue(awaitTrue { threadsAlive().isEmpty() })
        assertTrue(events.ended.isEmpty())
        assertTrue(s.phone.isClosedByServer())
        server.close()
        assertTrue(events.ended.isEmpty())
    }

    @Test fun aHostThatIsNotOnTheNcmLinkIsClosedUnread() {
        val strict = newServer(acceptsPeer = { PeerGate.isNcmPeer(it, loopback) })
        val before = events.peers.size
        val p = FakeAirPlayPhone(loopback, port).also { toClose.add(it) }
        assertTrue(runCatching { p.info() }.isFailure)
        assertEquals(before, events.peers.size)
        strict.close()
    }

    @Test fun aServerCannotStartTwice() {
        assertTrue(runCatching { server.start() }.isFailure)
    }
}
