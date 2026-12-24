// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.connection.carplaynative.ksw

import com.andrerinas.openheadunit.connection.carplaynative.iap2.Iap2Link
import com.andrerinas.openheadunit.connection.carplaynative.iap2.Iap2LinkFrame
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.ArrayDeque
import java.util.concurrent.LinkedBlockingQueue

class ZjModuleRouterTest {
    private class Control : ZjControlPort {
        val incoming = ArrayDeque<ByteArray>()
        val sent = StringBuilder()
        var gone = false
        var closed = false
        override fun read(timeoutMs: Int) = if (gone) null else incoming.poll() ?: ByteArray(0)
        /** The phone that is on the module: like the real one, it is announced again after AT#IR. */
        var present: String? = null
        override fun write(bytes: ByteArray): Boolean {
            sent.append(String(bytes))
            if (String(bytes).contains("AT#IR")) present?.let(::say)
            return true
        }
        override fun close() { closed = true }
        fun say(text: String) { incoming.add(text.toByteArray()) }
    }

    /** The module's end of the data socket. */
    private class Socket {
        private val fromPhone = LinkedBlockingQueue<ByteArray>()
        val toPhone = ByteArrayOutputStream()
        var closed = false
        val stream = ZjSharedStream(object : InputStream() {
            override fun read() = throw UnsupportedOperationException()
            override fun read(b: ByteArray, off: Int, len: Int): Int =
                fromPhone.take().let { ByteArrayInputStream(it).read(b, off, len) }
        }, toPhone) { closed = true; hangUp() }

        fun say(bytes: ByteArray) { fromPhone.add(bytes) }
        /** The phone sends something, and it has arrived. */
        fun talk() {
            val before = stream.received
            say(byteArrayOf(8))
            val until = System.nanoTime() + 2_000_000_000
            while (stream.received == before && System.nanoTime() < until) Thread.sleep(1)
        }
        fun hangUp() { fromPhone.add(ByteArray(0)) }
        fun awaitEnd() { val until = System.nanoTime() + 2_000_000_000; while (!stream.ended && System.nanoTime() < until) Thread.sleep(5) }
    }

    private val log = ArrayList<String>()
    private val controls = ArrayList<Control>()
    private val sockets = ArrayList<Socket>()
    private val aa = ArrayList<ZjSharedStream.Lease>()
    private val carPlay = ArrayList<Pair<ZjSharedStream.Lease, String>>()
    private var controlAvailable = true
    private var dataAvailable = true
    private var mayArm = true
    private var wanted = true
    private var aaWanted = true
    private var aaLive = false
    private var cpLive = false
    private var iphonesTold = 0
    /** What the router gave up, and whether a newer socket was open by then. */
    private val retired = ArrayList<Pair<ZjSharedStream, Boolean>>()
    private var now = 100_000L

    private val routers = ArrayList<ZjModuleRouter>()

    private fun router(control: () -> ZjControlPort?, data: () -> ZjSharedStream?) = ZjModuleRouter(
        control, data, { mayArm }, { wanted }, { aa += it }, { lease, address -> carPlay += lease to address }, { log += it }, { aaWanted }, { announced++ }, { aaLive }, { cpLive }, { iphonesTold++ },
        retire = { s, newer -> retired += s to newer; s.close() },
    ).also { routers += it }

    private val router = router(
        { if (controlAvailable) Control().also { controls += it } else null },
        { if (dataAvailable) Socket().also { sockets += it }.stream else null },
    )

    private fun run(ms: Long) { val end = now + ms; while (now < end) { router.step(now); now += 50 } }
    /** The phone sends something each second, as it does in Android Auto. */
    private fun talk(socket: Socket, ms: Long) { val end = now + ms; while (now < end) { socket.talk(); run(1_000) } }
    private fun say(text: String) { controls.last().say(text); run(100) }

    private var announced = 0
    private val iphone = "0123456789AB"
    private val android = "BA9876543210"
    private val commands = "AT#VR\r\nAT#IR\r\n"

