// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.connection.carplaynative.ksw

import com.andrerinas.openheadunit.connection.carplaynative.airplay.AudioPacketOpener
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** The owner of one recording, and the times of the packets it sends. */
class MicrophoneOwnershipTest {
    private val started = AtomicInteger()
    private val stopped = AtomicInteger()

    @Test
    fun `a recording retired before it began never starts`() {
        val handle = CaptureHandle { it() }
        handle.retire()
        assertFalse(handle.begin({ started.incrementAndGet() }, { stopped.incrementAndGet() }))
        assertEquals(0, started.get())
        assertTrue(handle.awaitStopped(0))
    }

    @Test(timeout = 5_000)
    fun `a retire while the recorder starts returns at once, and the recorder is stopped as soon as it started`() {
        val handle = CaptureHandle { it() }
        val inStart = CountDownLatch(1)
        val letStart = CountDownLatch(1)
        var begun: Boolean? = null
        val recorder = Thread { begun = handle.begin({ inStart.countDown(); letStart.await(); started.incrementAndGet() }, { stopped.incrementAndGet() }) }.apply { start() }
        inStart.await()
        val t = System.nanoTime()
        handle.retire()
        assertTrue("retire did not wait for the start", System.nanoTime() - t < TimeUnit.MILLISECONDS.toNanos(500))
        letStart.countDown()
        recorder.join(2_000)
        assertEquals(false, begun)
        assertEquals(1, started.get())
        assertEquals("stopped once, by the recording thread", 1, stopped.get())
        assertTrue(handle.awaitStopped(1_000))
    }

    @Test(timeout = 5_000)
    fun `a stop that never comes back from the driver does not hold up the retire, and the recorder is not released under it`() {
        val background = ArrayList<() -> Unit>()
        val handle = CaptureHandle { background += it }
        assertTrue(handle.begin({ started.incrementAndGet() }, { stopped.incrementAndGet() }))
        handle.retire()
        assertTrue(handle.isRetired)
        assertFalse("its stop has not returned yet", handle.awaitStopped(50))
        background.single()()
        assertTrue(handle.awaitStopped(0))
        assertEquals(1, stopped.get())
        handle.retire()
        assertEquals("a second retire does nothing", 1, background.size)
    }

    @Test
    fun `a stop that throws still counts as returned`() {
        val handle = CaptureHandle { it() }
        assertTrue(handle.begin({}, { throw IllegalStateException("driver") }))
        runCatching { handle.retire() }
        assertTrue(handle.awaitStopped(0))
    }

    @Test
    fun `a packet lost before the next one leaves a gap in the times, not a shift`() {
        val key = ByteArray(32) { it.toByte() }
        val packets = MicrophonePackets(key, 96, 480)
        val sealed = listOf(Encoded(byteArrayOf(1), 0), Encoded(byteArrayOf(3), 960)).map { packets.seal(it.body, it.sample) }
        val opener = AudioPacketOpener(key)
        val opened = sealed.map { opener.open(it, it.size) as AudioPacketOpener.Result.Opened }
        assertEquals("the second block was dropped by the encoder", listOf(0L, 960L), opened.map { it.sample })
        assertEquals("the sequence counts packets", listOf(0, 1), opened.map { it.sequence })
    }

    @Test
    fun `an encoder's packet time gives back the sample it was made from`() {
        for (rate in listOf(16_000, 24_000, 44_100, 48_000)) for (sample in (0L..5_000L) + listOf(1_000_000L, 123_456_789L)) {
            assertEquals("$sample at $rate", sample, VoiceCodec.sampleAt(VoiceCodec.timeOf(sample, rate), rate))
        }
    }

    @Test
    fun `a start that throws leaves nothing to stop, also when a retire came meanwhile, and the end does not wait`() {
        val handle = CaptureHandle { it() }
        val retiring = CountDownLatch(1)
        val thrown = runCatching { handle.begin({ handle.retire(); retiring.countDown(); error("start failed") }, { stopped.incrementAndGet() }) }
        assertTrue(thrown.isFailure)
        assertTrue(handle.awaitStopped(0))
        assertTrue(handle.finish(0))
        val quiet = CaptureHandle { it() }
        assertTrue(runCatching { quiet.begin({ error("start failed") }, { stopped.incrementAndGet() }) }.isFailure)
        assertTrue("its end does not wait for a stop that has nothing to stop", quiet.finish(0))
        assertEquals(0, stopped.get())
    }

