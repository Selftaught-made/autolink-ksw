// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.connection.carplaynative.wireless

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.Closeable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** The start parts as the wireless manager uses them, over three starts and the stops between them. */
class StartPartsTest {
    private class Part(val name: String) : Closeable {
        var closed = 0
        override fun close() { closed++ }
    }

    private class Runner(val name: String, private val gate: CountDownLatch? = null) : StartParts.Runner {
        var started = 0
        var stopped = 0
        override fun start() { gate?.await(); started++ }
        override fun stop() { stopped++ }
    }

    private val owner = StartOwner()
    private val parts = StartParts<Part, Part, Part, Runner>(owner)

    @Test fun handoffRequiresOriginalRunnerAndIdentityAndStopsOnlyOnce() {
        val id = start("projection")
        val first = Runner("first")
        val next = Runner("next")
        parts.startRunner(id, first)
        assertFalse(parts.handoff(id, first) { false })
        assertEquals(0, first.stopped)
        parts.startRunner(id, next)
        assertFalse(parts.handoff(id, first) { error("stale") })
        assertFalse(parts.handoff(id - 1, next) { error("old start") })
        assertEquals(0, next.stopped)
        assertTrue(parts.handoff(id, next) { true })
        assertFalse(parts.handoff(id, next) { error("duplicate") })
        parts.stopRunner()
        assertEquals(1, next.stopped)
        assertNull(parts.runner)
    }

    /** One start: what the manager publishes for it. */
    private fun start(name: String): Int {
        val started = owner.generation.get()
        assertTrue(parts.publishServer(started, Part("$name server")))
        assertTrue(parts.publishMdns(started, Part("$name mdns")))
        assertTrue(parts.publishBluetooth(started, Part("$name bluetooth")))
        return started
    }

    @Test
    fun `a late iPhone of an older start neither stops nor replaces the runner of a newer one, over three starts`() {
        val first = start("first")
        assertTrue(parts.startRunner(first, Runner("first")))
        parts.retire()!!.close()
        val second = start("second")
        parts.retire()!!.close()
        val third = start("third")
        val current = Runner("third")
        assertTrue(parts.startRunner(third, current))
        for (old in listOf(first, second)) {
            val late = Runner("late")
            assertFalse(parts.startRunner(old, late))
            assertEquals("a late one never starts", 0, late.started)
        }
        assertEquals("the current runner was not stopped", 0, current.stopped)
        assertSame(current, parts.runner)
        assertFalse("an event of an older server stops nothing", parts.stopRunnerOf(second))
        assertEquals(0, current.stopped)
    }

    @Test
    fun `a failed older start ends neither a newer start nor its parts`() {
        val first = start("first")
        parts.retire()!!.close()
        val second = start("second")
        val server = parts.server!!
        assertNull("the failure of the first one ends nothing", parts.retire(onlyIf = first))
        assertTrue(parts.admits(second))
        assertSame(server, parts.server)
        assertEquals(0, server.closed)
        val retired = parts.retire(onlyIf = second)
        assertNotNull("a failure of the current one does end it", retired)
        retired!!.close()
        assertEquals(1, server.closed)
        val third = start("third")
        assertNull(parts.retire(onlyIf = second))
        assertTrue(parts.admits(third))
    }

    @Test
    fun `each start's parts are closed once, by its own stop only`() {
        val made = ArrayList<List<Part>>()
        repeat(3) { n ->
            start("start $n")
            made += listOf(parts.server!!, parts.mdns!!, parts.bluetooth!!)
            parts.retire()!!.close()
            made.forEach { it.forEach { p -> assertEquals(p.name, 1, p.closed) } }
        }
        assertNull(parts.server)
        assertNull(parts.mdns)
        assertNull(parts.bluetooth)
    }

    @Test
    fun `a start that a stop overtook publishes nothing, and nothing of it stays`() {
        val first = owner.generation.get()
        parts.retire()!!.close()
        assertFalse(parts.publishServer(first, Part("late server")))
        assertFalse(parts.publishModuleIphone(first) {})
        assertNull(parts.server)
        assertNull(parts.moduleIphone)
    }

    @Test(timeout = 5_000)
    fun `a stop while a runner starts waits for it and then stops it, so no runner is left running`() {
        val started = start("first")
        val gate = CountDownLatch(1)
        val runner = Runner("slow", gate)
        val starter = Thread { parts.startRunner(started, runner) }.apply { start() }
        while (starter.state != Thread.State.WAITING) Thread.sleep(1)
        val stopper = Thread { parts.retire()?.close() }.apply { start() }
        stopper.join(200)
        assertTrue("the stop waits for the start of the runner", stopper.isAlive)
        gate.countDown()
        starter.join(2_000)
        stopper.join(2_000)
        assertEquals(1, runner.started)
        assertEquals("stopped by the stop that came while it started", 1, runner.stopped)
        assertNull(parts.runner)
    }