    /** Every router and socket a test made is closed, so no reader thread outlives its test. */
    @org.junit.After
    fun closeAll() {
        // Every router any test made, the main one included; a close that throws fails the test.
        routers.forEach { it.close() }
        sockets.forEach { it.hangUp() }
    }

    @Test
    fun `old messages are let go of after a while also when the line never goes quiet`() {
        var reads = 0
        val chatty = object : ZjControlPort {
            override fun read(timeoutMs: Int) = (if (reads++ < 100) "PB0001\r\n" else "IS10$iphone\r\n").toByteArray()
            override fun write(bytes: ByteArray) = true
            override fun close() = Unit
        }
        val r = router({ chatty }, { Socket().also { sockets += it }.stream })
        try {
            val end = now + 8_000
            while (now < end) { r.step(now); now += 50 }
            assertTrue(r.iphoneConnected)
        } finally {
            r.close()
        }
    }

    @Test
    fun `socket first, then both commands`() {
        dataAvailable = false
        run(500)
        assertEquals("", controls[0].sent.toString())
        dataAvailable = true
        run(1_000)
        assertEquals(commands, controls[0].sent.toString())
        assertEquals(1, sockets.size)
    }

    @Test
    fun `a pairing and a returning iPhone get CarPlay`() {
        for ((n, code) in listOf("IS11", "IS10").withIndex()) {
            run(3_000)
            say("$code${iphone}IE\r\n")
            assertEquals(n + 1, carPlay.size)
            assertEquals("01:23:45:67:89:AB", carPlay[n].second)
            assertTrue(carPlay[n].first.active)
            say("DT\r\n")
            assertFalse(carPlay[n].first.active)
        }
        assertEquals(0, aa.size)
    }

    @Test
    fun `each announcement of an Android phone is told, an iPhone never`() {
        run(200)
        repeat(2) { say("IS00${android}IE\r\n") }
        assertEquals(2, announced)
        say("DT\r\n")
        say("IS10${iphone}IE\r\n")
        assertEquals(2, announced)
    }

    @Test
    fun `an Android phone gets Android Auto at once and only once`() {
        run(200)
        say("IS00${android}IE\r\n")
        assertEquals(1, aa.size)
        run(20_000)
        assertEquals(1, aa.size)
    }

    @Test
    fun `without an indication Android Auto still gets the socket`() {
        run(ZjModuleRouter.AA_FALLBACK_MS - 500)
        assertEquals(0, aa.size)
        run(1_000)
        assertEquals(1, aa.size)
        say("IS00${android}IE\r\n")
        assertEquals("the running handshake goes on", 1, aa.size)
        assertTrue(aa[0].active)
    }

    @Test
    fun `without a control line Android Auto still works`() {
        controlAvailable = false
        run(8_000)
        assertEquals(1, aa.size)
    }

    @Test
    fun `an iPhone takes the same socket from a guessing Android Auto`() {
        run(8_000)
        say("IS10${iphone}IE\r\n")
        assertFalse(aa[0].active)
        assertThrows(IOException::class.java) { aa[0].send(byteArrayOf(1)) }
        carPlay.single().first.send(byteArrayOf(2))
        assertEquals(1, sockets.size)
        assertArrayEquals(byteArrayOf(2), sockets[0].toPhone.toByteArray())
    }

    @Test
    fun `an iPhone does not interrupt an announced Android phone, nor the reverse`() {
        run(200)
        say("IS00${android}IE\r\n")
        say("IS10${iphone}IE\r\n")
        assertEquals(0, carPlay.size)
        assertTrue(aa[0].active)
        say("DT\r\n")
        run(3_000)
        say("IS10${iphone}IE\r\n")
        say("IS00${android}IE\r\n")
        say("IS10${iphone}IE\r\n")
        assertEquals(1, aa.size)
        assertEquals(1, carPlay.size)
        assertTrue(carPlay[0].first.active)
    }

    @Test
    fun `with CarPlay off an iPhone never receives Android Auto bytes`() {
        wanted = false
        run(200)
        say("IS10${iphone}IE\r\n")
        run(20_000)
        assertEquals(0, aa.size + carPlay.size)
        assertEquals(1, sockets.size)
    }

