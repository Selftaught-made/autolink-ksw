// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.connection.carplaynative.ksw

import com.andrerinas.openheadunit.app.CarPlayScreenRaise
import com.andrerinas.openheadunit.device.DeviceProfiles
import com.andrerinas.openheadunit.device.ReverseCameraHold
import com.andrerinas.openheadunit.device.TengshiReverseSource
import com.andrerinas.openheadunit.utils.AppLog
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 0.26 and 0.27: the AVIN's reverse, read from its own status service (`ccd`), behind the real reverse hold, the real CarPlay
 * raise and the device-hack choice. The readings are the ones the AVIN gave on 2026-12-17 (1 in reverse, 0 after);
 * how fast the unit gives them and what the camera does is for the car.
 */
class KswReverseTest {
    private var t = 200_000L
    private var reading: ((Int?, Long) -> Unit)? = null
    private var sourceStops = 0
    private val hold = ReverseCameraHold()
    private val hack = KswReverseCameraHack(object : TengshiReverseSource {
        override fun start(onReading: (Int?, Long) -> Unit) { reading = onReading }
        override fun stop() { sourceStops++ }
        override fun askStockScreen() = error("the KSW hack never asks for the unit's camera")
    }, hold) { t }
    private var session: Any? = null
    private var raised = 0
    private val replays = ArrayList<Pair<ReverseCameraHold.Owed, String>>()
    private val raise = CarPlayScreenRaise(
        reverseHeld = { hold.holds(t) },
        markOwed = { hold.markOwed(opensProjection = true) },
        session = { session },
        raise = { raised++ },
    )
    private val posted = ArrayList<() -> Unit>()
    private val logs = ArrayList<String>()
    private val previousLogger = AppLog.LOGGER

    init {
        AppLog.LOGGER = object : AppLog.Logger {
            override fun println(priority: Int, tag: String, msg: String) { logs += msg }
        }
        // As the service: the CarPlay raise first, else what the hold owes Android Auto.
        hold.onRaiseOwed = { owed, cause -> posted += { if (!raise.reverseEnded()) replays += owed to cause } }
        hack.start()
    }

    @After fun restoreLogger() { AppLog.LOGGER = previousLogger }

    private fun runPosted() { val now = posted.toList(); posted.clear(); now.forEach { it() } }
    private fun read(value: Int?) { reading!!(value, t) }
    /** Readings every 250 ms, as the source ticks, until [ms] passed. */
    private fun readFor(value: Int?, ms: Long) { val end = t + ms; while (t < end) { t += 250; read(value) } }
    private fun reverseOn() = read(1)
    private fun reverseOff() { read(0); readFor(0, ReverseCameraHold.RELEASE_SETTLE_MS) }

    @Test
    fun `a KSW unit gets the KSW reverse hold by itself, never beside the Tengshi one`() {
        val picked = DeviceProfiles.automaticHacks(tengshiReverseOn = false, kswUnit = true)
        assertEquals(listOf(KswReverseCameraHack.ID), picked.map { it.id })
        assertTrue(DeviceProfiles.automaticHacks(tengshiReverseOn = true, kswUnit = true).isEmpty())
        assertTrue(DeviceProfiles.automaticHacks(tengshiReverseOn = false, kswUnit = false).isEmpty())
        // On the JVM there is no KSW status service: not a KSW unit.
        assertFalse(KswReverseCameraHack.applies())
    }

    @Test
    fun `reverse holds an automatic raise, which comes once reverse read 0 and settled`() {
        read(0)
        session = "wireless" to 0
        reverseOn()
        assertTrue(hold.holds(t))
        assertFalse(raise.request(automatic = true))
        read(0)
        assertTrue("held while reverse settles", hold.holds(t))
        runPosted()
        assertEquals(0, raised)
        readFor(0, ReverseCameraHold.RELEASE_SETTLE_MS)
        runPosted()
        assertEquals(1, raised)
        assertTrue(logs.any { "reverse reads 0 -> 1" in it })
    }

