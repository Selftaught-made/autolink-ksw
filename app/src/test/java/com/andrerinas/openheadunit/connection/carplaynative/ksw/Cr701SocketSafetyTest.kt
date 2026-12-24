// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.connection.carplaynative.ksw

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.Random
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * CR7-01 verification against a model of the vendor Bluetooth daemon (`gocsdk`) using the real
 * [ZjModuleRouter], [ZjSharedStream], [ZjSocketKeeper], and [KswModule]:
 * - One client data-socket slot.
 * - Client close while a phone is bound leaves the phone bound with no socket; any subsequent
 *   byte from that phone crashes the daemon (signal 11).
 * - `AT#IR` re-announces the currently bound phone.
 */
class Cr701SocketSafetyTest {

    @After
    fun cleanUpKeeper() {
        ZjSocketKeeper.resetForTest()
    }

    internal class GocsdkDaemon(private val rnd: Random = Random(1L)) {
        class Sock(
            val stream: ZjSharedStream,
            private val rx: LinkedBlockingQueue<ByteArray>,
        ) {
            @Volatile var closedByClient = false
            fun eof() { rx.offer(ByteArray(0)) }
            fun awaitEnded(timeoutMs: Long = 1_000L) {
                val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
                while (!stream.ended && System.nanoTime() < deadline) {
                    Thread.sleep(1L)
                }
            }
            fun deliver(bytes: ByteArray) { rx.offer(bytes) }
        }

        class Phone(val iphone: Boolean, val addr: String, private val rnd: Random = Random(1L)) {
            var epoch = 0
            var mute = false
            fun got(bytes: Int, daemon: GocsdkDaemon) {
                if (mute || bytes <= 0) return
                val e = epoch
                val replies = 1 + rnd.nextInt(3)
                for (j in 0 until replies) {
                    val delay = 50L + (if (j == 0) rnd.nextInt(250) else rnd.nextInt(14_000)).toLong()
                    daemon.at(delay) { if (epoch == e) daemon.fromPhone(this, 9) }
                }
            }
        }

        var slot: Sock? = null
        var bound: Phone? = null
        val out = ArrayList<Pair<Sock, Int>>()
        var ctl = ""
        var crash: String? = null
        var now = 0L
        var deadUntil = 0L
        var wrongAaBytesToIphone = 0
        val allSockets = ArrayList<Sock>()
        val scheduled = ArrayList<Pair<Long, () -> Unit>>()

        fun at(delayMs: Long, action: () -> Unit) {
            scheduled.add((now + delayMs) to action)
        }

        fun open(): ZjSharedStream? {
            if (deadUntil > now) return null
            val rx = LinkedBlockingQueue<ByteArray>()
            lateinit var sock: Sock
            val input = object : InputStream() {
                override fun read(): Int = throw UnsupportedOperationException()
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    val chunk = rx.take()
                    if (chunk.isEmpty()) return -1
                    val n = minOf(len, chunk.size)
                    chunk.copyInto(b, off, 0, n)
                    return n
                }
            }
            val output = object : OutputStream() {
                override fun write(b: Int) { synchronized(out) { out.add(sock to 1) } }
                override fun write(b: ByteArray, off: Int, len: Int) { synchronized(out) { out.add(sock to len) } }
            }
            val stream = ZjSharedStream(input, output, drains = false) {
                sock.closedByClient = true
                sock.eof()
            }
            sock = Sock(stream, rx)
            slot = sock
            allSockets += sock
            return stream
        }

        fun tick() {
            val p = bound
            val s = slot
            if (p != null && s != null) {
                val mine = synchronized(out) {
                    val m = out.filter { it.first === s }
                    if (m.isNotEmpty()) out.removeAll(m)
                    m
                }
                if (p.iphone && mine.any { it.second >= 1000 }) wrongAaBytesToIphone++
                if (mine.isNotEmpty()) p.got(mine.sumOf { it.second }, this)
                if (s.closedByClient) slot = null
            }
            val due = scheduled.filter { it.first <= now }
            if (due.isNotEmpty()) {
                scheduled.removeAll(due)
                due.forEach { it.second() }
            }
        }

        fun connect(p: Phone) {
            if (deadUntil > now) return
            bound?.let { if (it !== p) disconnect(it) }
            bound = p
            p.epoch++
            ctl += (if (p.iphone) "IS10" else "IS00") + p.addr + "\r\n"
        }

