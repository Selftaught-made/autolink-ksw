// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.connection.carplaynative.airplay

import com.andrerinas.openheadunit.connection.carplaybox.BoxAudioSink
import com.andrerinas.openheadunit.connection.carplaybox.BoxVideoSink
import com.andrerinas.openheadunit.connection.carplaybox.CarPlayBoxAudioFormat
import com.andrerinas.openheadunit.connection.carplaynative.ksw.KswReverseCameraHack
import com.andrerinas.openheadunit.connection.carplaynative.ksw.MicrophonePackets
import com.andrerinas.openheadunit.connection.carplaynative.ksw.ZjSharedStream
import com.andrerinas.openheadunit.device.ReverseCameraHold
import com.andrerinas.openheadunit.device.TengshiReverseSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class CarPlayHardeningTest {

    private fun testInfo() = InfoPlist.Config(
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

    @Test(timeout = 10_000)
    fun `unauthenticated AirPlay client cannot displace an active authenticated session`() {
        val loopback = InetAddress.getLoopbackAddress()
        val identity = AirPlayIdentity.generate()
        val pairings = PairingStore()
        val accepted = AtomicInteger()
        val ended = AtomicInteger()
        val video = object : BoxVideoSink {
            override fun decode(buf: ByteArray, off: Int, len: Int) = Unit
            override fun hookKeyframeRequests(request: (String) -> Unit) = Unit
            override fun unhookKeyframeRequests() = Unit
            override fun stop(reason: String) = Unit
        }
        val audio = object : BoxAudioSink {
            override fun open() = Unit
            override fun configure(channel: Int, format: CarPlayBoxAudioFormat.Format) = Unit
            override fun write(channel: Int, buf: ByteArray, off: Int, len: Int) = Unit
            override fun close() = Unit
        }
        val listener = object : AirPlayServer.Listener {
            override fun onControlConnectionAccepted(peer: String, connection: Int): Boolean {
                accepted.incrementAndGet()
                return true
            }
            override fun onControlConnection(peer: String) = Unit
            override fun onVideoSize(width: Int, height: Int) = Unit
            override fun onStreaming() = Unit
            override fun onEnded(reason: String) { ended.incrementAndGet() }
            override fun onEndedBeforeSetup(reason: String) = Unit
        }
        val server = AirPlayServer(loopback, testInfo(), identity, pairings, StubSigner(), video, audio, listener, { 0L }, { true })
        try {
            val port = server.start()
            FakeAirPlayPhone(loopback, port).use { phone ->
                phone.pair(identity)
                assertEquals(200, phone.authSetup().status)
                assertEquals(1, accepted.get())

                // Connect an unauthenticated TCP intruder and close it without completing pair-verify.
                Socket(loopback, port).use { intruder ->
                    intruder.getOutputStream().write("GET /info RTSP/1.0\r\nCSeq: 1\r\n\r\n".toByteArray())
                    intruder.getOutputStream().flush()
                    Thread.sleep(100)
                }

                // Active authenticated session must still respond normally and must not have been displaced.
                assertEquals(1, accepted.get())
                assertEquals(0, ended.get())
                assertEquals(200, phone.request("GET", "/info").status)
            }
        } finally {
            server.close()
        }
    }

    @Test
    fun `MicrophonePackets with shared counter never reuses nonces across stream re-SETUP`() {
        val key = ByteArray(32) { it.toByte() }
        val counter = AtomicLong(0L)
        val first = MicrophonePackets(key, 100, 480, counter)
        val p0 = first.seal(byteArrayOf(1, 2, 3, 4), 0L)
        val p1 = first.seal(byteArrayOf(5, 6, 7, 8), 480L)

        // Simulate re-SETUP reusing the same streamConnectionID under the same shared secret.
        val second = MicrophonePackets(key, 100, 480, counter)
        val p2 = second.seal(byteArrayOf(1, 2, 3, 4), 0L)

        val nonce0 = p0.copyOfRange(p0.size - 8, p0.size).toList()
        val nonce1 = p1.copyOfRange(p1.size - 8, p1.size).toList()
        val nonce2 = p2.copyOfRange(p2.size - 8, p2.size).toList()
        assertNotEquals(nonce0, nonce1)
        assertNotEquals(nonce0, nonce2)
        assertNotEquals(nonce1, nonce2)
    }

    @Test
    fun `AudioChannelFormats releaseAll retires every owned channel`() {
        val formats = AudioChannelFormats()
        val released = CopyOnWriteArrayList<Int>()
        formats.needsConfigure(6, CarPlayBoxAudioFormat.Format(48_000, 2, isAac = true), owner = Any())
        formats.needsConfigure(8, CarPlayBoxAudioFormat.Format(48_000, 1), owner = Any())

        formats.releaseAll { released += it }
        assertEquals(setOf(6, 8), released.toSet())
        assertTrue(formats.needsConfigure(6, CarPlayBoxAudioFormat.Format(48_000, 2, isAac = true), owner = Any()))
    }

    @Test(timeout = 5_000)
    fun `ZjSharedStream close is idempotent and ended stream refuses new leases`() {
        val feed = PipedOutputStream()
        val closes = AtomicInteger()
        val stream = ZjSharedStream(PipedInputStream(feed), ByteArrayOutputStream()) {
            closes.incrementAndGet()
            feed.close()
        }
        stream.close()
        stream.close()
        assertEquals(1, closes.get())
        assertNull(stream.tryLease(waitMs = 50))
    }

    @Test
    fun `KswReverseCameraHack disarms and replays owed raises on incompatible firmware response`() {
        val hold = ReverseCameraHold()
        var reading: ((Int?, Long) -> Unit)? = null
        var stopped = false
        val replayed = CopyOnWriteArrayList<Pair<ReverseCameraHold.Owed, String>>()
        hold.onRaiseOwed = { owed, cause -> replayed += owed to cause }

        val hack = KswReverseCameraHack(
            source = object : TengshiReverseSource {
                override fun start(onReading: (Int?, Long) -> Unit) { reading = onReading }
                override fun stop() { stopped = true }
                override fun askStockScreen() = Unit
            },
            hold = hold,
            incompatible = { false },
            clock = { 10_000L },
        )
        hack.start()
        assertTrue(hold.holds(10_000L))
        hold.markOwed(opensProjection = true)

        // Out-of-range value from a mismatched Binder transaction code triggers fail-open disarm.
        reading!!(42, 10_250L)
        assertTrue(stopped)
        assertFalse(hold.holds(10_250L))
        assertEquals(listOf(ReverseCameraHold.Owed.PROJECTION to "reverse status incompatible"), replayed)
    }

    @Test
    fun `KSW info plist retains telephony, media, and speechRecognition capabilities for iOS audio registration`() {
        val product = com.andrerinas.openheadunit.connection.carplaynative.CarPlayNativeProduct(
            "Open Headunit", "OpenHeadunit1,1", "Open Headunit", "4.2.1", "1.0"
        )
        val config = com.andrerinas.openheadunit.connection.carplaynative.CarPlayNativeInfo.config(
            product = product,
            deviceId = "AA:BB:CC:DD:EE:FF",
            displayWidth = 1920,
            displayHeight = 720,
            densityDpi = 160,
            options = com.andrerinas.openheadunit.connection.carplaynative.CarPlayNativeOptions(),
            wireless = true,
            offerOpus = true,
            overKswModule = true,
        )
        val decoded = com.andrerinas.openheadunit.connection.carplaynative.codec.BinaryPlist.decode(
            com.andrerinas.openheadunit.connection.carplaynative.ksw.KswAudioProfile.encode(config, pcmSupported = true)
        ) as com.andrerinas.openheadunit.connection.carplaynative.codec.PlistValue.Dict

        val formats = decoded["audioFormats"]!!.asItems!!.map { (it as com.andrerinas.openheadunit.connection.carplaynative.codec.PlistValue.Dict)["audioType"]?.asText }
        assertTrue("telephony format must remain in /info for iOS audio eligibility", "telephony" in formats)
        assertTrue("music media format must remain", "media" in formats)
        assertTrue("Siri speechRecognition format must remain", "speechRecognition" in formats)
    }

    @Test
    fun `KSW wireless CarPlay with Audio Sink off omits audio output while keeping kswModule handoff and modes`() {
        val product = com.andrerinas.openheadunit.connection.carplaynative.CarPlayNativeProduct(
            "Open Headunit", "OpenHeadunit1,1", "Open Headunit", "4.2.1", "1.0"
        )
        val config = com.andrerinas.openheadunit.connection.carplaynative.CarPlayNativeInfo.config(
            product = product,
            deviceId = "AA:BB:CC:DD:EE:FF",
            displayWidth = 1920,
            displayHeight = 720,
            densityDpi = 160,
            options = com.andrerinas.openheadunit.connection.carplaynative.CarPlayNativeOptions(disableAudioOutput = true),
            wireless = true,
            offerOpus = true,
            overKswModule = true,
        )
        assertTrue("kswModule stays enabled for BT bootstrap handoff", config.kswModule)
        assertFalse("kswMainMedia is off when audio sink is disabled", config.kswMainMedia)
        assertTrue("disableAudioOutput is set", config.disableAudioOutput)
        val info = InfoPlist.build(config)
        assertNull("audioFormats must be omitted when audio sink is off", info["audioFormats"])
        assertNull("audioLatencies must be omitted when audio sink is off", info["audioLatencies"])
        // ModuleHandoff with requireCallState=false still claims bootstrap once screen=PHONE even if modesChanged omits appStates.
        val handoff = com.andrerinas.openheadunit.connection.carplaynative.ksw.ModuleHandoff(requireCallState = false) {}
        val screen = Any()
        handoff.frame(screen)
        handoff.command("disableBluetooth", null)
        handoff.command(
            "modesChanged",
            com.andrerinas.openheadunit.connection.carplaynative.codec.PlistValue.dict(
                "resources" to com.andrerinas.openheadunit.connection.carplaynative.codec.PlistValue.Items(
                    listOf(
                        com.andrerinas.openheadunit.connection.carplaynative.codec.PlistValue.dict(
                            "resourceID" to com.andrerinas.openheadunit.connection.carplaynative.codec.PlistValue.Integer(1),
                            "entity" to com.andrerinas.openheadunit.connection.carplaynative.codec.PlistValue.Integer(1),
                        )
                    )
                )
            ),
        )
        assertTrue("audio-disabled KSW session must still complete BT bootstrap handoff", handoff.claim(eventReady = true, screen = screen))
    }

    @Test
    fun `AdbProtocol rejects oversized, negative, and bad-magic frames before allocating payload`() {
        fun header(cmd: Int, len: Int, magic: Int = cmd.inv()): ByteArray =
            java.nio.ByteBuffer.allocate(24).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                .putInt(cmd).putInt(0).putInt(0).putInt(len).putInt(0).putInt(magic).array()

        // Oversized payload (> MAX_PAYLOAD_LENGTH) must throw IOException without OOM.
        val oversized = header(com.andrerinas.openheadunit.utils.adb.AdbProtocol.CMD_WRTE, Int.MAX_VALUE)
        try {
            com.andrerinas.openheadunit.utils.adb.AdbProtocol.AdbMessage.parseAdbMessage(java.io.ByteArrayInputStream(oversized))
            throw AssertionError("expected IOException for oversized ADB payload")
        } catch (_: java.io.IOException) {
            // expected
        }

        // Negative payload length must throw IOException.
        val negative = header(com.andrerinas.openheadunit.utils.adb.AdbProtocol.CMD_WRTE, -1)
        try {
            com.andrerinas.openheadunit.utils.adb.AdbProtocol.AdbMessage.parseAdbMessage(java.io.ByteArrayInputStream(negative))
            throw AssertionError("expected IOException for negative ADB payload")
        } catch (_: java.io.IOException) {
            // expected
        }

        // Bad magic must throw IOException before reading payload.
        val badMagic = header(com.andrerinas.openheadunit.utils.adb.AdbProtocol.CMD_WRTE, 16, magic = 0)
        try {
            com.andrerinas.openheadunit.utils.adb.AdbProtocol.AdbMessage.parseAdbMessage(java.io.ByteArrayInputStream(badMagic))
            throw AssertionError("expected IOException for bad ADB magic")
        } catch (_: java.io.IOException) {
            // expected
        }
    }

    @Test
    fun `JvmAirPlaySocketFactory TCP stream applies low-latency tuning cleanly`() {
        val factory = com.andrerinas.openheadunit.connection.carplaynative.net.JvmAirPlaySocketFactory(InetAddress.getLoopbackAddress())
        val server = factory.bindTcp(port = 0, backlog = 1)
        try {
            val client = Socket(InetAddress.getLoopbackAddress(), server.localPort)
            try {
                val accepted = server.accept()
                try {
                    accepted.configureLowLatency(512 * 1024)
                } finally {
                    accepted.close()
                }
            } finally {
                client.close()
            }
        } finally {
            server.close()
            factory.close()
        }
    }
}