    @Test
    fun `a service that stops answering in reverse never releases the hold, a fresh 0 does`() {
        read(0)
        session = "wireless" to 0
        reverseOn()
        raise.request(automatic = true)
        // 0.26 released after 60 s of silence; 0.27 holds for as long as the unit says nothing.
        readFor(null, 10 * 60_000L)
        assertTrue(hold.holds(t))
        assertEquals(ReverseCameraHold.Status.UNAVAILABLE, hold.status(t))
        runPosted()
        assertEquals(0, raised)
        assertEquals(1, logs.count { "reverse is unavailable" in it })
        reverseOff()
        runPosted()
        assertEquals("released by the 0 alone", 1, raised)
        assertEquals(1, logs.count { "known again" in it })
    }

    @Test
    fun `a 0 that goes stale is unavailable and holds, and the next fresh 0 releases at once`() {
        read(0)
        session = "wireless" to 0
        assertEquals(ReverseCameraHold.Status.NOT_REVERSE, hold.status(t))
        readFor(null, KswReverseCameraHack.FRESH_MS)
        assertEquals(ReverseCameraHold.Status.UNAVAILABLE, hold.status(t))
        assertFalse("not known: an automatic raise waits", raise.request(automatic = true))
        assertTrue("a user's raise does not", raise.request(automatic = false))
        assertEquals(1, raised)
        t += 250; read(0)
        assertFalse("no settle after a stale 0: it was no reverse", hold.holds(t))
        runPosted()
        assertEquals("the held raise comes once", 2, raised)
    }

    @Test
    fun `an answer lost now and then does not make the reverse unavailable`() {
        read(0)
        session = "wireless" to 0
        repeat(40) { t += 250; read(if (it % 4 == 3) null else 0) }
        assertEquals(ReverseCameraHold.Status.NOT_REVERSE, hold.status(t))
        assertTrue(raise.request(automatic = true))
        assertTrue(logs.none { "unavailable" in it })
    }

    @Test
    fun `the service coming back in reverse keeps holding until its 0`() {
        read(0)
        session = "wired" to 1
        reverseOn()
        raise.request(automatic = true)
        readFor(null, 30_000)
        readFor(1, 2_000)
        assertEquals(ReverseCameraHold.Status.REVERSE, hold.status(t))
        runPosted()
        assertEquals(0, raised)
        reverseOff()
        runPosted()
        assertEquals(1, raised)
    }

    @Test
    fun `a flapping service logs a bounded number of lines`() {
        read(0)
        repeat(50) { readFor(null, KswReverseCameraHack.FRESH_MS + 250); t += 250; read(0) }
        assertTrue(logs.count { "unavailable" in it || "known again" in it } <= 10)
    }

    @Test
    fun `MainUI's hold keeps its own rules when armed without a fresh window`() {
        val tengshi = ReverseCameraHold()
        tengshi.arm(0L)
        assertTrue(tengshi.holds(ReverseCameraHold.FIRST_READING_LIMIT_MS - 1))
        assertFalse("its first reading is waited for 2 s only", tengshi.holds(ReverseCameraHold.FIRST_READING_LIMIT_MS))
        tengshi.record(1, 3_000L)
        assertTrue(tengshi.holds(3_000L + ReverseCameraHold.STALE_MS - 1))
        assertFalse("its reading stands 1 s", tengshi.holds(3_000L + ReverseCameraHold.STALE_MS))
    }

    @Test
    fun `an answer after a silence in reverse keeps the hold, and its 0 releases it`() {
        read(0)
        session = "wired" to 1
        reverseOn()
        raise.request(automatic = true)
        readFor(null, 5_000)
        reverseOn()
        readFor(null, 5_000)
        assertTrue(hold.holds(t))
        reverseOff()
        runPosted()
        assertEquals(1, raised)
    }

    @Test
    fun `quick reverse changes give one raise, after the last reverse`() {
        read(0)
        session = "wireless" to 2
        reverseOn()
        raise.request(automatic = true)
        repeat(3) {
            t += 250; read(0)
            t += 250; reverseOn()
        }
        runPosted()
        assertEquals("never over the camera", 0, raised)
        reverseOff()
        runPosted()
        assertEquals(1, raised)
        reverseOn(); reverseOff(); runPosted()
        assertEquals("nothing owed any more", 1, raised)
    }

    @Test
    fun `the owed raise belongs to the session that asked, not one that replaced it`() {
        read(0)
        session = "wireless" to 0
        reverseOn()
        raise.request(automatic = true)
        session = "wireless" to 1
        reverseOff()
        runPosted()
        assertEquals(0, raised)
        assertEquals("the hold's own replay goes on for Android Auto", listOf(ReverseCameraHold.Owed.PROJECTION), replays.map { it.first })
        assertEquals("reverse read 0", replays.single().second)
    }

