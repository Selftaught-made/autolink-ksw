// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.connection.carplaynative.wireless

import com.andrerinas.openheadunit.connection.carplaybox.BoxAudioSink
import com.andrerinas.openheadunit.connection.carplaybox.BoxVideoSink
import com.andrerinas.openheadunit.connection.carplaybox.CarPlayBoxAudioFormat
import com.andrerinas.openheadunit.connection.carplaynative.BoxGate
import com.andrerinas.openheadunit.connection.carplaynative.airplay.AirPlayIdentity
import com.andrerinas.openheadunit.connection.carplaynative.airplay.AirPlayServer
import com.andrerinas.openheadunit.connection.carplaynative.airplay.FakeAirPlayPhone
import com.andrerinas.openheadunit.connection.carplaynative.airplay.InfoPlist
import com.andrerinas.openheadunit.connection.carplaynative.airplay.LogCapture
import com.andrerinas.openheadunit.connection.carplaynative.airplay.PairingStore
import com.andrerinas.openheadunit.connection.carplaynative.airplay.StubSigner
import com.andrerinas.openheadunit.connection.carplaynative.airplay.awaitTrue
import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R4-01, R4-02, R4-03: the production [SessionListener], [SessionSlot] and [MediaClaim] behind a real [AirPlayServer],
 * with phones on the loopback address. The wireless manager builds its listener from these same parts.
 */
class SessionOwnershipTest {

    private class Gate : BoxGate {
        val begun = AtomicInteger()
        val ended = AtomicInteger()
        @Volatile var refuse = false
        override fun begin(what: String, aaSessionLive: Boolean) = if (refuse) false else { begun.incrementAndGet(); true }
        override fun end() { ended.incrementAndGet() }
        val owed: Int get() = begun.get() - ended.get()
    }

    private class Video : BoxVideoSink {
        @Volatile var hook: ((String) -> Unit)? = null
        val stopped = AtomicInteger()
        override fun decode(buf: ByteArray, off: Int, len: Int) = Unit
        override fun hookKeyframeRequests(request: (String) -> Unit) { hook = request }
        override fun unhookKeyframeRequests() { hook = null }
        override fun stop(reason: String) { stopped.incrementAndGet() }
    }

    private class Audio : BoxAudioSink {
        val opened = AtomicInteger()
        val closed = AtomicInteger()
        @Volatile var failOpen = 0
        override fun open() { if (failOpen > 0) { failOpen--; throw IllegalStateException("no audio session") }; opened.incrementAndGet() }
        val written = CopyOnWriteArrayList<List<Byte>>()
        val ended = CopyOnWriteArrayList<Int>()
        /** The next configure hangs in the "driver" until counted down, deaf to interrupts. */
        @Volatile var hangConfigure: CountDownLatch? = null
        val inConfigure = CountDownLatch(1)
        override fun configure(channel: Int, format: CarPlayBoxAudioFormat.Format) {
            hangConfigure?.let { h ->
                hangConfigure = null
                inConfigure.countDown()
                while (true) try { if (h.await(10, TimeUnit.SECONDS)) break } catch (_: InterruptedException) {}
            }
        }
        override fun write(channel: Int, buf: ByteArray, off: Int, len: Int) { written.add(buf.copyOfRange(off, off + len).toList()) }
        override fun ended(channel: Int) { ended.add(channel) }
        override fun close() { closed.incrementAndGet() }
    }

    /** What a session holds: its start's server, as the manager's Live does. */
    private class Live(val server: AirPlayServer?)

    private val loopback: InetAddress = InetAddress.getLoopbackAddress()
    private val identity = AirPlayIdentity.generate()
    private val gate = Gate()
    private val video = Video()
    private val audio = Audio()
    private val media = MediaClaim(gate, video, audio)
    private val owner = StartOwner()
    private val slot = SessionSlot<SessionKey, Live>(waitMs = 3_000)
    private val ends = CopyOnWriteArrayList<Pair<SessionKey, AirPlayServer?>>()
    private val sizes = CopyOnWriteArrayList<Pair<Int, Int>>()
    private val releases = AtomicInteger()
    private val declined = AtomicInteger()
    private val log = LogCapture()
    private val toClose = ArrayList<AutoCloseable>()

    private fun info() = InfoPlist.Config(
        deviceName = "OHU", deviceId = "02:00:00:00:00:02", btMac = "02:00:00:00:00:02", sourceVersion = "1.0",
        model = "OHU", manufacturer = "OHU", hevc = false,
        main = InfoPlist.Display(1280, 720, viewArea = InfoPlist.Insets()),
        entertainmentSampleRate = 48000, disableAudioOutput = false, oemLabel = "OHU", rightHandDrive = false,
        appearanceSetting = 1, offerMainHighMedia = false, offerOpus = false,
    )