    @Test
    fun `old indications are discarded`() {
        val c = Control().also { it.say("IS10${iphone}IE\r\n") }
        val r = router({ c }, { Socket().stream })
        repeat(5) { r.step(now); now += 50 }
        assertEquals(commands, c.sent.toString())
        assertEquals(0, carPlay.size)
    }

    @Test
    fun `after a disconnect the socket is reopened and both commands are sent again`() {
        run(200)
        say("IS10${iphone}IE\r\n")
        say("DT\r\n")
        assertEquals("the new one is open before the old one is given up", listOf(sockets[0].stream to true), retired)
        assertEquals(2, sockets.size)
        run(1_000)
        assertEquals(2, sockets.size)
        assertEquals(commands + commands, controls[0].sent.toString())
    }


    /** Seen on the AVIN: the socket was closed 5 s into each session, and the phone's next message took the unit's Bluetooth down. */
    @Test
    fun `when only the calls ended, Android Auto keeps its channel until the session ends`() {
        run(200)
        say("IS00${android}IE\r\n")
        aaLive = true
        mayArm = false
        talk(sockets[0], 5_000)
        say("DT\r\n")
        talk(sockets[0], 60_000)
        assertTrue(aa[0].active)
        assertFalse(sockets[0].closed)
        assertFalse(router.androidConnected)
        run(60_000)
        assertTrue("a phone that says nothing either", aa[0].active)
        aaLive = false
        mayArm = true
        aa[0].close()
        run(ZjModuleRouter.REARM_MS + 200)
        assertFalse(aa[0].active)
        assertFalse(sockets[0].closed)
        assertEquals(1, sockets.size)
    }

    @Test
    fun `the socket is never closed under a phone that still talks`() {
        val ends = listOf<() -> Unit>(
            { router.hold(now) },
            { carPlay.last().first.close(); run(100) },
        )
        for (end in ends) {
            run(ZjModuleRouter.REARM_MS + 200)
            val socket = sockets.last()
            controls[0].present = "IS10${iphone}IE\r\n"
            say(controls[0].present!!)
            socket.talk()
            run(100)
            end()
            assertFalse("the protocol ended at once", carPlay.last().first.active)
            talk(socket, 9_000)
            run(60_000)
            assertTrue("never without a newer one", retired.all { it.second })
            assertFalse("some socket is open at every moment", sockets.last().closed)
            router.release(now)
        }
        assertEquals("Android Auto never talks to it", 0, aa.size)
    }

    @Test
    fun `a phone that never stops talking keeps the socket while nobody waits for it`() {
        stillTalking()
        aaWanted = false
        talk(sockets[0], 120_000)
        assertFalse(sockets[0].closed)
        aaWanted = true
        mayArm = false
        talk(sockets[0], 120_000)
        assertFalse(sockets[0].closed)
        assertEquals(1, aa.size)
    }

    /** Android Auto's session is over and its phone goes on sending each second. */
    private fun stillTalking() {
        run(200)
        say("IS00${android}IE\r\n")
        sockets[0].talk()
        run(100)
        aa[0].close()
    }

    @Test
    fun `Android Auto tries again over the channel that its phone keeps open`() {
        stillTalking()
        talk(sockets[0], 4_000)
        assertEquals("most phones close it by themselves", 1, aa.size)
        talk(sockets[0], 2_000)
        assertEquals(2, aa.size)
        assertTrue(aa[1].active)
        assertEquals(1, sockets.size)
        aa[1].send(byteArrayOf(5))
        talk(sockets[0], 30_000)
        assertTrue("it has the time that it needs", aa[1].active)
        aa[1].close()
        talk(sockets[0], 9_000)
        assertFalse(sockets[0].closed)
        assertEquals(1, sockets.size)
    }