    @Test
    fun `an automatic raise with no reverse comes at once, and a user's raise always does`() {
        read(0)
        session = "wireless" to 0
        assertTrue(raise.request(automatic = true))
        reverseOn()
        assertTrue(raise.request(automatic = false))
        assertEquals(2, raised)
        reverseOff(); runPosted()
        assertEquals(2, raised)
    }

    @Test
    fun `until the first answer the hold stands, however long, and the first 0 releases it`() {
        session = "wireless" to 0
        assertFalse(raise.request(automatic = true))
        readFor(null, KswReverseCameraHack.FRESH_MS - 250)
        assertTrue("the start's own wait is not logged", logs.none { "unavailable" in it })
        readFor(null, 60_000)
        runPosted()
        assertEquals("0.26 raised after 2 s with nothing known", 0, raised)
        assertEquals(1, logs.count { "reverse is unavailable" in it && "last none" in it })
        t += 250; read(0)
        runPosted()
        assertEquals(1, raised)
        assertTrue(replays.isEmpty())
    }

    @Test
    fun `a first answer of 1 holds until reverse ends`() {
        session = "wireless" to 0
        raise.request(automatic = true)
        t += 250; read(1)
        readFor(1, 5_000)
        runPosted()
        assertEquals(0, raised)
        reverseOff()
        runPosted()
        assertEquals(1, raised)
    }

    @Test
    fun `stop disarms the hold, ends the source and ignores late readings`() {
        reverseOn()
        hack.stop()
        hack.stop()
        assertFalse(hold.armed)
        assertFalse(hold.holds(t))
        assertEquals(1, sourceStops)
        read(1)
        assertFalse(hold.holds(t))
    }

    @Test
    fun `the reader reports reverse, says once that the service is silent, and logs the unit's mode around reverse`() {
        var clock = 0L
        val values = HashMap<String, Int?>()
        var calls = 0
        val reader = KswReverseReader({ key -> calls++; values[key] }, { clock })
        fun tick(): Int? = reader.reverse().also { reader.diagnose() }
        values[KswStatus.REVERSE] = 0
        values[KswStatus.LAST_MODE] = 0
        values[KswStatus.SCREEN_SWITCH] = 1
        assertEquals(0, tick())
        assertEquals("one call a tick outside reverse", 1, calls)
        values[KswStatus.REVERSE] = 1
        assertEquals(1, tick())
        assertTrue(logs.any { "lastMode 0, screenSwitch 1 (reverse 1)" in it })
        values[KswStatus.REVERSE] = 0
        clock += 250
        assertEquals(0, tick())
        values[KswStatus.LAST_MODE] = 7
        clock += 5_000
        tick()
        assertTrue(logs.any { "lastMode 7, screenSwitch 1 (reverse 0)" in it })
        clock += KswReverseReader.DIAGNOSE_MS
        calls = 0
        tick()
        assertEquals("back to one call a tick", 1, calls)
        values[KswStatus.REVERSE] = null
        assertEquals(null, tick())
        assertEquals(null, tick())
        assertEquals(1, logs.count { "status service did not answer" in it })
    }

    @Test
    fun `a slow diagnostic read changes no reading and turns the diagnostics off`() {
        var clock = 0L
        var reverse: Int? = 1
        var modeReads = 0
        val reader = KswReverseReader({ key ->
            when (key) {
                KswStatus.REVERSE -> reverse
                else -> { modeReads++; clock += 400; 3 }
            }
        }, { clock })
        assertEquals(1, reader.reverse())
        reader.diagnose()
        assertFalse(reader.diagnosing)
        assertEquals(1, logs.count { "slow to read" in it })
        reverse = 0
        clock += 250
        assertEquals(0, reader.reverse())
        reader.diagnose()
        assertEquals("not read again", 2, modeReads)
    }