    @Test(timeout = 5_000)
    fun `an interrupted recording thread still waits for its stop, stops once, and keeps its interrupt`() {
        val background = java.util.concurrent.LinkedBlockingQueue<() -> Unit>()
        val handle = CaptureHandle { background.add(it) }
        var finished: Boolean? = null
        var stillInterrupted = false
        val recording = Thread {
            assertTrue(handle.begin({ started.incrementAndGet() }, { stopped.incrementAndGet() }))
            Thread.currentThread().interrupt()
            finished = handle.finish(2_000)
            stillInterrupted = Thread.currentThread().isInterrupted
        }.apply { start() }
        val stop = background.poll(2, TimeUnit.SECONDS)!!
        Thread.sleep(50)
        assertTrue("the end waits, the interrupt does not cut it short", recording.isAlive)
        stop()
        recording.join(2_000)
        assertEquals(true, finished)
        assertTrue(stillInterrupted)
        assertEquals(1, stopped.get())
        handle.retire()
        assertTrue("no second stop", background.isEmpty())
    }

    @Test(timeout = 5_000)
    fun `three recordings - the second does not record while the first one's stop still hangs, the third does once it returned`() {
        val mic = MicOwner()
        val hung = ArrayList<() -> Unit>()
        val first = CaptureHandle { hung += it }
        assertTrue(mic.take(0))
        assertTrue(first.begin({}, { stopped.incrementAndGet() }))
        assertFalse("its stop did not return", first.finish(50))
        assertTrue(mic.isHeld)
        assertFalse("the second gives up after its wait", mic.take(100))
        val waiting = Thread { assertTrue("the third waits for it", mic.take(2_000)) }.apply { start() }
        Thread.sleep(50)
        hung.single()()
        assertTrue(first.awaitStopped(0))
        mic.give()
        waiting.join(2_000)
        assertFalse(waiting.isAlive)
        assertTrue(mic.isHeld)
        mic.give()
        assertEquals(1, stopped.get())
    }

    @Test
    fun `a recording whose stream ended while it waited for the microphone takes nothing and keeps its interrupt`() {
        val mic = MicOwner()
        assertTrue(mic.take(0))
        Thread.currentThread().interrupt()
        assertFalse(mic.take(1_000))
        assertTrue(Thread.interrupted())
        mic.give()
        assertFalse(mic.isHeld)
    }

    @Test
    fun `R4-13 a caller that was interrupted, or whose stream was retired, never takes the free microphone, and a waiter retired meanwhile gives up`() {
        val mic = MicOwner()
        Thread.currentThread().interrupt()
        assertFalse("interrupted before: not taken although free", mic.take(1_000))
        assertTrue("the interrupt is kept", Thread.interrupted())
        assertFalse("retired before: not taken", mic.take(1_000) { true })
        assertFalse(mic.isHeld)
        assertTrue(mic.take(10))
        var retired = false
        val gaveUp = CountDownLatch(1)
        val waiter = Thread { if (!mic.take(5_000) { retired }) gaveUp.countDown() }.apply { start() }
        Thread.sleep(100)
        retired = true
        assertTrue("the retired waiter gives up without a wake", gaveUp.await(1, TimeUnit.SECONDS))
        waiter.join(1_000)
        assertTrue("the holder still holds it", mic.isHeld)
        mic.give()
    }

    @Test(timeout = 10_000)
    fun `R4-12 one physical microphone for Android Auto and CarPlay, in both orders, with a stop that hangs`() {
        val mic = PhysicalMicrophone.owner
        // CarPlay's recording holds it while its driver's stop hangs: Android Auto's recorder waits, then is refused.
        assertTrue(mic.take(10))
        val t = System.nanoTime()
        assertFalse("Android Auto is refused while CarPlay's recorder is not released", mic.take(200))
        assertTrue(System.nanoTime() - t >= TimeUnit.MILLISECONDS.toNanos(150))
        // The release comes while the other one waits: it gets it.
        val got = CountDownLatch(1)
        val aa = Thread { if (mic.take(5_000)) got.countDown() }.apply { start() }
        Thread.sleep(100)
        mic.give()
        assertTrue(got.await(2, TimeUnit.SECONDS))
        aa.join(1_000)
        // The other order: Android Auto holds it, CarPlay's handle waits and records nothing until the release.
        val handle = CaptureHandle()
        assertFalse(mic.take(100) { handle.isRetired })
        mic.give()
        assertTrue(mic.take(100) { handle.isRetired })
        mic.give()
        assertFalse(mic.isHeld)
    }

    @Test(timeout = 10_000)
    fun `R4-13 a stop whose thread cannot be made runs on the caller, so the finish is not stranded`() {
        val stops = AtomicInteger()
        val handle = CaptureHandle { throw OutOfMemoryError("unable to create native thread") }
        assertTrue(handle.begin({}, { stops.incrementAndGet() }))
        assertTrue(handle.finish(1_000))
        assertEquals(1, stops.get())
    }
}