    @Test
    fun `an iPhone that still talks never gets that second try`() {
        run(200)
        controls[0].present = "IS10${iphone}IE\r\n"
        say(controls[0].present!!)
        sockets[0].talk()
        say("DT\r\n")
        talk(sockets.last(), 9_000)
        run(20_000)
        assertEquals("still there, so it is announced on the new socket", 0, aa.size)
        assertTrue(retired.all { it.second })
    }

    @Test
    fun `what the phone said before the second try is left out of it`() {
        stillTalking()
        talk(sockets[0], 6_000)
        assertEquals(2, aa.size)
        val s = Socket()
        repeat(3) { s.talk() }
        assertNull(s.stream.lease(fresh = true).recv(100, 0))
        s.talk()
        assertArrayEquals("not without asking for it", byteArrayOf(8), s.stream.lease().recv(100, 0))
    }

    @Test
    fun `a session over the open channel earns the next one the same try`() {
        stillTalking()
        talk(sockets[0], 6_000)
        aaLive = true
        mayArm = false
        talk(sockets[0], 10_000)
        aaLive = false
        mayArm = true
        aa[1].close()
        talk(sockets[0], 6_000)
        assertEquals(3, aa.size)
        assertEquals(1, sockets.size)
    }

    @Test
    fun `an iPhone that waits gets the socket from a phone that never stops talking`() {
        stillTalking()
        say("IS10${iphone}IE\r\n")
        run(ZjModuleRouter.REARM_MS + 200)
        assertEquals(1, carPlay.size)
        assertFalse(sockets[0].closed)
        assertEquals(1, aa.size)
    }

    @Test
    fun `a phone announced while another is served has its turn after it`() {
        run(200)
        say("IS00${android}IE\r\n")
        say("IS10${iphone}IE\r\n")
        aa[0].close()
        run(ZjModuleRouter.REARM_MS + 200)
        assertEquals(1, carPlay.size)
        assertEquals(1, aa.size)
        say("IS00${android}IE\r\n")
        assertTrue(carPlay[0].first.active)
        carPlay[0].first.close()
        run(ZjModuleRouter.REARM_MS + 200)
        assertEquals("and not the iPhone again", 1, carPlay.size)
        assertEquals(2, aa.size)
        say("IS10${iphone}IE\r\n")
        say("DT\r\n")
        run(ZjModuleRouter.REARM_MS + 200)
        assertEquals("both are gone", 1, carPlay.size)
    }

    @Test
    fun `an iPhone that comes during an Android Auto session waits, and has its turn right after it`() {
        run(ZjModuleRouter.AA_FALLBACK_MS + 500)
        aaLive = true
        mayArm = false
        say("IS10${iphone}IE\r\n")
        run(30_000)
        assertTrue(aa.single().active)
        assertEquals(0, carPlay.size)
        assertTrue(router.iphoneConnected)
        aaLive = false
        mayArm = true
        aa[0].close()
        run(ZjModuleRouter.REARM_MS + 200)
        assertEquals(1, carPlay.size)
        assertTrue(carPlay[0].first.active)
    }

    @Test
    fun `an iPhone that comes while the socket is let go gets the next one`() {
        run(200)
        say("IS00${android}IE\r\n")
        sockets[0].talk()
        run(100)
        say("DT\r\n")
        say("IS10${iphone}IE\r\n")
        run(200)
        assertEquals(1, carPlay.size)
        assertEquals(2, sockets.size)
        assertTrue(carPlay[0].first.active)
        assertEquals(1, aa.size)
    }

    @Test
    fun `closing the router gives the socket up open, without waiting`() {
        run(200)
        say("IS00${android}IE\r\n")
        sockets[0].talk()
        run(100)
        router.close()
        assertTrue(controls[0].closed)
        assertFalse(aa[0].active)
        assertEquals("no newer one is open", listOf(sockets[0].stream to false), retired)
    }

    @Test
    fun `closing the router does not wait without a phone`() {
        run(200)
        router.close()
        assertTrue(sockets[0].closed)
    }