    @Test
    fun `channels are closed once, after their requests, and after the bound when the framework never answers`() {
        val closed = ArrayList<String>()
        val later = ArrayList<() -> Unit>()
        val channels = P2pChannels<String>({ closed += it }, { _, then -> later += then; {} })
        channels.retire("idle")
        assertEquals(listOf("idle"), closed)
        channels.asked("create")
        channels.retire("create")
        assertEquals("not while its creation is unanswered", listOf("idle"), closed)
        channels.asked("create")
        channels.answered("create")
        assertEquals("not while the removal after it is unanswered", 1, closed.size)
        channels.answered("create")
        assertEquals(listOf("idle", "create"), closed)
        channels.asked("silent")
        channels.retire("silent")
        assertEquals(2, closed.size)
        later.forEach { it() }
        assertEquals("closed after the bound", listOf("idle", "create", "silent"), closed)
        channels.answered("silent")
        channels.answered("silent")
        channels.retire("silent")
        later.forEach { it() }
        assertEquals("never twice", 3, closed.size)
    }

    @Test(timeout = 5_000)
    fun `a wake that comes before the wait is not missed, and a stop ends the wait at once`() {
        val kick = Kick()
        val seen = kick.seen()
        kick.kick()
        val t = System.nanoTime()
        assertTrue(kick.await(seen, 60_000) { true })
        assertTrue(System.nanoTime() - t < TimeUnit.SECONDS.toNanos(1))
        var wanted = true
        val waiter = Thread { kick.await(kick.seen(), 60_000) { wanted } }.apply { start() }
        Thread.sleep(50)
        wanted = false
        kick.kick()
        waiter.join(1_000)
        assertFalse(waiter.isAlive)
    }

    @Test
    fun `an iPhone that reconnects within one start replaces its runner, and the one before is stopped, three times`() {
        val started = start("one")
        val runners = (1..3).map { Runner("r$it") }
        runners.forEach { assertTrue(parts.startRunner(started, it)) }
        assertEquals("each one before was stopped once", listOf(1, 1, 0), runners.map { it.stopped })
        assertSame(runners.last(), parts.runner)
        parts.retire()!!.close()
        assertEquals("and the stop stops the last", 1, runners.last().stopped)
    }

    /** The manager's session over the start parts, as the manager runs it: accept, the server's end, a stop. */
    private class Media {
        val opened = ArrayList<Int>()
        val closed = ArrayList<Int>()
    }

    private val slot = SessionSlot<Int, Int>(waitMs = 2_000)
    private val media = Media()
    private fun accept(started: Int) = slot.accept(started, { owner.isCurrent(started) }) { media.opened += started; started }
    /** What the manager's stop does after its retire: ends only a session of a start that was stopped. */
    private fun stopEnds() = slot.end({ it != owner.generation.get() }) { of, _ -> media.closed += of }

    @Test(timeout = 10_000)
    fun `an old stop's slow teardown never closes the session a newer start accepted, over three starts`() {
        val first = start("first")
        assertEquals(SessionSlot.Accept.ACCEPTED, accept(first))
        val inTeardown = CountDownLatch(1)
        val letGo = CountDownLatch(1)
        parts.retire()!!.close()
        val stopper = Thread {
            slot.end({ it != owner.generation.get() }) { of, _ -> inTeardown.countDown(); letGo.await(5, TimeUnit.SECONDS); media.closed += of }
        }.apply { start() }
        assertTrue(inTeardown.await(5, TimeUnit.SECONDS))
        val second = start("second")
        var secondAccepted: SessionSlot.Accept? = null
        val connection = Thread { secondAccepted = accept(second) }.apply { start() }
        Thread.sleep(100)
        assertTrue("the new connection waits for the old teardown", connection.isAlive)
        letGo.countDown()
        stopper.join(2_000)
        connection.join(2_000)
        assertEquals(SessionSlot.Accept.ACCEPTED, secondAccepted)
        assertFalse("an old server's end does not end the newer session", slot.end({ it == first }) { of, _ -> media.closed += of })
        assertFalse("nor a second run of the old stop", stopEnds())
        parts.retire()!!.close()
        assertTrue(stopEnds())
        val third = start("third")
        assertEquals(SessionSlot.Accept.ACCEPTED, accept(third))
        assertEquals(listOf(first, second, third), media.opened)
        assertEquals("each closed once, by its own end", listOf(first, second), media.closed)
        assertEquals(third, slot.start)
    }

