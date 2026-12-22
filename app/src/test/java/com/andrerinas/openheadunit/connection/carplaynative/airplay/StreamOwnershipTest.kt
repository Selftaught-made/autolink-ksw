// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.connection.carplaynative.airplay

import com.andrerinas.openheadunit.aap.protocol.Channel
import com.andrerinas.openheadunit.connection.carplaybox.BoxAudioSink
import com.andrerinas.openheadunit.connection.carplaybox.BoxVideoSink
import com.andrerinas.openheadunit.connection.carplaybox.CarPlayBoxAudioFormat
import com.andrerinas.openheadunit.connection.carplaynative.codec.BinaryPlist
import com.andrerinas.openheadunit.connection.carplaynative.codec.PlistValue
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R4-04, R4-05, R4-06, R4-07, R4-16: the real server, stream receivers and channel table, with a phone on the loopback
 * address and sinks that can hang like a driver: deaf to interrupts, past every close's bounded wait.
 */
class StreamOwnershipTest {

    /** A driver that hangs until [release], whatever interrupts it. */
    private class Hang {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        fun hang() {
            entered.countDown()
            while (true) try { if (release.await(10, TimeUnit.SECONDS)) return } catch (_: InterruptedException) {}
        }
    }

    private class Audio : BoxAudioSink {
        val configured = CopyOnWriteArrayList<Pair<Int, CarPlayBoxAudioFormat.Format>>()
        val written = CopyOnWriteArrayList<List<Byte>>()
        val ended = CopyOnWriteArrayList<Int>()
        @Volatile var hangConfigure: Hang? = null
        @Volatile var failConfigure = 0
        override fun open() = Unit
        override fun close() = Unit
        override fun configure(channel: Int, format: CarPlayBoxAudioFormat.Format) {
            hangConfigure?.let { hangConfigure = null; it.hang() }
            if (failConfigure > 0) { failConfigure--; throw IllegalStateException("the player did not start") }
            configured.add(channel to format)
        }
        override fun write(channel: Int, buf: ByteArray, off: Int, len: Int) { written.add(buf.copyOfRange(off, off + len).toList()) }
        override fun ended(channel: Int) { ended.add(channel) }
    }

    private class Video : BoxVideoSink {
        val decoded = CopyOnWriteArrayList<List<Byte>>()
        @Volatile var hang: Hang? = null
        override fun decode(buf: ByteArray, off: Int, len: Int) {
            decoded.add(buf.copyOfRange(off, off + len).toList())
            hang?.let { hang = null; it.hang() }
        }
        override fun hookKeyframeRequests(request: (String) -> Unit) = Unit
        override fun unhookKeyframeRequests() = Unit
        override fun stop(reason: String) = Unit
    }

    private class Events : AirPlayServer.Listener {
        val sizes = CopyOnWriteArrayList<Pair<Int, Int>>()
        val streaming = java.util.concurrent.atomic.AtomicInteger()
        override fun onControlConnection(peer: String) = Unit
        override fun onVideoSize(width: Int, height: Int) { sizes.add(width to height) }
        override fun onStreaming() { streaming.incrementAndGet() }
        override fun onEnded(reason: String) = Unit
        override fun onEndedBeforeSetup(reason: String) = Unit
    }

    private val loopback: InetAddress = InetAddress.getLoopbackAddress()
    private val identity = AirPlayIdentity.generate()
    private val audio = Audio()
    private val video = Video()
    private val events = Events()
    private val log = LogCapture()
    private val toClose = ArrayList<AutoCloseable>()
    private val hangs = ArrayList<Hang>()
    private var port = 0

    private fun info() = InfoPlist.Config(
        deviceName = "OHU", deviceId = "02:00:00:00:00:02", btMac = "02:00:00:00:00:02", sourceVersion = "1.0",
        model = "OHU", manufacturer = "OHU", hevc = false,
        main = InfoPlist.Display(1280, 720, viewArea = InfoPlist.Insets()),
        entertainmentSampleRate = 48000, disableAudioOutput = false, oemLabel = "OHU", rightHandDrive = false,
        appearanceSetting = 1, offerMainHighMedia = false, offerOpus = false,
    )

    private fun server(voice: ((AirPlayAudioRouting.Format, Int) -> com.andrerinas.openheadunit.connection.carplaynative.ksw.VoiceDecoder)? = null): AirPlayServer {
        val made = if (voice == null) {
            AirPlayServer(loopback, info(), identity, PairingStore(), StubSigner(), video, audio, events, { 0L }, { true })
        } else {
            AirPlayServer(loopback, info(), identity, PairingStore(), StubSigner(), video, audio, events, { 0L }, { true }, voiceDecoder = voice)
        }
        toClose.add(made)
        port = made.start()
        return made
    }