    /** As the manager's endSession: the slot's end, then the teardown of what that session held, outside the lock. */
    private fun end(reason: String, which: (SessionKey) -> Boolean) {
        slot.end(which) { key, live ->
            ends += key to live.server
            runCatching { live.server?.disconnect(key.connection, reason) }
            media.close(reason)
        }
    }

    private fun listener(start: Int, open: (String, AirPlayServer?) -> Live? = { peer, server ->
        if (!media.open("wireless $peer", false) { server?.requestKeyframe(it) }) null else Live(server)
    }) = SessionListener(
        start = start, slot = slot, admits = { owner.isCurrent(start) }, open = open,
        bootstrap = { releases.incrementAndGet() }, declined = { declined.incrementAndGet() }, end = ::end, size = { w, h -> sizes += w to h },
    )

    @Test fun replacedAndEndedConnectionsCannotReleaseBluetooth() {
        val l = listener(owner.generation.get())
        assertTrue(l.onControlConnectionAccepted("peer", 1))
        assertTrue(l.onControlConnectionAccepted("peer", 2))
        l.onBootstrapComplete(1)
        assertEquals(0, releases.get())
        l.onBootstrapComplete(2)
        l.onEnded("closed", 2)
        l.onBootstrapComplete(2)
        assertEquals(1, releases.get())
    }

    /** As the manager's start: the listener knows its own server before the server accepts anything. */
    private fun serve(l: SessionListener<Live>): Pair<AirPlayServer, Int> {
        val server = AirPlayServer(loopback, info(), identity, PairingStore(), StubSigner(), video, audio, l, { 0L }, { true })
        l.server = server
        toClose.add(server)
        return server to server.start()
    }

    private fun phone(port: Int) = FakeAirPlayPhone(loopback, port).also { toClose.add(it) }

    @After fun tearDown() {
        toClose.asReversed().forEach { runCatching { it.close() } }
        log.close()
    }

    @Test(timeout = 20_000)
    fun `R4-01 three connections of one listener carry one session on, and no old connection's end or event touches it`() {
        val start = owner.generation.get()
        val l = listener(start)
        val (server, port) = serve(l)
        phone(port)
        assertTrue(awaitTrue { slot.start != null })
        val a = slot.start!!
        phone(port)
        assertTrue(awaitTrue { slot.start != a })
        val b = slot.start!!
        phone(port)
        assertTrue(awaitTrue { slot.start != b })
        val c = slot.start!!
        assertEquals(listOf(start, start, start), listOf(a.start, b.start, c.start))
        assertEquals("three connections, three keys", 3, setOf(a.connection, b.connection, c.connection).size)
        assertEquals("one session: the media was taken once", 1, gate.begun.get())
        assertEquals(1, audio.opened.get())
        Thread.sleep(300)
        assertTrue("the replaced connections' own ends ended nothing", ends.isEmpty())
        // Events that come late, after their connection was replaced: before or after SETUP, twice each.
        l.onEnded("late", a.connection)
        l.onEndedBeforeSetup("late", b.connection)
        l.onEnded("late", b.connection)
        l.onVideoSize(10, 10, a.connection)
        server.disconnect(a.connection, "old")
        assertTrue(ends.isEmpty())
        assertTrue(sizes.isEmpty())
        assertEquals(c, slot.start)
        assertEquals(0, video.stopped.get())
        l.onVideoSize(800, 480, c.connection)
        assertEquals(listOf(800 to 480), sizes.toList())
        // The live connection's own end ends it, once.
        l.onEndedBeforeSetup("gone", c.connection)
        l.onEnded("gone", c.connection)
        assertEquals(listOf(c to server), ends.toList())
        assertNull(slot.start)
        assertEquals(0, gate.owed)
        assertEquals(1, audio.closed.get())
        assertEquals(1, video.stopped.get())
        assertNull(video.hook)
    }

    @Test(timeout = 20_000)
    fun `R4-02 a stop while a connection is admitted waits for it, and the teardown takes that start's own server, never the next one's`() {
        val first = owner.generation.get()
        val inOpen = CountDownLatch(1)
        val letGo = CountDownLatch(1)
        val l1 = listener(first) { peer, server ->
            inOpen.countDown()
            letGo.await(5, TimeUnit.SECONDS)
            if (!media.open("wireless $peer", false) {}) null else Live(server)
        }
        val (server1, port1) = serve(l1)
        phone(port1)
        assertTrue(inOpen.await(5, TimeUnit.SECONDS))
        // The stop and the next start's server, while the first one's open is under way.
        owner.stop()
        val second = owner.generation.get()
        val l2 = listener(second)
        val (server2, port2) = serve(l2)
        val stopping = Thread { end("stopped") { it.start != owner.generation.get() } }.apply { start() }
        stopping.join(200)
        assertTrue("the stop waits for the open under way", stopping.isAlive)
        letGo.countDown()
        stopping.join(5_000)
        assertEquals(1, ends.size)
        assertSame("the first start's teardown took its own server", server1, ends.single().second)
        assertEquals(0, gate.owed)
        phone(port2)
        assertTrue(awaitTrue { slot.start?.start == second })
        assertEquals(1, gate.owed)
        assertFalse("the first server's events are refused now", l1.onControlConnectionAccepted("x", 99))
        end("done") { true }
        assertSame(server2, ends.last().second)
    }

