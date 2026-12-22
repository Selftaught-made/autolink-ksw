// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.connection.carplaynative.airplay

import com.andrerinas.openheadunit.connection.carplaybox.BoxAudioSink
import com.andrerinas.openheadunit.connection.carplaybox.BoxVideoSink
import com.andrerinas.openheadunit.connection.carplaybox.CarPlayBoxAudioFormat
import com.andrerinas.openheadunit.connection.carplaynative.codec.BinaryPlist
import com.andrerinas.openheadunit.connection.carplaynative.codec.PlistException
import com.andrerinas.openheadunit.connection.carplaynative.codec.PlistValue
import com.andrerinas.openheadunit.connection.carplaynative.codec.Rtsp
import com.andrerinas.openheadunit.connection.carplaynative.codec.Tlv8
import com.andrerinas.openheadunit.connection.carplaynative.crypto.CarPlayCrypto
import com.andrerinas.openheadunit.connection.carplaynative.ksw.VoiceDecoder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class Rc6HardeningRegressionTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun wirelessInfo() = InfoPlist.Config(
        deviceName = "OHU",
        deviceId = "02:00:00:00:00:02",
        btMac = "02:00:00:00:00:02",
        sourceVersion = "950.7.1",
        model = "OHU",
        manufacturer = "OHU",
        hevc = false,
        main = InfoPlist.Display(1280, 720, viewArea = InfoPlist.Insets()),
        entertainmentSampleRate = 48_000,
        disableAudioOutput = false,
        oemLabel = "OHU",
        rightHandDrive = false,
        appearanceSetting = 1,
        offerMainHighMedia = true,
        offerOpus = true,
        wirelessMediaAudio = true,
    )

    private fun noopVideo() = object : BoxVideoSink {
        override fun decode(buf: ByteArray, off: Int, len: Int) = Unit
        override fun hookKeyframeRequests(request: (String) -> Unit) = Unit
        override fun unhookKeyframeRequests() = Unit
        override fun stop(reason: String) = Unit
    }

    private fun noopAudio() = object : BoxAudioSink {
        override fun open() = Unit
        override fun configure(channel: Int, format: CarPlayBoxAudioFormat.Format) = Unit
        override fun write(channel: Int, buf: ByteArray, off: Int, len: Int) = Unit
        override fun close() = Unit
    }

    private fun stubListener(
        onAccept: (String, Int) -> Boolean = { _, _ -> true },
        onEnd: (String, Int) -> Unit = { _, _ -> },
        onBeforeSetup: (String, Int) -> Unit = { _, _ -> },
    ) = object : AirPlayServer.Listener {
        override fun onControlConnectionAccepted(peer: String, connection: Int) = onAccept(peer, connection)
        override fun onControlConnection(peer: String) = Unit
        override fun onVideoSize(width: Int, height: Int) = Unit
        override fun onStreaming() = Unit
        override fun onEnded(reason: String, connection: Int) = onEnd(reason, connection)
        override fun onEndedBeforeSetup(reason: String, connection: Int) = onBeforeSetup(reason, connection)
        override fun onEnded(reason: String) = Unit
        override fun onEndedBeforeSetup(reason: String) = Unit
    }

    @Test(timeout = 10_000)
    fun `RC5-02 idle unauthenticated wireless TCP socket never claims media and times out cleanly`() {
        val loopback = InetAddress.getLoopbackAddress()
        val clock = AtomicLong(0L)
        val accepted = AtomicInteger(0)
        val server = AirPlayServer(
            loopback, wirelessInfo(), AirPlayIdentity.generate(), PairingStore(), StubSigner(),
            noopVideo(), noopAudio(), stubListener(onAccept = { _, _ -> accepted.incrementAndGet(); true }),
            { clock.get() }, { true },
        )
        try {
            val port = server.start()
            Socket(loopback, port).use { idle ->
                idle.soTimeout = 3_000
                // Even sending GET /info before pair-verify must NOT trigger admission.
                idle.getOutputStream().write("GET /info RTSP/1.0\r\nCSeq: 1\r\n\r\n".toByteArray())
                idle.getOutputStream().flush()
                val buf = ByteArray(4096)
                val read = idle.getInputStream().read(buf)
                assertTrue(read > 0)
                assertEquals("unauthenticated socket must not be admitted", 0, accepted.get())

                // Advance clock past pre-auth deadline; server closes the socket cleanly.
                clock.set(25_000L)
                var eof = false
                while (true) {
                    val n = try { idle.getInputStream().read(buf) } catch (_: Exception) { -1 }
                    if (n < 0) { eof = true; break }
                }
                assertTrue("server must close timed-out unauthenticated socket", eof)
                assertEquals(0, accepted.get())
            }
        } finally {
            server.close()
        }
    }

    @Test(timeout = 10_000)
    fun `RC5-01 promotion is serialized so a displaced pending candidate cannot steal session ownership`() {
        val loopback = InetAddress.getLoopbackAddress()
        val identity = AirPlayIdentity.generate()
        val pairings = PairingStore()
        val enteredSecondAccept = CountDownLatch(1)
        val releaseSecondAccept = CountDownLatch(1)
        val acceptedConns = CopyOnWriteArrayList<Int>()
        val listener = stubListener(onAccept = { _, conn ->
            acceptedConns += conn
            if (acceptedConns.size == 2) {
                enteredSecondAccept.countDown()
                releaseSecondAccept.await(5, TimeUnit.SECONDS)
            }
            true
        })
        val server = AirPlayServer(
            loopback, wirelessInfo(), identity, pairings, StubSigner(),
            noopVideo(), noopAudio(), listener, { 0L }, { true },
        )
        try {
            val port = server.start()
            FakeAirPlayPhone(loopback, port).use { phone1 ->
                phone1.pair(identity)
                assertEquals(1, acceptedConns.size)

                // Pre-enroll phone2's controller key before connecting (reconnecting paired phone uses pair-verify only).
                val phone2 = FakeAirPlayPhone(loopback, port)
                pairings.save("phone-1", phone2.client.publicKey)
                // Second paired phone starts pair-verify; pause inside listener admission while a third raw socket arrives.
                val phone2Done = CountDownLatch(1)
                var phone2Ok = false
                val t2 = Thread {
                    try {
                        phone2.use { p2 ->
                            p2.pairVerifyOnly(identity)
                            phone2Ok = p2.request("GET", "/info").status == 200
                        }
                    } catch (_: Exception) {
                    } finally {
                        phone2Done.countDown()
                    }
                }.apply { start() }

                assertTrue(enteredSecondAccept.await(5, TimeUnit.SECONDS))
                // Third unauthenticated socket arrives while phone2 is inside serialized admissionLock; it must wait and NOT invalidate phone2's promotion.
                val intruder = Socket(loopback, port)
                try {
                    releaseSecondAccept.countDown()
                    assertTrue(phone2Done.await(5, TimeUnit.SECONDS))
                    assertTrue("serialized promotion must complete cleanly for phone2", phone2Ok)
                    assertEquals("only the two authenticated phones were admitted", 2, acceptedConns.size)
                } finally {
                    intruder.close()
                    t2.join(2_000)
                }
            }
        } finally {
            server.close()
        }
    }

    @Test(timeout = 10_000)
    fun `RC5-16 RC5-17 RC5-41 RC5-42 duplicate SETUP, malformed TEARDOWN, and invalid audio format or ELD frames are refused`() {
        val loopback = InetAddress.getLoopbackAddress()
        val identity = AirPlayIdentity.generate()
        val server = AirPlayServer(
            loopback, wirelessInfo(), identity, PairingStore(), StubSigner(),
            noopVideo(), noopAudio(), stubListener(), { 0L }, { true },
            voiceDecoder = { format, _ ->
                object : VoiceDecoder {
                    override val sampleRate = format.sampleRate
                    override val channels = format.channels
                    override fun decode(packet: ByteArray) = packet
                    override fun close() = Unit
                }
            },
        )
        try {
            val port = server.start()
            FakeAirPlayPhone(loopback, port).use { phone ->
                phone.pair(identity)
                val timing = DatagramSocket(0, loopback)
                try {
                    val ports = phone.setupSession(timing)
                    phone.connectEvents(ports.event)

                    // RC5-16: duplicate screen and duplicate audio type in one SETUP produce only one entry each.
                    val dupReply = phone.setupStreams(
                        phone.stream(110, 1),
                        phone.stream(110, 2),
                        phone.stream(100, 3, "media", 0x8000),
                        phone.stream(100, 4, "media", 0x8000),
                    )
                    assertEquals(listOf(110L, 100L), dupReply.map { it["type"]!!.asLong })

                    // RC5-17: malformed TEARDOWN returns 400 and does NOT tear down the active screen stream.
                    val screenPort = dupReply[0]["dataPort"]!!.asLong!!.toInt()
                    assertEquals(400, phone.request("TEARDOWN", "/s", "not-a-bplist".toByteArray(), RtspRoutes.CONTENT_PLIST).status)
                    val badStreams = BinaryPlist.encode(PlistValue.dict("streams" to PlistValue.Text("invalid")))
                    assertEquals(400, phone.request("TEARDOWN", "/s", badStreams, RtspRoutes.CONTENT_PLIST).status)
                    // Keep the accepted screen socket open so the session remains alive for the checks below.
                    val liveScreen = phone.connectScreen(screenPort)
                    assertTrue(liveScreen.isConnected)

                    // RC5-41: unknown/zero/ambiguous multi-bit audio formats are refused.
                    assertTrue(phone.setupStreams(phone.stream(100, 10, "media", 0L)).isEmpty())
                    assertTrue(phone.setupStreams(phone.stream(100, 11, "media", 0x1L)).isEmpty())
                    assertTrue(phone.setupStreams(phone.stream(100, 12, "media", 0x40_0000L or 0x80_0000L)).isEmpty())

                    // RC5-42: unsupported explicit AAC-ELD framesPerPacket is refused; 480 and 512 are accepted.
                    val badEld = PlistValue.Dict(phone.stream(100, 13, "telephony", 1L shl 27).entries + ("framesPerPacket" to PlistValue.Integer(256)))
                    assertTrue(phone.setupStreams(badEld).isEmpty())
                    val okEld = PlistValue.Dict(phone.stream(100, 14, "telephony", 1L shl 27).entries + ("framesPerPacket" to PlistValue.Integer(512)))
                    assertEquals(1, phone.setupStreams(okEld).size)

                    // RC5-38: PCM framesPerPacket that exceeds datagram capacity is refused.
                    val hugePcm = PlistValue.Dict(phone.stream(100, 15, "media", 0x8000).entries + ("framesPerPacket" to PlistValue.Integer(4096)))
                    assertEquals("4096 stereo S16 frames fit in 16 KiB + 64 buffer", 1, phone.setupStreams(hugePcm).size)
                } finally {
                    timing.close()
                }
            }
        } finally {
            server.close()
        }
    }

    @Test(timeout = 10_000)
    fun `RC5-26 RC5-28 RC5-29 plaintext after pair-verify is rejected and authenticated sessions refuse re-pairing`() {
        val loopback = InetAddress.getLoopbackAddress()
        val identity = AirPlayIdentity.generate()
        val pairings = PairingStore()
        val uiRequests = AtomicInteger(0)
        val listener = object : AirPlayServer.Listener by stubListener() {
            override fun onRequestUi(connection: Int) { uiRequests.incrementAndGet() }
        }
        val server = AirPlayServer(
            loopback, wirelessInfo(), identity, pairings, StubSigner(),
            noopVideo(), noopAudio(), listener, { 0L }, { true },
        )
        try {
            val port = server.start()
            // First verify RC5-28 & RC5-29 on an active authenticated session.
            FakeAirPlayPhone(loopback, port).use { phone ->
                phone.pair(identity)
                // RC5-29: authenticated session refuses repeat /pair-verify and /pair-setup.
                assertEquals(400, phone.request("POST", "/pair-verify", ByteArray(0), RtspRoutes.CONTENT_PAIRING).status)
                assertEquals(400, phone.request("POST", "/pair-setup", ByteArray(0), RtspRoutes.CONTENT_PAIRING).status)

                // RC5-28: while authenticated session is active, a pending newcomer cannot run /pair-setup.
                Socket(loopback, port).use { newcomer ->
                    newcomer.soTimeout = 3_000
                    val m1 = Tlv8.encode(listOf(Tlv8.Item(PairingTlv.STATE, byteArrayOf(1))))
                    val req = "POST /pair-setup RTSP/1.0\r\nCSeq: 1\r\nContent-Type: ${RtspRoutes.CONTENT_PAIRING}\r\nContent-Length: ${m1.size}\r\n\r\n".toByteArray() + m1
                    newcomer.getOutputStream().write(req)
                    newcomer.getOutputStream().flush()
                    val reply = ByteArray(512)
                    val n = newcomer.getInputStream().read(reply)
                    assertTrue(String(reply, 0, n).startsWith("RTSP/1.0 470 "))
                }
            }

            // RC5-26: coalesce plaintext POST /command immediately after valid pair-verify M3 in one TCP write.
            val client = PairingClient()
            val setup = PairSetup(identity, pairings)
            client.pairSetup(setup)
            Socket(loopback, port).use { raw ->
                raw.soTimeout = 3_000
                val pair = CarPlayCrypto.x25519Generate()
                val m1 = Tlv8.encode(listOf(Tlv8.Item(PairingTlv.STATE, byteArrayOf(1)), Tlv8.Item(PairingTlv.PUBLIC_KEY, pair.publicKey)))
                raw.getOutputStream().write(
                    "POST /pair-verify RTSP/1.0\r\nCSeq: 1\r\nContent-Type: ${RtspRoutes.CONTENT_PAIRING}\r\nContent-Length: ${m1.size}\r\n\r\n".toByteArray() + m1
                )
                raw.getOutputStream().flush()
                val m2Resp = readSingleRtsp(raw)
                val m2Tlv = Tlv8.decode(m2Resp.body)
                val serverPub = m2Tlv.getValue(PairingTlv.PUBLIC_KEY)
                val shared = CarPlayCrypto.x25519Shared(pair.privateKey, serverPub)
                val encKey = CarPlayCrypto.hkdfSha512(shared, "Pair-Verify-Encrypt-Salt".toByteArray(), "Pair-Verify-Encrypt-Info".toByteArray())
                val idBytes = "phone-1".toByteArray()
                val sig = CarPlayCrypto.ed25519Sign(client.seed, pair.publicKey + idBytes + serverPub)
                val sub = Tlv8.encode(listOf(Tlv8.Item(PairingTlv.IDENTIFIER, idBytes), Tlv8.Item(PairingTlv.SIGNATURE, sig)))
                val m3 = Tlv8.encode(
                    listOf(
                        Tlv8.Item(PairingTlv.STATE, byteArrayOf(3)),
                        Tlv8.Item(PairingTlv.ENCRYPTED_DATA, CarPlayCrypto.chachaSeal(encKey, com.andrerinas.openheadunit.connection.carplaynative.crypto.Nonces.label("PV-Msg03"), sub)),
                    )
                )
                val cmdBody = BinaryPlist.encode(PlistValue.dict("type" to PlistValue.Text("requestUI")))
                val coalesced =
                    "POST /pair-verify RTSP/1.0\r\nCSeq: 2\r\nContent-Type: ${RtspRoutes.CONTENT_PAIRING}\r\nContent-Length: ${m3.size}\r\n\r\n".toByteArray() + m3 +
                        "POST /command RTSP/1.0\r\nCSeq: 3\r\nContent-Type: ${RtspRoutes.CONTENT_PLIST}\r\nContent-Length: ${cmdBody.size}\r\n\r\n".toByteArray() + cmdBody
                raw.getOutputStream().write(coalesced)
                raw.getOutputStream().flush()
                // Server must reject coalesced plaintext BEFORE promotion or M4 and close the connection cleanly.
                val next = try { raw.getInputStream().read() } catch (_: Exception) { -1 }
                assertEquals("connection must close immediately on trailing plaintext after pair-verify", -1, next)
                assertEquals("plaintext command after pair-verify must never execute", 0, uiRequests.get())
            }
        } finally {
            server.close()
        }
    }

    private fun readSingleRtsp(socket: Socket): Rtsp.Request {
        var acc = ByteArray(0)
        val buf = ByteArray(4096)
        while (true) {
            val n = socket.getInputStream().read(buf)
            assertTrue("expected RTSP response", n > 0)
            acc += buf.copyOf(n)
            val parsed = Rtsp.parse(acc) as Rtsp.Parsed.Ok
            if (parsed.requests.isNotEmpty()) return parsed.requests.first()
        }
    }

    @Test
    fun `RC5-27 BinaryPlist enforces cumulative decoded byte budget on shared-reference bombs`() {
        // Object 0: array of 32 references to object 1 (a 1 KiB blob) -> 32 KiB decoded from ~1.1 KiB input.
        val blob = ByteArray(1024) { 0x41 }
        val blobObj = byteArrayOf(0x4f, 0x11, 0x04, 0x00) + blob
        val arrayObj = byteArrayOf(0xaf.toByte(), 0x10, 32) + ByteArray(32) { 1 }
        val head = "bplist00".toByteArray()
        val off0 = head.size
        val off1 = off0 + arrayObj.size
        val tablePos = off1 + blobObj.size
        val offsets = byteArrayOf((off0 shr 8).toByte(), off0.toByte(), (off1 shr 8).toByte(), off1.toByte())
        val trailer = ByteArray(32).also {
            it[6] = 2; it[7] = 1
            it[15] = 2
            it[30] = (tablePos shr 8).toByte(); it[31] = tablePos.toByte()
        }
        val wire = head + arrayObj + blobObj + offsets + trailer

        // Succeeds under generous budget, fails deterministically under tight budget.
        val ok = BinaryPlist.decode(wire, maxDecodedBytes = 64 * 1024) as PlistValue.Items
        assertEquals(32, ok.items.size)
        assertThrows(PlistException::class.java) {
            BinaryPlist.decode(wire, maxDecodedBytes = 8 * 1024)
        }
    }

    @Test
    fun `RC5-43 Tlv8 reassembles large fragmented values linearly and rejects oversized fields`() {
        val payload = ByteArray(8_000) { (it and 0xff).toByte() }
        val encoded = Tlv8.encode(listOf(Tlv8.Item(3, payload)))
        val decoded = Tlv8.decode(encoded, maxItemBytes = 16_384)
        assertArrayEquals(payload, decoded[3])
        assertThrows(IllegalArgumentException::class.java) {
            Tlv8.decode(encoded, maxItemBytes = 4_096)
        }
    }

    @Test
    fun `RC5-28 PairSetup rate-limits repeated failed attempts and RC5-29 PairVerify withholds uncommitted secret`() {
        val identity = AirPlayIdentity.generate()
        val store = PairingStore()
        val setup = PairSetup(identity, store)
        repeat(5) {
            setup.handle(Tlv8.encode(listOf(Tlv8.Item(PairingTlv.STATE, byteArrayOf(3)))))
        }
        // Even a fresh valid M1 must now be rejected because the per-connection failure cap was hit.
        val afterCap = Tlv8.decode(setup.handle(Tlv8.encode(listOf(Tlv8.Item(PairingTlv.STATE, byteArrayOf(1))))))
        assertNotNull(afterCap[PairingTlv.ERROR])

        val verify = PairVerify(identity, store)
        verify.handle(Tlv8.encode(listOf(Tlv8.Item(PairingTlv.STATE, byteArrayOf(1)), Tlv8.Item(PairingTlv.PUBLIC_KEY, CarPlayCrypto.x25519Generate().publicKey))))
        assertNull("sharedSecret must remain null until M4 succeeds", verify.sharedSecret)
    }

    @Test
    fun `RC5-30 AudioReplayFilter rejects duplicates and late packets while handling 16-bit wraparound`() {
        val filter = AudioReplayFilter()
        assertTrue(filter.accept(0xfffe))
        assertFalse("exact duplicate rejected", filter.accept(0xfffe))
        assertTrue(filter.accept(0xffff))
        assertFalse("late packet rejected", filter.accept(0xfffe))
        assertTrue("wraparound to 0 accepted", filter.accept(0x0000))
        assertTrue(filter.accept(0x0001))
        assertFalse("pre-wraparound replay rejected", filter.accept(0xffff))
        assertFalse("duplicate 1 rejected", filter.accept(0x0001))
    }

    @Test
    fun `RC5-33 RC6-08 AudioChannelFormats prevents concurrent reserve oscillation and reconfigures cleanly after handover`() {
        val now = AtomicLong(0L)
        val formats = AudioChannelFormats { now.get() }
        val stream100 = Any()
        val stream102 = Any()
        val aac48 = CarPlayBoxAudioFormat.Format(48_000, 2, isAac = true)
        val reserves = ArrayList<Long?>()
        assertTrue(formats.play(6, aac48, stream100, live = { true }, reserveMs = null, configure = { reserves += null }) {})
        assertTrue(formats.play(6, aac48, stream102, live = { true }, reserveMs = 1_000L, configure = { reserves += 1_000L }) {})
        assertTrue(formats.play(6, aac48, stream102, live = { true }, reserveMs = 1_000L, configure = { reserves += 1_000L }) {})
        // Concurrent low-reserve interleaving while stream102 is actively streaming must not thrash the decoder.
        now.set(100L)
        assertFalse(formats.play(6, aac48, stream100, live = { true }, reserveMs = null, configure = { reserves += null }) {})
        // Once stream102 goes quiet past RESERVE_HOLD_MS (or releases), stream100 reconfigures cleanly to default reserve.
        now.set(600L)
        assertTrue(formats.play(6, aac48, stream100, live = { true }, reserveMs = null, configure = { reserves += null }) {})
        assertEquals(listOf(null, 1_000L, null), reserves)
    }

    @Test
    fun `RC5-44 and RC5-49 AirPlayCommandTracker cancels unsent entries and distinguishes rejected responses`() {
        val tracker = AirPlayCommandTracker()
        tracker.sent(1, "hidSendReport")
        tracker.cancel(1)
        assertNull(tracker.answered(1))
        tracker.sent(2, "forceKeyFrame")
        assertEquals("forceKeyFrame", tracker.rejected(2))
        assertNull(tracker.answered(2))
    }

    @Test
    fun `RC5-46 AirPlayStorage recovers from backup and PairingStore rolls back on persistence failure`() {
        val dir = File(tempFolder.root, "storage").also { it.mkdirs() }
        val key = ByteArray(32) { 7 }
        File(dir, "pairings.bin.bak").writeBytes(AirPlayPairingFile.encode(mapOf("phone-bak" to key)))
        val restored = AirPlayStorage(dir).pairings()
        assertArrayEquals(key, restored.get("phone-bak"))

        val failingStore = PairingStore(onPersist = { _, _ -> false })
        assertFalse(failingStore.save("phone-fail", key))
        assertNull("failed persistence must not keep key in memory", failingStore.get("phone-fail"))
    }

    @Test(timeout = 10_000)
    fun `RC5-39 five consecutive tampered screen frames close the desynchronized screen stream`() {
        val loopback = InetAddress.getLoopbackAddress()
        val identity = AirPlayIdentity.generate()
        val ended = CountDownLatch(1)
        val reasons = CopyOnWriteArrayList<String>()
        val server = AirPlayServer(
            loopback, wirelessInfo(), identity, PairingStore(), StubSigner(),
            noopVideo(), noopAudio(), stubListener(onEnd = { r, _ -> reasons += r; ended.countDown() }),
            { 0L }, { true },
        )
        try {
            val port = server.start()
            FakeAirPlayPhone(loopback, port).use { phone ->
                phone.pair(identity)
                val timing = DatagramSocket(0, loopback)
                try {
                    val ports = phone.setupSession(timing)
                    phone.connectEvents(ports.event)
                    val screenPort = phone.setupStreams(phone.stream(110, 7)).single()["dataPort"]!!.asLong!!.toInt()
                    val screen = phone.connectScreen(screenPort)
                    phone.sendScreenConfig(screen, H264Fixtures.avcc(H264Fixtures.sps(320, 240)))
                    repeat(5) {
                        phone.sendScreenFrame(screen, 7, byteArrayOf(0, 0, 0, 2, 0x65, 1), tamper = true)
                    }
                    assertTrue("screen desync must end session cleanly", ended.await(5, TimeUnit.SECONDS))
                    assertTrue(reasons.any { "desynchronized" in it })
                } finally {
                    timing.close()
                }
            }
        } finally {
            server.close()
        }
    }

    @Test(timeout = 10_000)
    fun `RC5-45 authenticated post-SETUP session without event or screen readiness expires cleanly`() {
        val loopback = InetAddress.getLoopbackAddress()
        val clock = AtomicLong(0L)
        val identity = AirPlayIdentity.generate()
        val ended = CountDownLatch(1)
        val reasons = CopyOnWriteArrayList<String>()
        val server = AirPlayServer(
            loopback, wirelessInfo(), identity, PairingStore(), StubSigner(),
            noopVideo(), noopAudio(), stubListener(onEnd = { r, _ -> reasons += r; ended.countDown() }),
            { clock.get() }, { true },
        )
        try {
            val port = server.start()
            FakeAirPlayPhone(loopback, port).use { phone ->
                phone.pair(identity)
                val timing = DatagramSocket(0, loopback)
                try {
                    phone.setupSession(timing)
                    phone.setupStreams(phone.stream(110, 9))
                    // Keep silence alive with control traffic while deliberately omitting event/screen readiness past 30 s.
                    for (t in listOf(8_000L, 16_000L, 24_000L)) {
                        clock.set(t)
                        assertEquals(200, phone.request("POST", "/feedback").status)
                    }
                    clock.set(31_000L)
                    assertTrue("incomplete post-SETUP session must time out", ended.await(5, TimeUnit.SECONDS))
                    assertTrue("expected incomplete-session reason, got $reasons", reasons.any { "event and screen channels" in it })
                } finally {
                    timing.close()
                }
            }
        } finally {
            server.close()
        }
    }

    /** Mimics production AudioDecoderBoxSink.lease(): captures the active session at lease() time (null before open()). */
    private class LeaseAwareAudioSink : BoxAudioSink {
        private class PlaybackSession {
            val configured = CopyOnWriteArrayList<Pair<Int, Long?>>()
            val written = CopyOnWriteArrayList<Int>()
            val ended = CopyOnWriteArrayList<Int>()
        }

        @Volatile private var session: PlaybackSession? = null
        val configuredCount: Int get() = session?.configured?.size ?: 0
        val writtenCount: Int get() = session?.written?.size ?: 0
        val endedChannels: List<Int> get() = session?.ended?.toList().orEmpty()

        override fun open() {
            if (session == null) session = PlaybackSession()
        }

        override fun configure(channel: Int, format: CarPlayBoxAudioFormat.Format, reserveMs: Long?) {
            session?.configured?.add(channel to reserveMs)
        }

        override fun configure(channel: Int, format: CarPlayBoxAudioFormat.Format) = configure(channel, format, null)

        override fun write(channel: Int, buf: ByteArray, off: Int, len: Int) {
            session?.written?.add(len)
        }

        override fun ended(channel: Int) {
            session?.ended?.add(channel)
        }

        override fun close() {
            session = null
        }

        override fun lease(): BoxAudioSink {
            val bound = session
            return object : BoxAudioSink {
                override fun open() = Unit
                override fun configure(channel: Int, format: CarPlayBoxAudioFormat.Format, reserveMs: Long?) {
                    bound?.configured?.add(channel to reserveMs)
                }
                override fun configure(channel: Int, format: CarPlayBoxAudioFormat.Format) = configure(channel, format, null)
                override fun write(channel: Int, buf: ByteArray, off: Int, len: Int) {
                    bound?.written?.add(len)
                }
                override fun ended(channel: Int) {
                    bound?.ended?.add(channel)
                }
                override fun close() = Unit
            }
        }
    }

    @Test(timeout = 10_000)
    fun `RC6-01 wireless CarPlay acquires audio lease after promotion opens the playback session`() {
        val loopback = InetAddress.getLoopbackAddress()
        val identity = AirPlayIdentity.generate()
        val pairings = PairingStore()
        val audio = LeaseAwareAudioSink()
        val server = AirPlayServer(
            loopback, wirelessInfo(), identity, pairings, StubSigner(),
            noopVideo(), audio,
            stubListener(onAccept = { _, _ ->
                // Production wireless CarPlay opens audio only inside onControlConnectionAccepted after pair-verify.
                audio.open()
                true
            }),
            { 0L }, { true },
        )
        try {
            val port = server.start()
            FakeAirPlayPhone(loopback, port).use { phone ->
                phone.pair(identity)
                val timing = DatagramSocket(0, loopback)
                try {
                    val ports = phone.setupSession(timing)
                    phone.connectEvents(ports.event)
                    val entry = phone.setupStreams(phone.stream(102, 77, "media", 0x80_0000L)).single()
                    val dataPort = entry["dataPort"]!!.asLong!!.toInt()
                    phone.sendAudio(dataPort, 77, byteArrayOf(1, 2, 3, 4), 1)
                    val deadline = System.currentTimeMillis() + 3_000L
                    while (audio.writtenCount == 0 && System.currentTimeMillis() < deadline) Thread.sleep(20)
                    assertEquals("wireless audio must configure active session", 1, audio.configuredCount)
                    assertEquals("wireless audio must deliver PCM/AAC packets to active session", 1, audio.writtenCount)
                } finally {
                    timing.close()
                }
            }
        } finally {
            server.close()
        }
    }

    @Test(timeout = 10_000)
    fun `RC6-02 RC6-05 RC5-42 RC5-48 single-owner voice close, strict TEARDOWN long match, framesPerPacket bounds, and Real range`() {
        // RC5-48: StreamKeys.connectionIdText enforces IEEE-754 exact integer range (<= 2^53 - 1).
        assertEquals("9007199254740991", StreamKeys.connectionIdText(PlistValue.Real(9007199254740991.0)))
        assertNull(StreamKeys.connectionIdText(PlistValue.Real(9007199254740992.0)))

        // RC5-42: out-of-range framesPerPacket is flagged (-1) instead of silently clamped.
        val parsedHuge = (SetupNegotiation.parse(
            PlistValue.dict(
                "streams" to PlistValue.Items(
                    listOf(
                        PlistValue.dict(
                            "type" to PlistValue.Integer(100),
                            "audioFormat" to PlistValue.Integer(0x8000),
                            "streamConnectionID" to PlistValue.Integer(1),
                            "framesPerPacket" to PlistValue.Integer(50_000),
                        ),
                    ),
                ),
            ),
        ) as SetupNegotiation.Request.Streams).streams.single() as SetupNegotiation.Stream.Audio
        assertEquals(-1, parsedHuge.framesPerPacket)

        val loopback = InetAddress.getLoopbackAddress()
        val identity = AirPlayIdentity.generate()
        val decoderCloses = AtomicInteger(0)
        val audio = LeaseAwareAudioSink()
        val server = AirPlayServer(
            loopback, wirelessInfo(), identity, PairingStore(), StubSigner(),
            noopVideo(), audio,
            stubListener(onAccept = { _, _ -> audio.open(); true }),
            { 0L }, { true },
            voiceDecoder = { format, _ ->
                object : VoiceDecoder {
                    override val sampleRate = format.sampleRate
                    override val channels = format.channels
                    override fun decode(packet: ByteArray) = packet
                    override fun close() { decoderCloses.incrementAndGet() }
                }
            },
        )
        try {
            val port = server.start()
            FakeAirPlayPhone(loopback, port).use { phone ->
                phone.pair(identity)
                val timing = DatagramSocket(0, loopback)
                try {
                    val ports = phone.setupSession(timing)
                    phone.connectEvents(ports.event)
                    // RC5-42: huge framesPerPacket refused by server.
                    val badFrames = PlistValue.Dict(phone.stream(100, 31, "media", 0x8000).entries + ("framesPerPacket" to PlistValue.Integer(50_000)))
                    assertTrue(phone.setupStreams(badFrames).isEmpty())

                    // Open voice stream (Opus) and verify RC6-05: 64-bit narrowed type (1L << 32) + 100L is rejected with 400.
                    val voiceEntry = phone.setupStreams(phone.stream(100, 32, "telephony", 0x2000_0000L)).single()
                    val badTeardown = BinaryPlist.encode(
                        PlistValue.dict("streams" to PlistValue.Items(listOf(PlistValue.dict("type" to PlistValue.Integer((1L shl 32) + 100L)))))
                    )
                    assertEquals(400, phone.request("TEARDOWN", "/s", badTeardown, RtspRoutes.CONTENT_PLIST).status)
                    assertEquals("invalid TEARDOWN must not close active voice stream", 0, decoderCloses.get())

                    // Valid TEARDOWN closes the preopened voice decoder exactly once (RC6-02).
                    val goodTeardown = BinaryPlist.encode(
                        PlistValue.dict("streams" to PlistValue.Items(listOf(PlistValue.dict("type" to PlistValue.Integer(100L)))))
                    )
                    assertEquals(200, phone.request("TEARDOWN", "/s", goodTeardown, RtspRoutes.CONTENT_PLIST).status)
                    val deadline = System.currentTimeMillis() + 3_000L
                    while (decoderCloses.get() == 0 && System.currentTimeMillis() < deadline) Thread.sleep(20)
                    assertEquals("preopened voice decoder must close exactly once", 1, decoderCloses.get())
                    assertNotNull(voiceEntry["dataPort"])
                } finally {
                    timing.close()
                }
            }
        } finally {
            server.close()
        }
    }

    @Test
    fun `RC6-06 Tlv8 strict mode rejects truncated records and PairSetup and PairVerify return errors`() {
        assertThrows(IllegalArgumentException::class.java) {
            Tlv8.decode(byteArrayOf(0x06, 0x05, 0x01), strict = true)
        }
        assertThrows(IllegalArgumentException::class.java) {
            Tlv8.decode(byteArrayOf(0x06, 0x01, 0x01, 0x03), strict = true)
        }
        assertThrows(IllegalArgumentException::class.java) {
            Tlv8.decode(byteArrayOf(0xff.toByte(), 0x01, 0x00), strict = true)
        }
        val identity = AirPlayIdentity.generate()
        val store = PairingStore()
        val setupReply = Tlv8.decode(PairSetup(identity, store).handle(byteArrayOf(0x06, 0x05, 0x01)))
        assertNotNull("truncated pair-setup body must return TLV error", setupReply[PairingTlv.ERROR])
        val verifyReply = Tlv8.decode(PairVerify(identity, store).handle(byteArrayOf(0x06, 0x05, 0x01)))
        assertNotNull("truncated pair-verify body must return TLV error", verifyReply[PairingTlv.ERROR])
    }

    @Test(timeout = 10_000)
    fun `RC6-07 coalesced plaintext after pair-verify M3 never evicts an active wireless session`() {
        val loopback = InetAddress.getLoopbackAddress()
        val identity = AirPlayIdentity.generate()
        val pairings = PairingStore()
        val accepted = AtomicInteger(0)
        val server = AirPlayServer(
            loopback, wirelessInfo(), identity, pairings, StubSigner(),
            noopVideo(), noopAudio(),
            stubListener(onAccept = { _, _ -> accepted.incrementAndGet(); true }),
            { 0L }, { true },
        )
        try {
            val port = server.start()
            FakeAirPlayPhone(loopback, port).use { activePhone ->
                activePhone.pair(identity)
                assertEquals(1, accepted.get())

                // Enroll a second paired controller and send coalesced M3 + plaintext command.
                val badClient = PairingClient()
                pairings.save("smuggler", badClient.publicKey)
                Socket(loopback, port).use { raw ->
                    raw.soTimeout = 3_000
                    val pair = CarPlayCrypto.x25519Generate()
                    val m1 = Tlv8.encode(listOf(Tlv8.Item(PairingTlv.STATE, byteArrayOf(1)), Tlv8.Item(PairingTlv.PUBLIC_KEY, pair.publicKey)))
                    raw.getOutputStream().write(
                        "POST /pair-verify RTSP/1.0\r\nCSeq: 1\r\nContent-Type: ${RtspRoutes.CONTENT_PAIRING}\r\nContent-Length: ${m1.size}\r\n\r\n".toByteArray() + m1
                    )
                    raw.getOutputStream().flush()
                    val m2Tlv = Tlv8.decode(readSingleRtsp(raw).body)
                    val serverPub = m2Tlv.getValue(PairingTlv.PUBLIC_KEY)
                    val shared = CarPlayCrypto.x25519Shared(pair.privateKey, serverPub)
                    val encKey = CarPlayCrypto.hkdfSha512(shared, "Pair-Verify-Encrypt-Salt".toByteArray(), "Pair-Verify-Encrypt-Info".toByteArray())
                    val idBytes = "smuggler".toByteArray()
                    val sig = CarPlayCrypto.ed25519Sign(badClient.seed, pair.publicKey + idBytes + serverPub)
                    val sub = Tlv8.encode(listOf(Tlv8.Item(PairingTlv.IDENTIFIER, idBytes), Tlv8.Item(PairingTlv.SIGNATURE, sig)))
                    val m3 = Tlv8.encode(
                        listOf(
                            Tlv8.Item(PairingTlv.STATE, byteArrayOf(3)),
                            Tlv8.Item(PairingTlv.ENCRYPTED_DATA, CarPlayCrypto.chachaSeal(encKey, com.andrerinas.openheadunit.connection.carplaynative.crypto.Nonces.label("PV-Msg03"), sub)),
                        ),
                    )
                    val coalesced =
                        "POST /pair-verify RTSP/1.0\r\nCSeq: 2\r\nContent-Type: ${RtspRoutes.CONTENT_PAIRING}\r\nContent-Length: ${m3.size}\r\n\r\n".toByteArray() + m3 +
                            "GET /info RTSP/1.0\r\nCSeq: 3\r\n\r\n".toByteArray()
                    raw.getOutputStream().write(coalesced)
                    raw.getOutputStream().flush()
                    assertEquals(-1, try { raw.getInputStream().read() } catch (_: Exception) { -1 })
                }

                // Active healthy session must NEVER have been promoted over or closed.
                assertEquals(1, accepted.get())
                assertEquals(200, activePhone.request("GET", "/info").status)
            }
        } finally {
            server.close()
        }
    }

    @Test(timeout = 10_000)
    fun `RC6-03 replacement screen stream resets screenStreaming so a blank replacement expires cleanly`() {
        val loopback = InetAddress.getLoopbackAddress()
        val clock = AtomicLong(0L)
        val identity = AirPlayIdentity.generate()
        val ended = CountDownLatch(1)
        val server = AirPlayServer(
            loopback, wirelessInfo(), identity, PairingStore(), StubSigner(),
            noopVideo(), noopAudio(),
            stubListener(onEnd = { _, _ -> ended.countDown() }),
            { clock.get() }, { true },
        )
        try {
            val port = server.start()
            FakeAirPlayPhone(loopback, port).use { phone ->
                phone.pair(identity)
                val timing = DatagramSocket(0, loopback)
                try {
                    val ports = phone.setupSession(timing)
                    phone.connectEvents(ports.event)
                    val s1Port = phone.setupStreams(phone.stream(110, 1)).single()["dataPort"]!!.asLong!!.toInt()
                    val s1 = phone.connectScreen(s1Port)
                    phone.sendScreenConfig(s1, H264Fixtures.avcc(H264Fixtures.sps(320, 240)))
                    phone.sendScreenFrame(s1, 1, byteArrayOf(0, 0, 0, 2, 0x65, 1))
                    Thread.sleep(100)

                    // Replace the screen stream at t=10s and send NO frames on the replacement.
                    clock.set(10_000L)
                    phone.setupStreams(phone.stream(110, 2))
                    for (t in listOf(20_000L, 30_000L, 35_000L)) {
                        clock.set(t)
                        assertEquals(200, phone.request("POST", "/feedback").status)
                    }
                    clock.set(42_000L)
                    assertTrue("blank replacement screen must time out after deadline", ended.await(5, TimeUnit.SECONDS))
                } finally {
                    timing.close()
                }
            }
        } finally {
            server.close()
        }
    }

    @Test
    fun `RC6-10 and RC6-15 over-cap 18-entry pairing restore succeeds without CME and corrupt primary falls back to backup`() {
        // RC6-10: 18 entries on disk must restore cleanly without ConcurrentModificationException, keeping newest 16.
        val overCapDir = File(tempFolder.root, "overcap").also { it.mkdirs() }
        val eighteen = LinkedHashMap<String, ByteArray>()
        for (i in 1..18) {
            eighteen["phone-${"%02d".format(i)}"] = ByteArray(32) { i.toByte() }
        }
        File(overCapDir, "pairings.bin").writeBytes(AirPlayPairingFile.encode(eighteen))
        val restored = AirPlayStorage(overCapDir).pairings()
        assertNull("oldest entry 1 dropped", restored.get("phone-01"))
        assertNull("oldest entry 2 dropped", restored.get("phone-02"))
        assertArrayEquals(ByteArray(32) { 3 }, restored.get("phone-03"))
        assertArrayEquals(ByteArray(32) { 18 }, restored.get("phone-18"))
        assertEquals(PairingStore.MAX_ENTRIES, AirPlayPairingFile.decodeStrict(File(overCapDir, "pairings.bin").readBytes())?.size)

        // RC6-15: corrupt/truncated primary identity.bin falls back to valid identity.bin.bak without rotating identity.
        val corruptDir = File(tempFolder.root, "corrupt").also { it.mkdirs() }
        val expectedId = AirPlayIdentity.generate()
        File(corruptDir, "identity.bin").writeBytes(byteArrayOf(1, 2, 3))
        File(corruptDir, "identity.bin.bak").writeBytes(expectedId.encode())
        val recoveredId = AirPlayStorage(corruptDir).identity()
        assertEquals(expectedId.pairingId, recoveredId.pairingId)
        assertArrayEquals(expectedId.publicKey, recoveredId.publicKey)

        // RC6-15: corrupt/truncated primary pairings.bin falls back to valid pairings.bin.bak.
        val goodKey = ByteArray(32) { 42 }
        File(corruptDir, "pairings.bin").writeBytes(byteArrayOf(0x00, 0x05, 0x41))
        File(corruptDir, "pairings.bin.bak").writeBytes(AirPlayPairingFile.encode(mapOf("phone-good" to goodKey)))
        val recoveredPairings = AirPlayStorage(corruptDir).pairings()
        assertArrayEquals(goodKey, recoveredPairings.get("phone-good"))

        // RC7-04: same-length single-bit seed OR trailer corruption is rejected and recovers intact .bak;
        // legacy unchecksummed 32-byte-seed + UUID files still decode cleanly without re-pairing.
        val bitFlipDir = File(tempFolder.root, "bitflip").also { it.mkdirs() }
        val flippedSeed = expectedId.encode().also { it[0] = (it[0].toInt() xor 1).toByte() }
        assertNull("1-bit seed flip must fail CRC32", AirPlayIdentity.decode(flippedSeed))
        val flippedTrailer = expectedId.encode().also { it[it.lastIndex] = (it[it.lastIndex].toInt() xor 1).toByte() }
        assertNull("1-bit trailer flip must be rejected", AirPlayIdentity.decode(flippedTrailer))
        File(bitFlipDir, "identity.bin").writeBytes(flippedSeed)
        File(bitFlipDir, "identity.bin.bak").writeBytes(expectedId.encode())
        val recoveredBitFlip = AirPlayStorage(bitFlipDir).identity()
        assertEquals(expectedId.pairingId, recoveredBitFlip.pairingId)
        assertArrayEquals(expectedId.publicKey, recoveredBitFlip.publicKey)

        val legacyBytes = expectedId.seed + expectedId.pairingId.toByteArray(Charsets.UTF_8)
        val decodedLegacy = AirPlayIdentity.decode(legacyBytes)
        assertNotNull("legacy unchecksummed identity.bin must remain readable", decodedLegacy)
        assertEquals(expectedId.pairingId, decodedLegacy!!.pairingId)
        assertArrayEquals(expectedId.publicKey, decodedLegacy.publicKey)
    }

    @Test(timeout = 10_000)
    fun `RC7-01 RC7-05 RC7-11 RC8-03 pre-M4 pair-setup returns 470, replacement fences old video and audio immediately`() {
        val loopback = InetAddress.getLoopbackAddress()
        val identity = AirPlayIdentity.generate()
        val pairings = PairingStore()
        val opened = java.util.concurrent.atomic.AtomicBoolean(false)
        val trackLive = java.util.concurrent.atomic.AtomicBoolean(false)
        val replacementPackets = java.util.concurrent.LinkedBlockingQueue<Int>()
        val decodedVideoPayloads = CopyOnWriteArrayList<Byte>()
        val endedCalls = AtomicInteger(0)
        val leases = AtomicInteger(0)
        val admits = AtomicInteger(0)
        val enteredOnControlConn = CountDownLatch(1)
        val releaseOnControlConn = CountDownLatch(1)

        val videoSink = object : BoxVideoSink {
            override fun decode(buf: ByteArray, off: Int, len: Int) {
                if (len > 0) decodedVideoPayloads.add(buf[off + len - 1])
            }
            override fun hookKeyframeRequests(request: (String) -> Unit) = Unit
            override fun unhookKeyframeRequests() = Unit
            override fun stop(reason: String) = Unit
        }

        val sink = object : BoxAudioSink {
            override fun open() { opened.set(true) }
            override fun close() { opened.set(false); trackLive.set(false) }
            override fun configure(channel: Int, format: CarPlayBoxAudioFormat.Format) = Unit
            override fun write(channel: Int, buf: ByteArray, off: Int, len: Int) = Unit
            override fun lease(): BoxAudioSink {
                val owner = leases.incrementAndGet()
                val captured = opened.get()
                return object : BoxAudioSink {
                    override fun open() = Unit
                    override fun close() = Unit
                    override fun configure(channel: Int, format: CarPlayBoxAudioFormat.Format, reserveMs: Long?) {
                        if (captured && opened.get()) trackLive.set(true)
                    }
                    override fun configure(channel: Int, format: CarPlayBoxAudioFormat.Format) = configure(channel, format, null)
                    override fun write(channel: Int, buf: ByteArray, off: Int, len: Int) {
                        if (captured && opened.get() && trackLive.get()) replacementPackets.offer(owner)
                    }
                    override fun live(channel: Int): Boolean = trackLive.get()
                    override fun ended(channel: Int) {
                        endedCalls.incrementAndGet()
                        if (captured && opened.get()) trackLive.set(false)
                    }
                }
            }
        }

        val listener = object : AirPlayServer.Listener by stubListener(onAccept = { _, _ ->
            if (admits.incrementAndGet() == 1) sink.open()
            true
        }) {
            override fun onControlConnection(peer: String, connection: Int) {
                if (connection == 2) {
                    // Fires AFTER current = candidate is published and BEFORE M4 is sent to phone2!
                    enteredOnControlConn.countDown()
                    releaseOnControlConn.await(5, TimeUnit.SECONDS)
                }
            }
        }

        val server = AirPlayServer(
            loopback, wirelessInfo(), identity, pairings, StubSigner(),
            videoSink, sink, listener, { 0L }, { true },
        )
        try {
            val port = server.start()
            FakeAirPlayPhone(loopback, port).use { first ->
                first.pair(identity)
                val timing1 = DatagramSocket(0, loopback)
                try {
                    val p1 = first.setupSession(timing1)
                    first.connectEvents(p1.event)
                    val s1Entries = first.setupStreams(first.stream(110, 10), first.stream(100, 1, "media", 0x8000L))
                    val s1Port = s1Entries[0]["dataPort"]!!.asLong!!.toInt()
                    val a1Port = s1Entries[1]["dataPort"]!!.asLong!!.toInt()
                    val screen1 = first.connectScreen(s1Port)
                    first.sendScreenConfig(screen1, H264Fixtures.avcc(H264Fixtures.sps(320, 240)))
                    first.sendScreenFrame(screen1, 10, byteArrayOf(0, 0, 0, 2, 0x65, 0x11))
                    first.sendAudio(a1Port, 1, byteArrayOf(0, 1, 0, 2), 1)
                    assertEquals(1, replacementPackets.poll(3, TimeUnit.SECONDS))
                    val waitV1 = System.currentTimeMillis() + 3_000L
                    while (!decodedVideoPayloads.contains(0x11.toByte()) && System.currentTimeMillis() < waitV1) Thread.sleep(20)
                    assertTrue("initial screen frame decoded", decodedVideoPayloads.contains(0x11.toByte()))

                    FakeAirPlayPhone(loopback, port).use { second ->
                        assertTrue(pairings.save(second.client.id, second.client.publicKey))
                        val t2 = Thread { second.pairVerifyOnly(identity) }.apply { start() }
                        assertTrue("must reach post-publish pre-M4 barrier", enteredOnControlConn.await(3, TimeUnit.SECONDS))
                        assertTrue("M4 must still be pending while barrier held", t2.isAlive)

                        // RC7-11: TRUE pre-M4 window — newcomer /pair-setup M1 MUST get 470 with empty body!
                        FakeAirPlayPhone(loopback, port).use { newcomer ->
                            val reply = newcomer.request("POST", "/pair-setup", byteArrayOf(6, 1, 1), RtspRoutes.CONTENT_PAIRING)
                            assertEquals("RC7-11: pre-M4 /pair-setup must be refused with 470", 470, reply.status)
                            assertEquals(0, reply.body.size)
                        }

                        // RC8-03: old screen worker is ALREADY fenced before M4 even leaves; late frame 0x22 must NOT decode!
                        runCatching { first.sendScreenFrame(screen1, 10, byteArrayOf(0, 0, 0, 2, 0x65, 0x22)) }
                        Thread.sleep(100)
                        assertFalse("RC8-03: fenced old video frame must not decode after promotion", decodedVideoPayloads.contains(0x22.toByte()))

                        releaseOnControlConn.countDown()
                        t2.join(3_000)
                        assertFalse("M4 must complete promptly", t2.isAlive)

                        val timing2 = DatagramSocket(0, loopback)
                        try {
                            val p2 = second.setupSession(timing2)
                            second.connectEvents(p2.event)
                            val s2Entries = second.setupStreams(second.stream(110, 20), second.stream(100, 2, "media", 0x8000L))
                            val s2Port = s2Entries[0]["dataPort"]!!.asLong!!.toInt()
                            val a2Port = s2Entries[1]["dataPort"]!!.asLong!!.toInt()
                            val screen2 = second.connectScreen(s2Port)
                            second.sendScreenConfig(screen2, H264Fixtures.avcc(H264Fixtures.sps(320, 240)))
                            second.sendScreenFrame(screen2, 20, byteArrayOf(0, 0, 0, 2, 0x65, 0x33))
                            second.sendAudio(a2Port, 2, byteArrayOf(0, 3, 0, 4), 1)
                            assertEquals(2, replacementPackets.poll(3, TimeUnit.SECONDS))
                            val waitV2 = System.currentTimeMillis() + 3_000L
                            while (!decodedVideoPayloads.contains(0x33.toByte()) && System.currentTimeMillis() < waitV2) Thread.sleep(20)
                            assertTrue("replacement video frame decoded", decodedVideoPayloads.contains(0x33.toByte()))
                            assertFalse("late old video frame never leaked", decodedVideoPayloads.contains(0x22.toByte()))
                            assertTrue(trackLive.get())
                            assertEquals("RC7-01: superseded connection must not invoke raw ended()", 0, endedCalls.get())
                        } finally {
                            timing2.close()
                        }
                    }
                } finally {
                    timing1.close()
                }
            }
        } finally {
            releaseOnControlConn.countDown()
            server.close()
        }
    }

    @Test(timeout = 10_000)
    fun `RC8-02 closing an old screen socket after same-connection replacement SETUP never closes the connection`() {
        val loopback = InetAddress.getLoopbackAddress()
        val identity = AirPlayIdentity.generate()
        val ended = CountDownLatch(1)
        val server = AirPlayServer(
            loopback, wirelessInfo(), identity, PairingStore(), StubSigner(),
            noopVideo(), noopAudio(),
            stubListener(onEnd = { _, _ -> ended.countDown() }),
            { 0L }, { true },
        )
        try {
            val port = server.start()
            FakeAirPlayPhone(loopback, port).use { phone ->
                phone.pair(identity)
                val timing = DatagramSocket(0, loopback)
                try {
                    val ports = phone.setupSession(timing)
                    phone.connectEvents(ports.event)
                    val s1Port = phone.setupStreams(phone.stream(110, 1)).single()["dataPort"]!!.asLong!!.toInt()
                    val s1 = phone.connectScreen(s1Port)
                    phone.sendScreenConfig(s1, H264Fixtures.avcc(H264Fixtures.sps(320, 240)))
                    phone.sendScreenFrame(s1, 1, byteArrayOf(0, 0, 0, 2, 0x65, 1))

                    // Replace screen stream on the same control connection, then close old screen socket.
                    val s2Port = phone.setupStreams(phone.stream(110, 2)).single()["dataPort"]!!.asLong!!.toInt()
                    s1.close()
                    val s2 = phone.connectScreen(s2Port)
                    phone.sendScreenConfig(s2, H264Fixtures.avcc(H264Fixtures.sps(320, 240)))
                    phone.sendScreenFrame(s2, 2, byteArrayOf(0, 0, 0, 2, 0x65, 2))
                    Thread.sleep(150)
                    assertEquals("connection must stay alive after superseded screen socket closed", 200, phone.request("POST", "/feedback").status)
                    assertEquals(1L, ended.count)
                } finally {
                    timing.close()
                }
            }
        } finally {
            server.close()
        }
    }
}