    @Test
    fun `an iPhone announced while the socket is closed gets CarPlay, never Android Auto`() {
        dataAvailable = false
        mayArm = false
        run(500)
        controls[0].present = "IS10${iphone}IE\r\n"
        say(controls[0].present!!)
        assertEquals(0, sockets.size)
        dataAvailable = true
        mayArm = true
        run(20_000)
        assertEquals(1, carPlay.size)
        assertEquals(0, aa.size)
        assertEquals(commands, controls[0].sent.toString())
    }

    @Test
    fun `a still connected iPhone is served again later, and Android Auto does not guess meanwhile`() {
        run(200)
        say("IS10${iphone}IE\r\n")
        carPlay[0].first.close()
        run(ZjModuleRouter.IPHONE_RETRY_MS - 500)
        assertEquals(1, carPlay.size)
        run(1_000)
        assertEquals(2, carPlay.size)
        say("DT\r\n")
        run(10_000)
        assertEquals(2, carPlay.size)
        assertEquals("the iPhone is gone, so Android Auto may guess again", 1, aa.size)
    }

    @Test
    fun `an iPhone whose CarPlay the user closed is left alone, and Android Auto does not talk to it`() {
        run(200)
        say("IS10${iphone}IE\r\n")
        controls[0].present = "IS10${iphone}IE\r\n"
        router.hold(now)
        assertFalse(carPlay[0].first.active)
        assertFalse(sockets[0].closed)
        run(60_000)
        say("IS10${iphone}IE\r\n")
        run(20_000)
        assertEquals(1, carPlay.size)
        assertEquals(0, aa.size)
        assertEquals(1, sockets.size)
        assertTrue(router.iphoneConnected)
        say("DT\r\n")
        run(3_000)
        say("IS10${iphone}IE\r\n")
        run(20_000)
        assertEquals("nor when it left and came back", 1, carPlay.size)
        assertEquals(0, aa.size)
        assertTrue(router.iphoneConnected)
        router.release(now)
        run(ZjModuleRouter.REARM_MS + 200)
        assertEquals("the user asked for it", 2, carPlay.size)
    }

    /** 16 December, 17:41: the iPhone's Bluetooth left 6 s into CarPlay, and Stop came half a minute later. */
    @Test
    fun `an iPhone whose Bluetooth left before its CarPlay was closed stays closed too`() {
        run(200)
        say("IS10${iphone}IE\r\n")
        say("DT\r\n")
        router.hold(now)
        run(ZjModuleRouter.REARM_MS + ZjModuleRouter.AA_FALLBACK_MS + 500)
        assertEquals("the socket is there for other phones", 1, aa.size)
        say("IS10${iphone}IE\r\n")
        assertFalse("Android Auto does not talk to it", aa[0].active)
        run(60_000)
        assertEquals(1, carPlay.size)
        assertEquals(1, aa.size)
    }

    @Test
    fun `a closed iPhone may come back once another phone had a session`() {
        run(200)
        say("IS10${iphone}IE\r\n")
        router.hold(now)
        say("DT\r\n")
        run(3_000)
        say("IS00${android}IE\r\n")
        aaLive = true
        mayArm = false
        run(1_000)
        aaLive = false
        mayArm = true
        say("DT\r\n")
        run(3_000)
        say("IS10${iphone}IE\r\n")
        assertEquals(2, carPlay.size)
        router.hold(now)
        say("DT\r\n")
        run(3_000)
        say("IS10CCCCCCCCCCCCIE\r\n")
        assertEquals("another iPhone is not held", 3, carPlay.size)
        say("DT\r\n")
        run(3_000)
        say("IS10${iphone}IE\r\n")
        assertEquals(4, carPlay.size)
    }

    @Test
    fun `the user brings a closed iPhone back, also one that waits for its next turn`() {
        run(200)
        controls[0].present = "IS10${iphone}IE\r\n"
        say(controls[0].present!!)
        router.hold(now)
        run(20_000)
        router.release(now)
        run(200)
        assertEquals(2, carPlay.size)
        carPlay[1].first.close()
        router.release(now)
        run(ZjModuleRouter.REARM_MS + 200)
        assertEquals(3, carPlay.size)
        router.release(now)
        run(1_000)
        assertTrue("a running one goes on", carPlay[2].first.active)
    }