        fun disconnect(p: Phone) {
            if (bound !== p) return
            bound = null
            p.epoch++
            slot?.let {
                it.eof()
                it.closedByClient = true
                // F7: let ZjSharedStream's real reader thread observe EOF before the simulated clock advances.
                it.awaitEnded()
            }
            slot = null
        }

        fun fromPhone(p: Phone, n: Int) {
            if (bound !== p) return
            val s = slot
            if (s == null || s.closedByClient) {
                crash = "data from ${if (p.iphone) "iPhone" else "Android"} with no open socket"
                crashNow()
                return
            }
            s.deliver(ByteArray(n) { 0x08 })
        }

        fun crashNow() {
            bound = null
            slot?.let {
                it.eof()
                it.awaitEnded()
            }
            slot = null
            deadUntil = now + 400L
            ctl = ""
        }

        fun cmd(text: String) {
            if ("AT#IR" in text) {
                bound?.let { ctl += (if (it.iphone) "IS10" else "IS00") + it.addr + "\r\n" }
            }
        }

        fun closeAllSockets() {
            allSockets.forEach { runCatching { it.stream.close() } }
        }
    }

    private class SimWorld(
        seed: Long,
        private val randomEvents: Boolean = true,
        private val restartable: Boolean = false,
        private val openDuringLive: Boolean = true,
        private val useKeeper: Boolean = true,
    ) {
        val rnd = Random(seed)
        val daemon = GocsdkDaemon(rnd)
        val ip = GocsdkDaemon.Phone(true, "0123456789AB", rnd)
        val an = GocsdkDaemon.Phone(false, "BA9876543210", rnd)

        var now = 100_000L
        var want: GocsdkDaemon.Phone? = null
        var wantUntil = 0L
        var live: GocsdkDaemon.Phone? = null
        var lease: ZjSharedStream.Lease? = null
        var leaseIp = false
        var leaseSince = 0L
        var heard = 0
        var lastWrote = 0L
        var crashes = 0
        var ghosts = 0
        var aaWritesAfterIphoneAnnounced = 0

        init {
            ZjSocketKeeper.resetForTest()
            ZjSocketKeeper.schedulerForTest = { delayMs, task -> daemon.at(delayMs, task) }
        }

        var router = makeRouter()

        private fun makeRouter(): ZjModuleRouter = ZjModuleRouter(
            openControl = {
                if (daemon.deadUntil > daemon.now) null
                else object : ZjControlPort {
                    override fun read(timeoutMs: Int): ByteArray? {
                        if (daemon.deadUntil > daemon.now) return null
                        val s = daemon.ctl
                        daemon.ctl = ""
                        return s.toByteArray()
                    }
                    override fun write(bytes: ByteArray): Boolean {
                        daemon.cmd(String(bytes))
                        return true
                    }
                    override fun close() = Unit
                }
            },
            openData = {
                daemon.open()?.also {
                    if (useKeeper) ZjSocketKeeper.newerOpened()
                }
            },
            mayArm = { live == null },
            carPlayWanted = { want === ip },
            onAndroidAuto = { give(it, cp = false) },
            onCarPlay = { l, _ -> give(l, cp = true) },
            log = {},
            androidAutoWanted = { want === an },
            androidAutoLive = { live === an },
            carPlayLive = { live === ip },
            mayOpen = { if (openDuringLive) true else live == null },
            retire = { s, replaced ->
                if (useKeeper) ZjSocketKeeper.keep(s, replaced) else s.close()
            },
        )

        private fun give(l: ZjSharedStream.Lease, cp: Boolean) {
            lease = l
            leaseIp = cp
            leaseSince = now
            heard = 0
            lastWrote = 0L
        }

        fun restart() {
            lease = null
            want = null
            live = null
            router.close()
            router = makeRouter()
        }

        fun tap(p: GocsdkDaemon.Phone) {
            if (live != null) return
            want = p
            wantUntil = now + 30_000L
            if (p.iphone) router.release(now)
            val believed = p.iphone && router.iphoneConnected
            if (believed && daemon.bound !== p) {
                ghosts++
            }
            if (!believed && daemon.bound !== p) {
                daemon.at(2_000L + rnd.nextInt(6_000)) { daemon.connect(p) }
            }
        }

        fun stop() {
            want = null
            lease?.close()
            lease = null
            router.hold(now)
        }

        fun drop(p: GocsdkDaemon.Phone) {
            if (daemon.bound === p) daemon.disconnect(p)
        }

        fun goLive(p: GocsdkDaemon.Phone) {
            live = p
            want = null
            if (p.iphone) {
                if (rnd.nextInt(2) == 0) daemon.at(1_000) { lease?.close(); lease = null }
                daemon.at(1_500) { daemon.ctl += "DT\r\n" }
                daemon.at(3_000L + rnd.nextInt(3_000)) { drop(p) }
            }
        }

        fun endLive() {
            live = null
            lease?.close()
            lease = null
        }

        fun step() {
            daemon.now = now
            daemon.tick()
            router.step(now)
            daemon.tick()
            lease?.let { l ->
                if (!l.active) {
                    lease = null
                } else if (live == null) {
                    if (now - lastWrote >= 1_000L) {
                        if (!leaseIp && router.iphoneConnected) aaWritesAfterIphoneAnnounced++
                        runCatching { l.send(ByteArray(if (leaseIp) 8 else 1000)) }
                        lastWrote = now
                    }
                    while (true) {
                        val got = l.recv(4096, 0) ?: break
                        if (got.isEmpty()) break
                        heard++
                    }
                    val target = if (leaseIp) ip else an
                    if (heard >= 3 && now - leaseSince > 1_500L && want === target && daemon.bound === target) {
                        goLive(target)
                    } else if (now - leaseSince > 15_000L && heard == 0) {
                        l.close()
                        lease = null
                    }
                } else {
                    while (true) {
                        val got = l.recv(4096, 0) ?: break
                        if (got.isEmpty()) break
                    }
                    if (live === an && now - lastWrote >= 1_000L) {
                        runCatching { l.send(ByteArray(4)) }
                        lastWrote = now
                    }
                }
            }
            if (want != null && now > wantUntil) {
                want = null
                lease?.close()
                lease = null
            }
            daemon.crash?.let {
                crashes++
                daemon.crash = null
            }
            if (randomEvents) {
                val r = rnd.nextInt(20_000)
                when {
                    r < 60 -> tap(ip)
                    r < 100 -> tap(an)
                    r < 125 -> stop()
                    r < 145 && live != null -> endLive()
                    r < 160 -> daemon.bound?.let { drop(it) }
                    r < 175 && daemon.bound == null -> daemon.connect(if (rnd.nextInt(3) > 0) ip else an)
                    r < 178 && daemon.bound == null && live == null -> daemon.crashNow()
                    r < 184 -> daemon.ctl += "DT\r\n"
                    r < 190 && restartable -> restart()
                }
            }
            now += 50L
        }

        fun run(ms: Long) {
            val end = now + ms
            while (now < end) step()
        }

        fun close() {
            router.close()
            ZjSocketKeeper.resetForTest()
            daemon.closeAllSockets()
        }
    }

    @Test
    fun `timeline 20_52_14 timeout with late ACK never crashes gocsdk`() {
        val w = SimWorld(seed = 7L, randomEvents = false)
        try {
            w.want = w.ip
            w.wantUntil = w.now + 30_000L
            w.daemon.at(18_000L) {
                w.daemon.connect(w.ip)
                w.ip.epoch += 1000
                w.daemon.at(500L) { w.daemon.fromPhone(w.ip, 9) }
                w.ip.mute = true
            }
            w.run(30_600L)
            // Late 9-byte ACK 0.6s after the 30s attempt limit ended.
            w.daemon.fromPhone(w.ip, 9)
            w.run(3_000L)
            w.tap(w.ip)
            w.ip.mute = false
            w.run(8_000L)
            assertEquals("20:52:14 replay must have 0 gocsdk crashes", 0, w.crashes)
            assertEquals("20:52:14 replay must have 0 false connected ghosts", 0, w.ghosts)
        } finally {
            w.close()
        }
    }

    @Test
    fun `timeline 20_20_51 to 20_30_04 silent drop and taps never ghost or crash gocsdk`() {
        val w = SimWorld(seed = 7L, randomEvents = false)
        try {
            w.tap(w.ip)
            w.daemon.scheduled.clear()
            w.daemon.connect(w.ip)
            w.run(900L)
            w.ip.mute = true
            if (w.live == null) w.goLive(w.ip)
            w.daemon.scheduled.clear()
            w.lease?.close()
            w.lease = null
            w.run(5_400L)
            w.drop(w.ip)
            w.run(20_000L)
            w.endLive()
            w.run(5_000L)
            w.ip.mute = false
            w.tap(w.ip)
            w.daemon.scheduled.clear()
            w.run(26_000L)
            w.tap(w.ip)
            w.daemon.scheduled.clear()
            w.run(22_000L)
            w.daemon.connect(w.ip)
            w.run(6_000L)
            assertEquals("20:20:51-20:30:04 replay must have 0 gocsdk crashes", 0, w.crashes)
            assertEquals("20:20:51-20:30:04 replay must have 0 ghost taps", 0, w.ghosts)
        } finally {
            w.close()
        }
    }

    @Test
    fun `200 seeded random timelines with service restarts have zero crashes`() {
        var totalCrashes = 0
        var totalAaWritesAfterIphone = 0
        for (seed in 1L..200L) {
            val w = SimWorld(seed = seed, randomEvents = true, restartable = true)
            try {
                w.run(120_000L)
                totalCrashes += w.crashes
                totalAaWritesAfterIphone += w.aaWritesAfterIphoneAnnounced
            } finally {
                w.close()
            }
        }
        assertEquals("200 seeded random timelines must produce 0 crashes", 0, totalCrashes)
        assertEquals("An iPhone must never get Android Auto bytes once announced", 0, totalAaWritesAfterIphone)
    }

    @Test
    fun `rule 2 replacement always opens new socket before retiring old one`() {
        val events = ArrayList<String>()
        val incoming = java.util.ArrayDeque<ByteArray>()
        val ctrl = object : ZjControlPort {
            override fun read(timeoutMs: Int) = incoming.poll() ?: ByteArray(0)
            override fun write(bytes: ByteArray) = true
            override fun close() = Unit
        }
        var openIndex = 0
        val rxList = ArrayList<LinkedBlockingQueue<ByteArray>>()
        val router = ZjModuleRouter(
            openControl = { ctrl },
            openData = {
                val idx = ++openIndex
                events += "open#$idx"
                val rx = LinkedBlockingQueue<ByteArray>().also { rxList += it }
                ZjSharedStream(object : InputStream() {
                    override fun read() = throw UnsupportedOperationException()
                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        val c = rx.take()
                        return if (c.isEmpty()) -1 else { c.copyInto(b, off); c.size }
                    }
                }, ByteArrayOutputStream(), drains = false) { rx.offer(ByteArray(0)) }
            },
            mayArm = { true },
            carPlayWanted = { true },
            onAndroidAuto = {},
            onCarPlay = { _, _ -> },
            log = {},
            retire = { s, replaced ->
                events += "retire(replaced=$replaced)"
                s.close()
            },
        )
        try {
            var t = 100_000L
            repeat(6) { router.step(t); t += 50L }
            incoming.add("IS100123456789ABIE\r\n".toByteArray())
            router.step(t); t += 50L
            incoming.add("DT\r\n".toByteArray())
            router.step(t); t += 50L
            assertEquals(listOf("open#1", "open#2", "retire(replaced=true)"), events)
        } finally {
            router.close()
            rxList.forEach { it.offer(ByteArray(0)) }
        }
    }

    @Test
    fun `undoing rule 3 or keeper is caught by the daemon model`() {
        // Deterministic Rule 3 check: during a live session, the module drops the first socket and a phone connects
        // and sends bytes. With Rule 3 (openDuringLive=true), a replacement socket is held open -> 0 crashes.
        // Undoing Rule 3 (openDuringLive=false) leaves no socket open -> crashes gocsdk.
        fun runLiveDropScenario(openDuringLive: Boolean): Int {
            val w = SimWorld(seed = 1L, randomEvents = false, restartable = false, openDuringLive = openDuringLive, useKeeper = true)
            try {
                w.tap(w.ip)
                w.daemon.scheduled.clear()
                w.daemon.connect(w.ip)
                w.run(500L)
                w.goLive(w.ip)
                w.daemon.scheduled.clear()
                w.lease?.close()
                w.lease = null
                w.run(300L)
                // Module closes the socket while session is live.
                w.drop(w.ip)
                w.run(3_000L)
                // Another phone connects and talks while session is still live.
                w.daemon.connect(w.an)
                w.run(200L)
                w.daemon.fromPhone(w.an, 9)
                w.run(200L)
                return w.crashes
            } finally {
                w.close()
            }
        }
        assertEquals("with Rule 3 enabled, live drop + phone traffic must have 0 crashes", 0, runLiveDropScenario(openDuringLive = true))
        assertTrue("undoing Rule 3 must crash the daemon model", runLiveDropScenario(openDuringLive = false) > 0)

        // Undoing the keeper: closing router with a bound phone immediately closes the socket -> crash!
        val wk = SimWorld(seed = 1L, randomEvents = false, restartable = true, openDuringLive = true, useKeeper = false)
        try {
            wk.run(300L)
            wk.daemon.connect(wk.ip)
            wk.run(200L)
            wk.restart()
            wk.daemon.fromPhone(wk.ip, 9)
            wk.run(200L)
            assertTrue("undoing keeper must crash the daemon model on service restart", wk.crashes > 0)
        } finally {
            wk.close()
        }
    }

    @Test
    fun `ZjSocketKeeper closes 300ms after newer socket never earlier drops module-closed and holds last`() {
        var clock = 10_000L
        val tasks = ArrayList<Pair<Long, () -> Unit>>()
        ZjSocketKeeper.schedulerForTest = { delayMs, task ->
            tasks += (clock + delayMs) to task
        }
        fun advanceTo(target: Long) {
            clock = target
            val due = tasks.filter { it.first <= clock }
            tasks.removeAll(due)
            due.forEach { it.second() }
        }

        fun makeStream(onShut: () -> Unit = {}): Pair<ZjSharedStream, LinkedBlockingQueue<ByteArray>> {
            val rx = LinkedBlockingQueue<ByteArray>()
            val s = ZjSharedStream(object : InputStream() {
                override fun read() = throw UnsupportedOperationException()
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    val c = rx.take()
                    if (c.isEmpty()) return -1
                    c.copyInto(b, off)
                    return c.size
                }
            }, ByteArrayOutputStream(), drains = false) {
                rx.offer(ByteArray(0))
                onShut()
            }
            return s to rx
        }

        val s1Closed = AtomicBoolean(false)
        val (s1, rx1) = makeStream { s1Closed.set(true) }
        val s2Closed = AtomicBoolean(false)
        val (s2, rx2) = makeStream { s2Closed.set(true) }
        val s3Closed = AtomicBoolean(false)
        val (s3, rx3) = makeStream { s3Closed.set(true) }
        try {
            assertFalse("initially not holding", ZjSocketKeeper.holding)

            // Hold s1 (unreplaced).
            ZjSocketKeeper.keep(s1, replaced = false)
            assertTrue("holds last unreplaced socket", ZjSocketKeeper.holding)
            advanceTo(clock + 60_000L)
            assertFalse("unreplaced socket stays open indefinitely", s1Closed.get())
            assertTrue("still holding s1", ZjSocketKeeper.holding)

            // Newer socket opened -> schedules close at exactly 300ms, never earlier.
            ZjSocketKeeper.newerOpened()
            assertFalse("holding false once retired to close timer", ZjSocketKeeper.holding)
            advanceTo(clock + ZjSocketKeeper.CLOSE_AFTER_MS - 1L)
            assertFalse("must NEVER close before 300ms (at 299ms)", s1Closed.get())
            advanceTo(clock + 1L)
            assertTrue("must close at 300ms", s1Closed.get())

            // Hold s2, then module closes it (EOF).
            ZjSocketKeeper.keep(s2, replaced = false)
            assertTrue("holding s2", ZjSocketKeeper.holding)
            rx2.offer(ByteArray(0))
            val endDeadline = System.nanoTime() + 2_000_000_000L
            while (!s2.ended && System.nanoTime() < endDeadline) Thread.sleep(2)
            assertTrue("module closed s2", s2.ended)
            assertFalse("holding drops to false once module closed the kept socket", ZjSocketKeeper.holding)

            // Keeping s3 drops and closes the ended s2 immediately, and holds s3.
            ZjSocketKeeper.keep(s3, replaced = false)
            assertTrue("ended s2 dropped and closed on next keep", s2Closed.get())
            assertTrue("s3 is now held", ZjSocketKeeper.holding)
            assertFalse("s3 remains open", s3Closed.get())

            // Even if a dropped stream's shut() throws, keeping a newer stream still succeeds.
            val throwingRx = LinkedBlockingQueue<ByteArray>()
            val throwingStream = ZjSharedStream(object : InputStream() {
                override fun read() = throw UnsupportedOperationException()
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    val c = throwingRx.take()
                    return if (c.isEmpty()) -1 else { c.copyInto(b, off); c.size }
                }
            }, ByteArrayOutputStream(), drains = false) { throw IOException("simulated close error") }
            val (s4, rx4) = makeStream()
            ZjSocketKeeper.keep(throwingStream, replaced = false)
            throwingRx.offer(ByteArray(0))
            val d2 = System.nanoTime() + 2_000_000_000L
            while (!throwingStream.ended && System.nanoTime() < d2) Thread.sleep(2)
            ZjSocketKeeper.keep(s4, replaced = false)
            assertTrue("keeper still holds s4 after throwing close on dropped stream", ZjSocketKeeper.holding)
            rx4.offer(ByteArray(0))
        } finally {
            rx1.offer(ByteArray(0))
            rx2.offer(ByteArray(0))
            rx3.offer(ByteArray(0))
            ZjSocketKeeper.resetForTest()
        }
    }

    @Test
    fun `KswModule keeps ZjSocketOwner on failed replacement`() {
        val time = AtomicLong(100_000L)
        val lines = LinkedBlockingQueue<String>()
        val openAttempts = AtomicInteger(0)
        val rx = LinkedBlockingQueue<ByteArray>()
        val firstStream = ZjSharedStream(object : InputStream() {
            override fun read() = throw UnsupportedOperationException()
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                val c = rx.take()
                return if (c.isEmpty()) -1 else { c.copyInto(b, off); c.size }
            }
        }, ByteArrayOutputStream(), drains = false) { rx.offer(ByteArray(0)) }

        val module = KswModule(
            openControl = {
                object : ZjControlPort {
                    override fun read(timeoutMs: Int) = lines.poll(2, TimeUnit.MILLISECONDS)?.toByteArray() ?: ByteArray(0)
                    override fun write(bytes: ByteArray) = true
                    override fun close() = Unit
                }
            },
            openData = {
                if (openAttempts.incrementAndGet() == 1) firstStream else null
            },
            busy = { false },
            onCarPlay = {},
            log = {},
            clock = time::get,
        )
        try {
            module.ready()
            val deadline1 = System.nanoTime() + 5_000_000_000L
            while (!module.socketOpened && System.nanoTime() < deadline1) Thread.sleep(5)
            assertTrue("module owns socket after initial open", ZjSocketOwner.heldBy(module))

            // Trigger DT which calls replace() -> second openData returns null!
            lines.add("DT\r\n")
            val deadline2 = System.nanoTime() + 5_000_000_000L
            while (openAttempts.get() < 2 && System.nanoTime() < deadline2) Thread.sleep(5)
            Thread.sleep(50)

            assertTrue("old socket stays live when replacement fails", module.socketLive)
            assertTrue("failed replacement must keep ZjSocketOwner", ZjSocketOwner.heldBy(module))
            assertFalse("no other owner may steal socket during failed replacement", ZjSocketOwner.take(Any()))
        } finally {
            module.close()
            rx.offer(ByteArray(0))
            val end = System.nanoTime() + 5_000_000_000L
            while (!module.gone && System.nanoTime() < end) Thread.sleep(5)
            ZjSocketKeeper.resetForTest()
        }
    }

    @Test(timeout = 15_000)
    fun `stuck write replacement opens new socket first and retires old AA lease cleanly`() {
        val writing = CountDownLatch(1)
        val hungUp = CountDownLatch(1)
        val retiredGens = ArrayList<Long>()
        val retiredSockets = ArrayList<Pair<ZjSharedStream, Boolean>>()
        val input = LinkedBlockingQueue<Int>()
        val out = object : OutputStream() {
            override fun write(b: Int) = Unit
            override fun write(b: ByteArray, off: Int, len: Int) {
                writing.countDown()
                hungUp.await()
                throw IOException("closed")
            }
        }
        val oldStream = ZjSharedStream(object : InputStream() { override fun read() = input.take() }, out, drains = false) {
            input.add(-1)
            hungUp.countDown()
        }
        val newRx = LinkedBlockingQueue<ByteArray>()
        val newStream = ZjSharedStream(object : InputStream() {
            override fun read() = throw UnsupportedOperationException()
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                val c = newRx.take()
                return if (c.isEmpty()) -1 else { c.copyInto(b, off); c.size }
            }
        }, ByteArrayOutputStream(), drains = false) { newRx.offer(ByteArray(0)) }

        val incoming = java.util.ArrayDeque<ByteArray>()
        val ctrl = object : ZjControlPort {
            override fun read(timeoutMs: Int) = incoming.poll() ?: ByteArray(0)
            override fun write(bytes: ByteArray) = true
            override fun close() = Unit
        }
        val aaLeases = ArrayList<ZjSharedStream.Lease>()
        var opens = 0
        val router = ZjModuleRouter(
            openControl = { ctrl },
            openData = { if (opens++ == 0) oldStream else newStream },
            mayArm = { true },
            carPlayWanted = { true },
            onAndroidAuto = {},
            onCarPlay = { _, _ -> },
            log = {},
            onAndroidAutoOffered = { l, _, _ -> aaLeases += l },
            onAndroidAutoRetired = { retiredGens += it },
            retire = { s, replaced -> retiredSockets += s to replaced; s.close() },
        )
        var sender: Thread? = null
        try {
            var t = 100_000L
            fun go(ms: Long, step: Long) { val end = t + ms; while (t < end) { router.step(t); t += step } }
            go(ZjModuleRouter.AA_FALLBACK_MS + 500L, 50L)
            assertEquals(1, aaLeases.size)
            sender = Thread { runCatching { aaLeases[0].send(byteArrayOf(1)) } }.apply { start() }
            assertTrue(writing.await(5, TimeUnit.SECONDS))

            incoming.add("IS100123456789ABIE\r\n".toByteArray())
            go(ZjModuleRouter.WRITE_STUCK_MS + 1_000L, 500L)

            sender.join(2_000)
            assertFalse("stuck write must terminate when old socket closes", sender.isAlive)
            assertEquals("new socket must be opened before old is retired", listOf(oldStream to true), retiredSockets)
            assertEquals("old AA lease generation must be retired on replacement", listOf(1L), retiredGens)
        } finally {
            router.close()
            input.add(-1)
            newRx.offer(ByteArray(0))
            hungUp.countDown()
            sender?.join(2_000)
        }
    }

    @Test
    fun `O9 unit that never answers AT#IR and never sends IS00 still serves unannounced Android phone with zero crashes`() {
        val daemon = GocsdkDaemon()
        val aaLeases = ArrayList<ZjSharedStream.Lease>()
        val incoming = java.util.ArrayDeque<ByteArray>()
        val ctrl = object : ZjControlPort {
            override fun read(timeoutMs: Int) = incoming.poll() ?: ByteArray(0)
            // Unit accepts AT#IR / AT#VR silently and NEVER sends IS00 or re-announces on AT#IR!
            override fun write(bytes: ByteArray) = true
            override fun close() = Unit
        }
        val router = ZjModuleRouter(
            openControl = { ctrl },
            openData = { daemon.open() },
            mayArm = { true },
            carPlayWanted = { true },
            onAndroidAuto = { aaLeases += it },
            onCarPlay = { _, _ -> },
            log = {},
            retire = { s, replaced -> if (replaced) s.close() },
        )
        try {
            // Unannounced Android phone binds without IS00; unit never answers AT#IR
            daemon.bound = GocsdkDaemon.Phone(iphone = false, addr = "02AA00000001")
            var t = 100_000L
            while (t < 110_000L) {
                daemon.now = t
                router.step(t)
                daemon.tick()
                t += 100L
            }
            assertEquals("6s Android Auto fallback must still serve an unannounced Android phone (O9)", 1, aaLeases.size)
            org.junit.Assert.assertNull("zero gocsdk crashes when unit never answers AT#IR or IS00", daemon.crash)
        } finally {
            router.close()
            daemon.allSockets.forEach { it.eof() }
        }
    }
}