    private fun session(): FakeAirPlayPhone {
        val p = FakeAirPlayPhone(loopback, port).also { toClose.add(it) }
        p.pair(identity)
        assertEquals(200, p.authSetup().status)
        val timing = DatagramSocket(0, loopback).also { toClose.add(it) }
        val ports = p.setupSession(timing)
        p.connectEvents(ports.event)
        assertTrue(awaitTrue { log.count("event channel open") >= 1 })
        return p
    }

    private fun hang(): Hang = Hang().also { hangs += it }

    private fun teardown(p: FakeAirPlayPhone, type: Long) {
        val one = BinaryPlist.encode(PlistValue.dict("streams" to PlistValue.Items(listOf(p.stream(type, null)))))
        assertEquals(200, p.request("TEARDOWN", "/s", one, RtspRoutes.CONTENT_PLIST).status)
    }

    @After fun tearDown() {
        hangs.forEach { it.release.countDown() }
        toClose.asReversed().forEach { runCatching { it.close() } }
        log.close()
    }

    @Test(timeout = 20_000)
    fun `R4-05 a stream replaced in its connection while its configure hangs past the close never writes, and does not end the new one`() {
        server()
        val p = session()
        val first = p.setupStreams(p.stream(102, 21, "media", 0x40_0000)).single()
        val stuck = hang()
        audio.hangConfigure = stuck
        p.sendAudio(first["dataPort"]!!.asLong!!.toInt(), 21, byteArrayOf(1, 1, 1, 1))
        assertTrue(stuck.entered.await(5, TimeUnit.SECONDS))
        // The close of the old stream waits its bounded time and goes on; the old thread still hangs in the driver.
        teardown(p, 102)
        val second = p.setupStreams(p.stream(102, 22, "media", 0x40_0000)).single()
        p.sendAudio(second["dataPort"]!!.asLong!!.toInt(), 22, byteArrayOf(2, 2, 2, 2))
        Thread.sleep(1_200)
        assertTrue("nothing is written while the old configure holds the channel", audio.written.isEmpty())
        stuck.release.countDown()
        assertTrue(awaitTrue { audio.written.isNotEmpty() })
        Thread.sleep(200)
        assertEquals("only the new stream's packet", listOf(listOf<Byte>(2, 2, 2, 2)), audio.written.toList())
        // The old stream's own end may free the channel before the new one's first packet (then that packet configures it
        // again), never after: an end of the old one never stops what the new one plays.
        val endedBefore = audio.ended.size
        p.sendAudio(second["dataPort"]!!.asLong!!.toInt(), 22, byteArrayOf(9, 9, 9, 9), 2)
        assertTrue(awaitTrue { audio.written.size == 2 })
        Thread.sleep(200)
        assertEquals(endedBefore, audio.ended.size)
        if (endedBefore > 0) assertEquals("freed first, so configured again", 2, audio.configured.size)
    }

    @Test(timeout = 20_000)
    fun `R4-04 a stream of a closed connection that resumes after the bounded close writes nothing into the next connection`() {
        val server = server()
        val p = session()
        val first = p.setupStreams(p.stream(102, 31, "media", 0x40_0000)).single()
        val stuck = hang()
        audio.hangConfigure = stuck
        p.sendAudio(first["dataPort"]!!.asLong!!.toInt(), 31, byteArrayOf(3, 3, 3, 3))
        assertTrue(stuck.entered.await(5, TimeUnit.SECONDS))
        server.disconnectCurrent("test")
        val q = session()
        val next = q.setupStreams(q.stream(102, 32, "media", 0x40_0000)).single()
        stuck.release.countDown()
        Thread.sleep(300)
        q.sendAudio(next["dataPort"]!!.asLong!!.toInt(), 32, byteArrayOf(4, 4, 4, 4))
        assertTrue(awaitTrue { audio.written.isNotEmpty() })
        Thread.sleep(200)
        assertEquals(listOf(listOf<Byte>(4, 4, 4, 4)), audio.written.toList())
        assertTrue(audio.ended.isEmpty())
    }