    @Test
    fun `a connection whose start was stopped after its event looked is not accepted, or is ended by that stop`() {
        val first = start("first")
        // The event looked before the stop; it accepts after it.
        assertTrue(parts.admits(first))
        parts.retire()!!.close()
        assertEquals(SessionSlot.Accept.STALE, accept(first))
        assertFalse(slot.active)
        // The event accepted just before the stop: the stop's end finds it.
        val second = start("second")
        assertEquals(SessionSlot.Accept.ACCEPTED, accept(second))
        parts.retire()!!.close()
        assertTrue(stopEnds())
        assertFalse(slot.active)
        assertEquals(listOf(second), media.closed)
        assertEquals(listOf(second), media.opened)
    }

    @Test(timeout = 20_000)
    fun `a start and a stop at the same time never admit two starts with one generation`() {
        val running = java.util.concurrent.atomic.AtomicBoolean(false)
        val admitted = java.util.concurrent.ConcurrentHashMap<Int, Int>()
        val go = CountDownLatch(1)
        val starters = (1..2).map {
            Thread { go.await(); repeat(20_000) { owner.admitStart(running)?.let { g -> admitted.merge(g, 1, Int::plus) } } }.apply { start() }
        }
        val stopper = Thread { go.await(); repeat(20_000) { owner.retire(null) { running.set(false) } } }.apply { start() }
        go.countDown()
        (starters + stopper).forEach { it.join(15_000) }
        assertTrue("some starts were admitted", admitted.isNotEmpty())
        assertEquals("every generation admitted at most once", emptyMap<Int, Int>(), admitted.filterValues { it > 1 })
    }

    @Test
    fun `R4-09 more than seventeen retired channels are each closed once, also by a late timer, and a closed one takes no request`() {
        val closed = ArrayList<Any>()
        val timers = ArrayList<() -> Unit>()
        val cancelled = ArrayList<() -> Unit>()
        val channels = P2pChannels<Any>({ closed += it }, { _, then -> timers += then; { cancelled += then } })
        val first = Any()
        assertTrue(channels.asked(first))
        channels.retire(first)
        channels.retire(first)
        assertEquals("one timer for a channel retired twice", 1, timers.size)
        channels.answered(first)
        assertEquals(listOf(first), closed)
        assertEquals("its timer was cancelled", 1, cancelled.size)
        // Many more channels are closed meanwhile; no bounded history forgets the first one.
        repeat(40) { channels.retire(Any()) }
        assertEquals(41, closed.size)
        timers.forEach { it() }
        assertEquals("the late timer closes nothing a second time", 41, closed.size)
        assertFalse("a closed channel takes no request", channels.asked(first))
        channels.answered(first)
        channels.retire(first)
        assertEquals(41, closed.size)
        assertTrue(channels.isClosed(first))
    }

    @Test
    fun `R4-09 a request that could not be made gives its count back, and a close that throws is reported once and not tried again`() {
        val failures = ArrayList<Any>()
        var closes = 0
        val channels = P2pChannels<Any>({ closes++; throw IllegalStateException("gone") }, { _, _ -> {} }, failed = { ch, _ -> failures += ch })
        val ch = Any()
        assertTrue(channels.asked(ch))
        // The submission threw: the caller gives the count back.
        channels.answered(ch)
        assertFalse(channels.pending(ch))
        channels.retire(ch)
        assertEquals(1, closes)
        assertEquals(listOf(ch), failures)
        channels.retire(ch)
        channels.answered(ch)
        assertEquals("never tried again on a handle that may be reused", 1, closes)
    }

    @Test
    fun `R4-01 a slot keyed by connection re-keys a second connection of one start and refuses another start's until it ended`() {
        val keys = SessionSlot<SessionKey, String>(waitMs = 100)
        val a = SessionKey(1, 1)
        assertEquals(SessionSlot.Accept.ACCEPTED, keys.accept(a, { true }, joins = { it.start == 1 }) { "one" })
        val b = SessionKey(1, 2)
        assertEquals(SessionSlot.Accept.ALREADY, keys.accept(b, { true }, joins = { it.start == 1 }) { error("not opened twice") })
        assertFalse("the first connection's end ends nothing", keys.end({ it == a }) { _, _ -> })
        assertEquals(SessionSlot.Accept.BUSY, keys.accept(SessionKey(2, 3), { true }, joins = { it.start == 2 }) { "two" })
        assertTrue(keys.isLive(b))
        val ended = ArrayList<Pair<SessionKey, String>>()
        assertTrue(keys.end({ it == b }) { k, l -> ended += k to l })
        assertEquals(listOf(b to "one"), ended)
        assertTrue("an open that throws leaves no session", runCatching { keys.accept(SessionKey(2, 3), { true }) { error("half open") } }.isFailure)
        assertEquals(null, keys.start)
    }
}