    @Test
    fun `an Android phone after a closed iPhone gets Android Auto`() {
        run(200)
        say("IS10${iphone}IE\r\n")
        router.hold(now)
        say("DT\r\n")
        run(3_000)
        say("IS00${android}IE\r\n")
        run(200)
        assertEquals(1, aa.size)
        assertTrue(aa[0].active)
    }

    @Test
    fun `without Android Auto the socket waits for an iPhone`() {
        aaWanted = false
        run(20_000)
        say("IS00${android}IE\r\n")
        run(1_000)
        assertEquals(0, aa.size)
        say("IS10${iphone}IE\r\n")
        assertEquals(1, carPlay.size)
        assertEquals(1, sockets.size)
    }

    @Test
    fun `during a live session the socket is only held open`() {
        run(200)
        say("IS10${iphone}IE\r\n")
        mayArm = false
        run(1_000)
        assertTrue("a session in progress keeps its socket", carPlay[0].first.active)
        carPlay[0].first.close()
        run(60_000)
        assertEquals(1, sockets.size)
        assertFalse(sockets[0].closed)
        sockets[0].hangUp()
        sockets[0].awaitEnd()
        run(200)
        assertEquals("the module closed it, so a new one is held open", 2, sockets.size)
        run(60_000)
        assertEquals("but nothing is said to the module", commands, controls[0].sent.toString())
        assertEquals(1, carPlay.size)
        assertEquals(0, aa.size)
    }

    @Test
    fun `a restarted module is found again`() {
        run(200)
        controls[0].gone = true
        sockets[0].hangUp()
        sockets[0].awaitEnd()
        run(5_000)
        assertTrue(controls[0].closed)
        assertEquals(2, controls.size)
        assertEquals(2, sockets.size)
        say("IS10${iphone}IE\r\n")
        assertEquals(1, carPlay.size)
    }

    @Test
    fun `missing nodes are asked for less and less often`() {
        var control = 0
        var data = 0
        val r = router({ control++; null }, { data++; null })
        val end = now + 120_000
        while (now < end) { r.step(now); now += 50 }
        assertEquals(8, control)
        assertEquals(8, data)
    }

    @Test
    fun `the log never holds a phone's address or other content`() {
        run(200)
        say("IS11${iphone}IE\r\nPB5551234567Jane\r\nIS01${iphone}IE\r\n")
        val text = log.joinToString("\n")
        assertTrue(text, "IS11 (iPhone)" in text)
        for (secret in listOf(iphone, "01:23:45", "555", "Jane")) assertFalse(text, secret in text)
    }

    @Test
    fun `an indication split over reads, or without a line ending, is understood`() {
        val p = ZjIndicationParser()
        assertEquals(0, p.feed("IS10012345".toByteArray()).size)
        assertEquals(1, p.feed("6789ABIE\r\n".toByteArray()).size)
        assertEquals(0, p.feed("[DT]".toByteArray()).size)
        assertEquals(listOf(ZjIndication.Disconnected), p.flush())
    }

    @Test
    fun `upstream's iAP2 link synchronises with an iPhone over the lease`() {
        run(200)
        say("IS10${iphone}IE\r\n")
        val lease = carPlay.single().first
        val unit = Iap2Link().also { it.start(true, now) }
        val phone = Iap2Link().also { it.start(false, now) }
        var read = 0
        repeat(20) {
            unit.takeOutput().takeIf { it.isNotEmpty() }?.let(lease::send)
            val all = sockets[0].toPhone.toByteArray()
            if (all.size > read) phone.feed(all.copyOfRange(read, all.size), now)
            read = all.size
            phone.takeOutput().takeIf { it.isNotEmpty() }?.let(sockets[0]::say)
            lease.recv(4096, 50)?.let { unit.feed(it, now) }
            now += 100
            unit.advanceTime(now)
            phone.advanceTime(now)
        }
        assertArrayEquals(Iap2LinkFrame.DETECT_MARKER, sockets[0].toPhone.toByteArray().copyOf(6))
        assertEquals(Iap2Link.State.Normal, unit.state)
        assertEquals(Iap2Link.State.Normal, phone.state)
    }