    @Test(timeout = 20_000)
    fun `R4-03 an open that fails half way owes nothing and leaves no session, and the next connection opens one`() {
        val start = owner.generation.get()
        val (_, port) = serve(listener(start))
        audio.failOpen = 1
        val refused = phone(port)
        assertTrue(awaitTrue { log.count("failed to open") == 1 })
        assertTrue("the refused phone's connection was closed", awaitTrue { refused.isClosedByServer() })
        assertNull(slot.start)
        assertEquals("the gate it took was given back", 0, gate.owed)
        assertNull("the hooks it set were taken off", video.hook)
        assertEquals(1, audio.closed.get())
        phone(port)
        assertTrue(awaitTrue { slot.start != null })
        assertEquals(1, gate.owed)
        assertEquals(1, audio.opened.get())
    }

    @Test(timeout = 20_000)
    fun `R4-03 a gate that refuses declines without a session or a debt, and the accept loop goes on`() {
        val start = owner.generation.get()
        val (_, port) = serve(listener(start))
        gate.refuse = true
        phone(port)
        assertTrue(awaitTrue { declined.get() == 1 })
        assertNull(slot.start)
        assertEquals(0, gate.owed)
        gate.refuse = false
        phone(port)
        assertTrue(awaitTrue { slot.start != null })
    }

    @Test
    fun `R4-02 a start that failed is retired, so a retry never reuses its number`() {
        val running = java.util.concurrent.atomic.AtomicBoolean()
        val first = owner.admitStart(running)!!
        // As the manager's failed(): no identity, no Wi-Fi, a shutDown.
        owner.retire(first) { running.set(false) }
        val retry = owner.admitStart(running)!!
        assertTrue(retry != first)
        assertFalse(owner.isCurrent(first))
        var byUser = true
        assertEquals(null, owner.admitStart(running) { byUser = false })
        assertTrue("a refused admission changes no flag", byUser)
        owner.retire(retry) { running.set(false) }
        assertTrue(owner.admitStart(running) { byUser = false } != null)
        assertFalse("an admission clears the user's stop in the same step", byUser)
    }

    /** A phone that pairs and sets up its session over its own control connection, as the streams need. */
    private fun streamingPhone(port: Int): FakeAirPlayPhone {
        val p = phone(port)
        p.pair(identity)
        assertEquals(200, p.authSetup().status)
        val timing = java.net.DatagramSocket(0, loopback).also { toClose.add(it) }
        p.connectEvents(p.setupSession(timing).event)
        return p
    }

    @Test(timeout = 25_000)
    fun `R5-4 a reconnection that keeps the session keeps the old connection's audio out of its replacement`() {
        val start = owner.generation.get()
        val l = listener(start)
        val (_, port) = serve(l)
        val a = streamingPhone(port)
        assertTrue(awaitTrue { slot.start != null })
        val keyA = slot.start!!
        val sa = a.setupStreams(a.stream(102, 61, "media", 0x40_0000)).single()
        val stuck = CountDownLatch(1)
        audio.hangConfigure = stuck
        a.sendAudio(sa["dataPort"]!!.asLong!!.toInt(), 61, byteArrayOf(1, 1, 1, 1))
        assertTrue(audio.inConfigure.await(5, TimeUnit.SECONDS))
        // The same iPhone comes back over a new control connection of the same start: one session, kept.
        val b = streamingPhone(port)
        assertTrue(awaitTrue { slot.start.let { it != null && it != keyA } })
        assertEquals("the media was taken once: the session was kept", 1, gate.begun.get())
        assertEquals(1, audio.opened.get())
        val sb = b.setupStreams(b.stream(102, 62, "media", 0x40_0000)).single()
        // The old connection's stream comes out of the driver after its connection was replaced and closed.
        stuck.countDown()
        Thread.sleep(300)
        b.sendAudio(sb["dataPort"]!!.asLong!!.toInt(), 62, byteArrayOf(2, 2, 2, 2))
        assertTrue(awaitTrue { audio.written.isNotEmpty() })
        Thread.sleep(200)
        assertEquals("only the new connection's packet", listOf(listOf<Byte>(2, 2, 2, 2)), audio.written.toList())
        // The old stream's end may free the channel before the new stream's first packet, never after it.
        val endedBefore = audio.ended.size
        b.sendAudio(sb["dataPort"]!!.asLong!!.toInt(), 62, byteArrayOf(3, 3, 3, 3), 2)
        assertTrue(awaitTrue { audio.written.size == 2 })
        Thread.sleep(200)
        assertEquals(endedBefore, audio.ended.size)
        assertTrue("the old connection's end ended nothing", ends.isEmpty())
        assertEquals(0, gate.ended.get())
    }
}