    @Test(timeout = 20_000)
    fun `R4-07 a configure that failed is not taken for done, is tried again after the pause, and the next packet plays`() {
        server()
        val p = session()
        val s = p.setupStreams(p.stream(102, 41, "media", 0x40_0000)).single()
        val data = s["dataPort"]!!.asLong!!.toInt()
        audio.failConfigure = 1
        p.sendAudio(data, 41, byteArrayOf(5, 5), 1)
        assertTrue(awaitTrue { log.count("did not play") == 1 })
        p.sendAudio(data, 41, byteArrayOf(6, 6), 2)
        Thread.sleep(100)
        assertTrue("within the pause after a failure nothing is written", audio.written.isEmpty())
        Thread.sleep(AudioChannelFormats.RETRY_MS)
        p.sendAudio(data, 41, byteArrayOf(7, 7), 3)
        assertTrue(awaitTrue { audio.written.isNotEmpty() })
        assertEquals(listOf(listOf<Byte>(7, 7)), audio.written.toList())
        assertEquals(1, audio.configured.size)
    }

    @Test(timeout = 20_000)
    fun `R4-07 a voice decoder whose close throws still lets its channel go`() {
        val voice = object : com.andrerinas.openheadunit.connection.carplaynative.ksw.VoiceDecoder {
            override val sampleRate = 24_000
            override val channels = 1
            override fun decode(packet: ByteArray) = packet
            override fun close() = throw IllegalStateException("codec gone")
        }
        server { _, _ -> voice }
        val p = session()
        val call = p.setupStreams(p.stream(100, 51, "telephony", 1L shl 27)).single()
        p.sendAudio(call["dataPort"]!!.asLong!!.toInt(), 51, byteArrayOf(8, 8))
        assertTrue(awaitTrue { audio.written.isNotEmpty() })
        teardown(p, 100)
        assertTrue(awaitTrue { audio.ended == listOf(Channel.ID_AU2) })
        assertEquals(1, log.count("did not close"))
    }

    @Test(timeout = 20_000)
    fun `R4-06 a screen stream replaced while its decode hangs tells no size and no first frame, and the new one does`() {
        server()
        val p = session()
        val first = p.setupStreams(p.stream(110, 61)).single()
        val screen = p.connectScreen(first["dataPort"]!!.asLong!!.toInt())
        val stuck = hang()
        video.hang = stuck
        p.sendScreenConfig(screen, H264Fixtures.avcc(H264Fixtures.sps(320, 240)))
        assertTrue(stuck.entered.await(5, TimeUnit.SECONDS))
        val second = p.setupStreams(p.stream(110, 62)).single()
        stuck.release.countDown()
        Thread.sleep(300)
        assertTrue("the old stream told nothing after it was replaced", events.sizes.isEmpty())
        assertEquals("only what was in the decoder already", 1, video.decoded.size)
        val next = p.connectScreen(second["dataPort"]!!.asLong!!.toInt())
        p.sendScreenConfig(next, H264Fixtures.avcc(H264Fixtures.sps(640, 480)))
        p.sendScreenFrame(next, 62, byteArrayOf(0, 0, 0, 2, 0x65, 1))
        assertTrue(awaitTrue { events.streaming.get() == 1 })
        assertEquals(listOf(640 to 480), events.sizes.toList())
        assertEquals(3, video.decoded.size)
    }

    @Test(timeout = 10_000)
    fun `R4-16 a parent group with a child whose thread hangs is not retired until the child is`() {
        val parent = Resources()
        val child = parent.child()
        val stuck = hang()
        child.spawn("carplay-test-child") { stuck.hang() }
        assertTrue(stuck.entered.await(5, TimeUnit.SECONDS))
        val t = System.nanoTime()
        parent.close()
        assertTrue("the close is bounded", System.nanoTime() - t < TimeUnit.SECONDS.toNanos(5))
        assertTrue(parent.isShut)
        assertFalse("not retired while a child's thread still runs", parent.isRetired)
        assertFalse(child.isRetired)
        assertEquals("the child is still held", 1, parent.held().first)
        stuck.release.countDown()
        assertTrue(awaitTrue { child.isRetired && parent.isRetired })
        assertEquals(0, parent.held().first)
        parent.close()
        assertTrue("a second close changes nothing", parent.isRetired)
    }

    @Test(timeout = 10_000)
    fun `R4-04 a close from an interrupted thread is still bounded and shuts the group`() {
        val group = Resources()
        val inside = CountDownLatch(1)
        val stuck = hang()
        val user = Thread { group.whileOpen { inside.countDown(); stuck.hang() } }.apply { start() }
        assertTrue(inside.await(5, TimeUnit.SECONDS))
        Thread.currentThread().interrupt()
        val t = System.nanoTime()
        group.close()
        assertTrue(Thread.interrupted())
        assertTrue(System.nanoTime() - t < TimeUnit.SECONDS.toNanos(2))
        assertTrue(group.isShut)
        assertEquals("nothing runs after the close", null, group.whileOpen { 1 })
        stuck.release.countDown()
        user.join(2_000)
    }
}