    @Test
    fun `a lease splits long reads, times out with null and ends with an empty array`() {
        val s = Socket()
        val lease = s.stream.lease()
        assertNull(lease.recv(10, 20))
        s.say(byteArrayOf(1, 2, 3))
        assertArrayEquals(byteArrayOf(1, 2), lease.recv(2, 2_000))
        assertArrayEquals(byteArrayOf(3), lease.recv(2, 2_000))
        s.hangUp()
        assertArrayEquals(ByteArray(0), lease.recv(2, 2_000))
    }

    @Test
    fun `taking the lease away wakes a blocked reader`() {
        val s = Socket()
        val first = s.stream.lease()
        var got: ByteArray? = null
        val reader = Thread { got = first.recv(10, 30_000) }.apply { start() }
        Thread.sleep(100)
        s.stream.lease()
        reader.join(2_000)
        assertFalse(reader.isAlive)
        assertArrayEquals(ByteArray(0), got)
    }

    @Test
    fun `when only the calls ended, CarPlay keeps its channel, also when they come back`() {
        run(200)
        say("IS10${iphone}IE\r\n")
        cpLive = true
        mayArm = false
        talk(sockets[0], 5_000)
        say("DT\r\n")
        talk(sockets[0], 10_000)
        assertTrue(carPlay[0].first.active)
        assertFalse(sockets[0].closed)
        say("IS10${iphone}IE\r\n")
        talk(sockets[0], 5_000)
        assertEquals("the session goes on over its own lease", 1, carPlay.size)
        assertTrue(carPlay[0].first.active)
        assertEquals("each announcement of the iPhone is told", 2, iphonesTold)
    }

    @Test
    fun `a new lease waits until a write of the one before is through`() {
        val writing = java.util.concurrent.CountDownLatch(1)
        val go = java.util.concurrent.CountDownLatch(1)
        val out = object : java.io.OutputStream() {
            override fun write(b: Int) = Unit
            override fun write(b: ByteArray, off: Int, len: Int) { writing.countDown(); go.await() }
        }
        val input = LinkedBlockingQueue<Int>()
        val s = ZjSharedStream(object : InputStream() { override fun read() = input.take() }, out) { input.add(-1) }
        val first = s.lease()
        val sender = Thread { first.send(byteArrayOf(1)) }.apply { start() }
        writing.await()
        val next = java.util.concurrent.atomic.AtomicReference<ZjSharedStream.Lease>()
        val taker = Thread { next.set(s.lease()) }.apply { start() }
        taker.join(200)
        org.junit.Assert.assertNull("not while the write before still runs", next.get())
        go.countDown()
        taker.join(2_000)
        sender.join(2_000)
        assertTrue(next.get().active)
        assertFalse(first.active)
        s.close()
    }

    @Test(timeout = 30_000)
    fun `a write that never ends holds the next lease only for a while, then the socket is let go, which ends the write`() {
        val writing = java.util.concurrent.CountDownLatch(1)
        val hungUp = java.util.concurrent.CountDownLatch(1)
        val out = object : java.io.OutputStream() {
            override fun write(b: Int) = Unit
            override fun write(b: ByteArray, off: Int, len: Int) { writing.countDown(); hungUp.await(); throw java.io.IOException("closed") }
        }
        val input = LinkedBlockingQueue<Int>()
        val s = ZjSharedStream(object : InputStream() { override fun read() = input.take() }, out) { input.add(-1); hungUp.countDown() }
        val c = Control()
        var opens = 0
        val r = router({ c }, { if (opens++ == 0) s else Socket().also { sockets += it }.stream })
        var sender: Thread? = null
        try {
            var t = now
            fun go(ms: Long, step: Long) { val end = t + ms; while (t < end) { r.step(t); t += step } }
            go(ZjModuleRouter.AA_FALLBACK_MS + 500, 50)
            assertEquals(1, aa.size)
            sender = Thread { runCatching { aa[0].send(byteArrayOf(1)) } }.apply { start() }
            assertTrue(writing.await(5, java.util.concurrent.TimeUnit.SECONDS))
            c.say("IS10${iphone}IE\r\n")
            val started = System.nanoTime()
            go(ZjModuleRouter.WRITE_STUCK_MS + 2_000, 1_000)
            assertTrue("the steps went on meanwhile", System.nanoTime() - started < 5_000_000_000)
            sender!!.join(2_000)
            assertFalse("closing the socket ended the write", sender!!.isAlive)
            assertTrue(log.any { it.contains("did not end") })
            assertTrue(s.ended)
            assertEquals("a new one was opened first", true, retired.single().second)
        } finally {
            r.close()
            input.add(-1)
            hungUp.countDown()
            sender?.join(2_000)
        }
    }

