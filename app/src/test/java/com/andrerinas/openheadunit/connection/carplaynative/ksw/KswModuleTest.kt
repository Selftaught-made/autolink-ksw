// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.connection.carplaynative.ksw

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class KswModuleTest {
    private val time = AtomicLong(100_000)
    private val lines = LinkedBlockingQueue<String>()
    private val readers = AtomicInteger()
    private val mostReaders = AtomicInteger()
    private val controls = AtomicInteger()
    private val toPhone = ByteArrayOutputStream()
    private val fromPhone = LinkedBlockingQueue<ByteArray>()
    private val opened = AtomicInteger()
    private val iphones = CopyOnWriteArrayList<ZjSharedStream.Lease>()
    private val modules = ArrayList<KswModule>()

    private fun control() = object : ZjControlPort {
        init { mostReaders.accumulateAndGet(readers.incrementAndGet(), ::maxOf); controls.incrementAndGet() }
        override fun read(timeoutMs: Int) = lines.poll(2, TimeUnit.MILLISECONDS)?.toByteArray() ?: ByteArray(0)
        override fun write(bytes: ByteArray): Boolean { if (String(bytes).contains("AT#IR")) present?.let(lines::add); return true }
        override fun close() { readers.decrementAndGet() }
    }
    /** The phone that is on the module: like the real one, it is announced again after AT#IR. */
    @Volatile private var present: String? = null

    private fun data(): ZjSharedStream {
        opened.incrementAndGet()
        return ZjSharedStream(object : InputStream() {
            override fun read() = throw UnsupportedOperationException()
            override fun read(b: ByteArray, off: Int, len: Int): Int = fromPhone.take().let { it.copyInto(b, off); if (it.isEmpty()) -1 else it.size }
        }, toPhone) { fromPhone.add(ByteArray(0)) }
    }

    private fun module(busy: () -> Boolean = { false }) =
        KswModule(::control, ::data, busy, { iphones += it }, {}, time::get).also { modules += it }

    private fun await(what: String, condition: () -> Boolean) {
        val end = System.nanoTime() + 5_000_000_000
        while (!condition()) { assertTrue(what, System.nanoTime() < end); Thread.sleep(2) }
    }

    @After fun close() { KswModule.androidAuto = null; KswModule.androidAutoLive = null; modules.forEach { it.close() }; fromPhone.add(ByteArray(0)); allGone() }

    @Test fun handoffRetainsCallIdentityUntilProjectionEnds() {
        val live = java.util.concurrent.atomic.AtomicBoolean(false)
        val m = module { live.get() }
        assertFalse(m.preservePhone())
        await("control line") { readers.get() == 1 }
        Thread.sleep(50)
        lines.add("IS100123456789ABIE\r\n")
        m.ready()
        await("phone leased") { iphones.size == 1 && KswModule.sessionPhone(true) != null }
        live.set(true)
        assertTrue(m.preservePhone())
        iphones.single().close()
        await("router has retired the lease") { time.addAndGet(10); !iphones.single().active }
        Thread.sleep(50)
        assertTrue("the socket stays open", m.socketLive)
        assertEquals("01:23:45:67:89:AB", KswModule.sessionPhone(true))
        assertNull(KswModule.sessionPhone(false))
        m.forgetPhone()
        await("identity cleared") { KswModule.sessionPhone(true) == null }
    }

    @Test
    fun `the socket is left alone until CarPlay is ready, and an iPhone seen before that is served then`() {
        val m = module()
        await("control line") { readers.get() == 1 }
        Thread.sleep(50)
        lines.add("IS100123456789ABIE\r\n")
        await("read") { lines.isEmpty() }
        Thread.sleep(50)
        assertEquals(0, opened.get())
        m.ready()
        await("served") { iphones.size == 1 }
        assertTrue(m.socketOpened)
    }

    @Test
    fun `the phone on the module and the last iPhone are told apart`() {
        val m = module()
        m.ready()
        await("armed") { m.socketOpened }
        lines.add("IS000123456789CDIE\r\n")
        await("Android phone") { KswModule.androidConnected }
        lines.add("DT\r\n")
        await("gone") { !KswModule.androidConnected }
        lines.add("IS100123456789ABIE\r\n")
        await("iPhone") { KswModule.iphoneConnected }
        assertEquals("01:23:45:67:89:AB", KswModule.iphoneAddress)
        assertTrue(!KswModule.androidConnected)
        lines.add("DT\r\n")
        await("gone too") { !KswModule.iphoneConnected }
        assertEquals("kept for the phone's next session", "01:23:45:67:89:AB", KswModule.iphoneAddress)
    }

    @Test
    fun `Android Auto gets the socket through the handshake link`() {
        KswModule.androidAuto = { false }
        val m = module().also { it.ready() }
        await("armed") { m.socketOpened }
        assertNull(m.takeAndroidAuto())
        time.addAndGet(ZjModuleRouter.AA_FALLBACK_MS)
        var lease: ZjSharedStream.Lease? = null
        await("offered") { m.takeAndroidAuto()?.let { lease = it } != null }
        assertNull("one offer, one carrier", m.takeAndroidAuto())
        val link = ZjLeaseHandshakeLink(lease!!)
        link.output.write(byteArrayOf(1, 2, 3), 1, 2)
        assertArrayEquals(byteArrayOf(2, 3), toPhone.toByteArray())
        fromPhone.add(byteArrayOf(7, -1))
        assertEquals(7, link.input.read())
        assertEquals(255, link.input.read())
        lines.add("IS100123456789ABIE\r\n")
        await("iPhone takes over") { iphones.size == 1 }
        assertEquals(-1, link.input.read())
    }

    @Test
    fun `while Android Auto or CarPlay is busy the socket is only held open`() {
        val carPlay = java.util.concurrent.atomic.AtomicBoolean()
        KswModule.androidAuto = { true }
        val m = module(carPlay::get).also { it.ready() }
        await("held open") { m.socketOpened }
        lines.add("IS100123456789ABIE\r\n")
        Thread.sleep(100)
        carPlay.set(true)
        KswModule.androidAuto = { false }
        Thread.sleep(100)
        assertEquals(1, opened.get())
        assertEquals("nobody is served", 0, iphones.size)
    }

    @Test
    fun `Android Auto dials itself without a module or when CarPlay does not get ready`() {
        assertNull(KswModule.shared())
        val m = module()
        assertSame(m, KswModule.shared())
        time.addAndGet(KswModule.READY_WAIT_MS)
        assertNull(KswModule.shared())
        m.ready()
        assertSame(m, KswModule.shared())
        m.close()
        assertNull(KswModule.shared())
    }

    @Test
    fun `with an iPhone on the module Android Auto does not dial, until that iPhone is gone`() {
        module()
        await("control line") { readers.get() == 1 }
        Thread.sleep(50)
        time.addAndGet(KswModule.READY_WAIT_MS)
        assertNull(KswModule.shared())
        lines.add("IS100123456789ABIE\r\n")
        await("iPhone seen") { KswModule.shared() != null }
        assertNull(KswModule.shared()?.takeAndroidAuto())
        lines.add("DT\r\n")
        await("iPhone gone") { KswModule.shared() == null }
    }

    @Test
    fun `after CarPlay was closed by the user the module stays Android Auto's source and the contact copy stays stopped`() {
        KswModule.androidAuto = { false }
        val stops = AtomicInteger()
        val m = KswModule(::control, ::data, { false }, { iphones += it }, {}, time::get, { stops.incrementAndGet(); true }).also { modules += it }
        m.ready()
        await("armed") { m.socketOpened }
        lines.add("IS100123456789ABIE\r\n")
        await("served") { iphones.size == 1 }
        m.hold()
        await("let go") { !iphones[0].active }
        time.addAndGet(60_000)
        Thread.sleep(50)
        assertSame(m, KswModule.shared())
        assertTrue(KswModule.iphoneConnected)
        assertNull(m.takeAndroidAuto())
        assertEquals(1, iphones.size)
        val before = stops.get()
        lines.add("DT\r\n")
        await("gone") { !KswModule.iphoneConnected }
        lines.add("IS100123456789ABIE\r\n")
        await("copy stopped for the returning one") { stops.get() > before }
        time.addAndGet(60_000)
        Thread.sleep(50)
        assertEquals("stopped means stopped, also when it comes back", 1, iphones.size)
        present = "IS100123456789ABIE\r\n"
        m.ready()
        time.addAndGet(ZjModuleRouter.REARM_MS)
        await("brought back by the user") { iphones.size == 2 }
    }

    /** A start waits up to a minute for the chip or the network, and the user may close CarPlay meanwhile. */
    @Test
    fun `a start of CarPlay that did not get through closes the module only when nobody needs it`() {
        fun failed(current: Boolean = true, listening: Boolean = false, stoppedByUser: Boolean = false, shutDown: Boolean = false): KswModule? {
            val m = module()
            return m.takeIf { it.startFailed(current, listening, stoppedByUser, shutDown) }.also { assertEquals(it != null, KswModule.shared() === m) }
        }
        assertNull("it just failed", failed())
        assertNull("another one is in use", failed(current = false, listening = true))
        assertNull("the app ends", failed(stoppedByUser = true, shutDown = true))
        assertTrue("a newer start uses it", failed(listening = true) != null)
        val kept = failed(stoppedByUser = true)!!
        kept.hold()
        await("it serves Android Auto and other phones") { kept.socketOpened }
    }

    @Test
    fun `a fault ends neither the module nor the app`() {
        val faults = AtomicInteger(2)
        val said = CopyOnWriteArrayList<String>()
        val m = KswModule(::control, { if (faults.getAndDecrement() > 0) error("broken") else data() }, { false }, { iphones += it }, { said += it }, time::get)
            .also { modules += it }
        m.ready()
        await("armed after the faults") { m.socketOpened }
        assertEquals(2, said.count { "a fault, starting over: IllegalStateException" in it })
        assertEquals(1, readers.get())
        lines.add("IS100123456789ABIE\r\n")
        await("served") { iphones.size == 1 }
    }

    @Test
    fun `during a session the module's word that the phone left does not end Android Auto`() {
        KswModule.androidAuto = { false }
        val m = module().also { it.ready() }
        await("armed") { m.socketOpened }
        lines.add("IS000123456789CDIE\r\n")
        val offers = ArrayList<ZjSharedStream.Lease>()
        await("offered") { m.takeAndroidAuto()?.let(offers::add) == true }
        KswModule.androidAutoLive = { true }
        lines.add("DT\r\n")
        await("told") { !KswModule.androidConnected }
        assertTrue(offers[0].active)
        KswModule.androidAutoLive = null
        lines.add("DT\r\n")
        await("gone") { !offers[0].active }
    }

    @Test
    fun `the next one opens its socket at once, and the old one stays open until then`() {
        val first = module().also { it.ready() }
        await("armed") { first.socketOpened }
        fromPhone.add(byteArrayOf(8))
        await("heard") { fromPhone.isEmpty() }
        Thread.sleep(100)
        module().ready()
        await("the control line changed hands") { controls.get() == 2 }
        Thread.sleep(50)
        lines.add("IS100123456789ABIE\r\n")
        await("iPhone seen") { KswModule.iphoneConnected }
        await("served") { iphones.size == 1 }
        assertEquals(2, opened.get())
        assertEquals(1, mostReaders.get())
    }

    @Test
    fun `a new one takes over only after the old one let go`() {
        val first = module()
        await("first") { readers.get() == 1 }
        val second = module()
        assertSame(second, KswModule.shared())
        first.close()
        assertSame("closing the old one later changes nothing", second, KswModule.shared())
        Thread.sleep(100)
        assertEquals(1, readers.get())
        assertEquals(1, mostReaders.get())
    }

    @Test
    fun `the unit's contact copy is stopped for an iPhone, even before CarPlay is ready, and not for an Android phone`() {
        val stops = AtomicInteger()
        KswModule(::control, ::data, { false }, { iphones += it }, {}, time::get, { stops.incrementAndGet(); true }).also { modules += it }
        await("control line") { readers.get() == 1 }
        Thread.sleep(50)
        lines.add("IS000123456789ABIE\r\n")
        await("read") { lines.isEmpty() }
        Thread.sleep(50)
        assertEquals(0, stops.get())
        lines.add("DT\r\n")
        lines.add("IS100123456789ABIE\r\n")
        await("stopped") { stops.get() == 1 }
        time.addAndGet(2_000)
        await("stopped again") { stops.get() == 2 }
    }

    @Test
    fun `a module made after the one before was closed still waits until it let go of the control line`() {
        val gate = java.util.concurrent.CountDownLatch(1)
        val slow = KswModule({
            object : ZjControlPort {
                init { mostReaders.accumulateAndGet(readers.incrementAndGet(), ::maxOf) }
                override fun read(timeoutMs: Int): ByteArray { gate.await(); return ByteArray(0) }
                override fun write(bytes: ByteArray) = true
                override fun close() { readers.decrementAndGet() }
            }
        }, ::data, { false }, { iphones += it }, {}, time::get).also { modules += it }
        await("control line") { readers.get() == 1 }
        slow.close()
        module()
        Thread.sleep(300)
        assertEquals("the new one does not read while the old one still does", 0, controls.get())
        gate.countDown()
        await("handed over") { controls.get() == 1 && readers.get() == 1 }
        assertEquals(1, mostReaders.get())
    }

    /** Waits for every module of the test to end, so that none of them holds the module in the next test. */
    private fun allGone() {
        val end = System.nanoTime() + 15_000_000_000
        while (modules.any { !it.gone } && System.nanoTime() < end) Thread.sleep(5)
        assertTrue("every module of the test ended", modules.all { it.gone })
    }

    @Test
    fun `three generations - one closed before it opened anything does not let the third open the socket beside the first`() {
        val first = module().also { it.ready() }
        await("armed") { first.socketOpened }
        fromPhone.add(byteArrayOf(8))
        await("heard") { fromPhone.isEmpty() }
        Thread.sleep(100)
        first.close()
        val second = module()
        second.close()
        await("the second one ended") { second.gone }
        val third = module().also { it.ready() }
        await("the first one let go") { first.gone }
        await("the third one opens it then") { opened.get() == 2 }
        // Set by the module right after the open returned.
        await("the third one says so") { third.socketOpened }
        assertEquals(1, mostReaders.get())
    }

    @Test
    fun `three generations - one closed while it waited for the control line does not let the third read beside the first`() {
        val gate = java.util.concurrent.CountDownLatch(1)
        val slow = KswModule({
            object : ZjControlPort {
                init { mostReaders.accumulateAndGet(readers.incrementAndGet(), ::maxOf) }
                override fun read(timeoutMs: Int): ByteArray { gate.await(); return ByteArray(0) }
                override fun write(bytes: ByteArray) = true
                override fun close() { readers.decrementAndGet() }
            }
        }, ::data, { false }, { iphones += it }, {}, time::get).also { modules += it }
        await("control line") { readers.get() == 1 }
        slow.close()
        val second = module()
        second.close()
        await("the second one ended without reading") { second.gone }
        module()
        Thread.sleep(300)
        assertEquals("the third one does not read while the first one still does", 0, controls.get())
        gate.countDown()
        await("handed over") { controls.get() == 1 && readers.get() == 1 }
        assertEquals(1, mostReaders.get())
    }

    @Test
    fun `the data socket has one owner - no module opens it while the Android Auto carrier holds it, and the other way round`() {
        val carrier = Any()
        assertTrue(ZjSocketOwner.take(carrier))
        try {
            module().ready()
            Thread.sleep(300)
            assertEquals("not while the carrier holds it", 0, opened.get())
        } finally {
            ZjSocketOwner.give(carrier)
        }
        // After a refused open the module waits its usual pause before it tries again.
        time.addAndGet(60_000)
        await("opened once the carrier let go") { opened.get() == 1 }
        assertFalse("the carrier does not get it while the module holds it", ZjSocketOwner.take(carrier))
    }

    @Test
    fun `a control line whose close fails still lets the next one in`() {
        val bad = KswModule({
            object : ZjControlPort {
                init { readers.incrementAndGet() }
                override fun read(timeoutMs: Int) = lines.poll(2, TimeUnit.MILLISECONDS)?.toByteArray() ?: ByteArray(0)
                override fun write(bytes: ByteArray) = true
                override fun close() { readers.decrementAndGet(); throw IllegalStateException("the driver") }
            }
        }, ::data, { false }, { iphones += it }, {}, time::get).also { modules += it }
        await("control line") { readers.get() == 1 }
        bad.close()
        await("it ended even so") { bad.gone }
        module()
        await("the next one reads") { controls.get() == 1 }
    }

    @Test
    fun `R4-11 a module whose end of hold throws still retires, and one whose thread died is never handed out`() {
        val live = java.util.concurrent.atomic.AtomicBoolean(true)
        val m = KswModule(::control, ::data, { live.get() }, { iphones += it }, {}, time::get, onCarPlayLive = { if (!it) throw IllegalStateException("told late") })
            .also { modules += it }
        await("control line") { readers.get() == 1 }
        Thread.sleep(100)
        m.close()
        await("retired although the last callback threw") { m.gone }
        assertEquals("the control line was let go of", 0, readers.get())
        // A thread that ends by an error, not by a close, takes itself out of the registry.
        val dead = KswModule({ throw StackOverflowError("driver") }, ::data, { false }, { iphones += it }, {}, time::get).also { modules += it }
        await("its thread ended") { dead.gone }
        assertTrue("a dead module is not the shared one", KswModule.shared() !== dead)
    }

    @Test
    fun `clearIphone clears KswModule iphoneConnected without waiting for DT`() {
        val m = module().also { it.ready() }
        await("armed") { m.socketOpened }
        lines.add("IS100123456789ABIE\r\n")
        await("iPhone connected") { KswModule.iphoneConnected }
        m.hold()
        await("let go") { !iphones[0].active }
        assertTrue(KswModule.iphoneConnected)
        KswModule.clearIphone()
        await("stale iPhone cleared") { !KswModule.iphoneConnected }
    }
}