    @Test
    fun `a diagnostic read that never returns holds up no reading, and the diagnostics end bounded`() {
        var clock = 0L
        val stuck = java.util.concurrent.CountDownLatch(1)
        val diagEntered = java.util.concurrent.CountDownLatch(1)
        val modeReads = java.util.concurrent.atomic.AtomicInteger(0)
        var reverseReads = 0
        val reader = KswReverseReader({ key ->
            when (key) {
                KswStatus.REVERSE -> { reverseReads++; 1 }
                else -> { modeReads.incrementAndGet(); diagEntered.countDown(); stuck.await(); 0 }
            }
        }, { clock })
        val made = ArrayList<java.util.concurrent.ThreadPoolExecutor>()
        val source = KswReverseSource(reader, { clock }, {
            java.util.concurrent.ThreadPoolExecutor(1, 1, 0L, java.util.concurrent.TimeUnit.MILLISECONDS, java.util.concurrent.LinkedBlockingQueue()) { r ->
                Thread(r).apply { isDaemon = true }
            }.also { made += it }
        })
        val worker = java.util.concurrent.Executors.newSingleThreadExecutor()
        try {
            assertEquals("every tick has its reading", 1, source.tick(worker))
            assertTrue("diag thread must enter read before timeout ticks advance", diagEntered.await(2, java.util.concurrent.TimeUnit.SECONDS))
            clock += 250
            repeat(39) {
                assertEquals("every tick has its reading", 1, source.tick(worker))
                clock += 250
            }
            assertEquals(40, reverseReads)
            assertEquals("one diagnostics thread", 1, made.size)
            assertEquals("one diagnostic read, nothing queued behind it", 1, modeReads.get())
            assertEquals("nothing waits in its queue", 0, made.single().queue.size)
            assertFalse(reader.diagnosing)
            assertEquals(1, logs.count { "not answered in" in it })
        } finally {
            stuck.countDown()
            worker.shutdownNow()
            made.forEach { it.shutdownNow() }
        }
    }

    @Test
    fun `the diagnostics run on their own thread and only while they are wanted`() {
        var clock = 0L
        var reverse = 0
        val threads = HashSet<String>()
        val reader = KswReverseReader({ key ->
            threads += Thread.currentThread().name + if (key == KswStatus.REVERSE) ":reverse" else ":diag"
            if (key == KswStatus.REVERSE) reverse else 0
        }, { clock })
        val made = ArrayList<java.util.concurrent.ExecutorService>()
        val source = KswReverseSource(reader, { clock }, {
            java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "diag").apply { isDaemon = true } }.also { made += it }
        })
        val worker = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "call").apply { isDaemon = true } }
        try {
            repeat(4) { source.tick(worker); clock += 250 }
            assertTrue("no diagnostics thread outside reverse", made.isEmpty())
            reverse = 1
            repeat(4) { source.tick(worker); clock += 250 }
            made.single().submit { }.get(2, java.util.concurrent.TimeUnit.SECONDS)
            assertEquals(setOf("call:reverse", "diag:diag"), threads)
        } finally {
            worker.shutdownNow()
            made.forEach { it.shutdownNow() }
        }
    }

    @Test
    fun `a raise held because the answer went stale between two ticks comes once the next tick reads 0`() {
        read(0)
        session = "wireless" to 0
        // No tick for a while (a late tick, a busy main thread): the 0 goes stale before anybody saw the hold stand.
        t += KswReverseCameraHack.FRESH_MS + 500
        assertFalse(raise.request(automatic = true))
        t += 250; read(0)
        runPosted()
        assertEquals("0.27 lost this raise", 1, raised)
        t += 250; read(0); runPosted()
        assertEquals("once", 1, raised)
    }

    @Test
    fun `a raise held over a stale answer waits on when the next tick reads reverse`() {
        read(0)
        session = "wireless" to 0
        t += KswReverseCameraHack.FRESH_MS + 500
        assertFalse(raise.request(automatic = true))
        t += 250; read(1)
        readFor(1, 3_000)
        runPosted()
        assertEquals("never over the camera", 0, raised)
        reverseOff()
        runPosted()
        assertEquals(1, raised)
    }

    @Test
    fun `a tick's null on the hack only lets the answer age`() {
        read(1)
        readFor(null, KswReverseCameraHack.FRESH_MS - 250)
        assertEquals(ReverseCameraHold.Status.REVERSE, hold.status(t))
        readFor(null, 250)
        assertEquals(ReverseCameraHold.Status.UNAVAILABLE, hold.status(t))
        assertTrue(hold.holds(t))
    }
}