    @Test
    fun `the session's phone is the one its lease was given to, not one announced meanwhile`() {
        run(1_000)
        say("IS10${iphone}IE\r\n")
        assertEquals(1, carPlay.size)
        assertEquals(iphone, RecentPhones.address(router.leaseAddress))
        assertTrue(router.leaseCarPlay)
        cpLive = true
        say("IS10FFFFFFFFFFF0IE\r\n")
        assertEquals("another iPhone that waits does not take the session's place", iphone, RecentPhones.address(router.leaseAddress))
        cpLive = false
    }

    @Test
    fun `R4-11 a control line whose close always throws still lets the data socket close, and is not closed twice`() {
        var closes = 0
        val failing = object : ZjControlPort {
            override fun read(timeoutMs: Int) = ByteArray(0)
            override fun write(bytes: ByteArray) = true
            override fun close() { closes++; throw java.io.IOException("EIO") }
        }
        val r = router({ failing }, { Socket().also { sockets += it }.stream })
        val end = now + 3_000
        while (now < end && !r.dataOpen) { r.step(now); now += 50 }
        assertTrue(r.dataOpen)
        sockets.last().hangUp()
        sockets.last().awaitEnd()
        assertTrue("the throw comes out", runCatching { r.close() }.isFailure)
        assertTrue("the data socket was closed all the same", sockets.last().closed)
        assertEquals(1, closes)
        r.stop()
        r.close()
        assertEquals("let go of before it was closed: never closed twice", 1, closes)
    }

    @Test
    fun `a held iPhone clears when Android Auto goes live without DT, while a new iPhone arriving during AA still waits`() {
        run(200)
        say("IS10${iphone}IE\r\n")
        router.hold(now)
        run(200)
        assertTrue(router.iphoneConnected)
        // Android Auto connects without a DT on /dev/zj_bt_serial (e.g. AT#CC after AT#SE).
        aaLive = true
        mayArm = false
        run(200)
        assertFalse("stale held iPhone must not stay connected into Android Auto", router.iphoneConnected)
        // A real iPhone arriving during the active Android Auto session still waits for its turn.
        say("IS10${iphone}IE\r\n")
        assertTrue(router.iphoneConnected)
        aaLive = false
        mayArm = true
        run(ZjModuleRouter.REARM_MS + 200)
        assertEquals(2, carPlay.size)
    }

    @Test
    fun `clearIphone clears a stale held iPhone so Android Auto can arm while keeping the stopped iPhone held if it returns`() {
        run(200)
        say("IS10${iphone}IE\r\n")
        router.hold(now)
        run(200)
        assertTrue(router.iphoneConnected)
        assertEquals(1, sockets.size)
        router.clearIphone()
        assertFalse(router.iphoneConnected)
        run(ZjModuleRouter.REARM_MS + 200)
        assertEquals("the same socket goes on", 1, sockets.size)
        // If the stopped iPhone still comes back before AA goes live, heldAddress still keeps it out.
        say("IS10${iphone}IE\r\n")
        run(1_000)
        assertEquals("stopped iPhone stays held until AA runs or user asks", 1, carPlay.size)
    }
}
