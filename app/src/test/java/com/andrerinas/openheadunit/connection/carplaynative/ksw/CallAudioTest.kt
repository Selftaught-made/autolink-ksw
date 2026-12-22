// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.connection.carplaynative.ksw

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch

class CallAudioTest {
    private fun bytes(vararg v: Int) = v.map { it.toByte() }.toByteArray()

    @Test
    fun `the AAC-ELD config names type 39, the rate, the channels and the packet length`() {
        // 11111 000111 0110 0001 1 000 0 0000: type 39, 24 kHz, mono, 480 samples.
        assertArrayEquals(bytes(0xF8, 0xEC, 0x30, 0x00), AacEld.specificConfig(24_000, 1, 480))
        // 11111 000111 0011 0010 0 000 0 0000: type 39, 48 kHz, stereo, 512 samples.
        assertArrayEquals(bytes(0xF8, 0xE6, 0x40, 0x00), AacEld.specificConfig(48_000, 2, 512))
        assertEquals(listOf(480, 480, 512), listOf(0, 1024, 512).map(AacEld::frames))
    }

    @Test
    fun `an Opus packet is 20 ms and its header names one channel at 48 kHz`() {
        assertEquals(listOf(320, 480, 960), listOf(16_000, 24_000, 48_000).map(Opus::frames))
        val rest = bytes(1, 1, 0x38, 0x01, 0x80, 0xBB, 0, 0, 0, 0, 0)
        assertArrayEquals("OpusHead".toByteArray() + rest, Opus.head())
    }

    private class Tape(private val late: Int, private val silent: Boolean = false) : VoiceEncoder, VoiceDecoder {
        var fed = 0
        var closed = 0
        override val sampleRate = Opus.RATE
        override val channels = 1
        override fun encode(pcm: ByteArray) = if (fed++ < late) emptyList() else listOf(Encoded(pcm, 0))
        override fun decode(packet: ByteArray) = if (silent) ByteArray(packet.size) else packet
        override fun close() { closed++ }
    }

    @Test
    fun `Opus is offered only when a tone comes through this unit's codecs`() {
        Opus.forget()
        val mute = Tape(late = 0, silent = true)
        assertFalse(Opus.works({ mute }, { mute }))
        assertEquals("both are let go", 2, mute.closed)
        val dead = Tape(late = 1_000)
        assertFalse(Opus.works({ dead }, { dead }))
        assertFalse(Opus.works({ throw java.io.IOException("no Opus encoder") }, { dead }))
        assertEquals("the decoder that did open too", 3, dead.closed)
        assertFalse("a codec that hangs does not hold up CarPlay", Opus.works({ Thread.sleep(60_000); dead }, { dead }, limitMs = 50))
        val until = System.nanoTime() + 2_000_000_000
        while (Thread.getAllStackTraces().keys.any { it.name == "carplay-opus-test" && it.isAlive }) {
            assertTrue("the test that was too slow is ended", System.nanoTime() < until)
            Thread.sleep(5)
        }
        val good = Tape(late = 3)
        assertTrue(Opus.works({ good }, { good }))
        assertTrue("asked once only", Opus.works({ throw AssertionError() }, { throw AssertionError() }))
        assertTrue(good.fed < 10)
    }

    @Test
    fun `Opus is tested at every rate our microphone is offered at, and one that fails is enough to refuse it`() {
        Opus.forget()
        val rates = mutableListOf<Int>()
        val good = Tape(late = 0)
        assertTrue(Opus.works({ rates += it; good }, { good }))
        assertEquals(listOf(16_000, 24_000, 48_000), rates)
        Opus.forget()
        assertFalse(Opus.works({ if (it == 48_000) Tape(late = 1_000) else good }, { good }))
        Opus.forget()
    }

    @Test
    fun `AAC-ELD is tested at its offered rates, and the answer is kept`() {
        AacEld.forget()
        val rates = mutableListOf<Int>()
        val good = Tape(late = 0)
        assertTrue(AacEld.works({ rate, _ -> rates += rate; good }, { _, _ -> good }))
        assertEquals("each rate with 480 and 512 samples a packet", listOf(16_000, 16_000, 24_000, 24_000), rates)
        assertTrue("kept", AacEld.works({ _, _ -> throw AssertionError() }, { _, _ -> throw AssertionError() }))
        AacEld.forget()
        assertFalse(AacEld.works({ _, _ -> Tape(late = 1_000) }, { _, _ -> good }))
        AacEld.forget()
    }

    @Test
    fun `a codec that is only behind gets its packet, one that never takes it drops it`() {
        var asked = 0
        var drained = 0
        assertEquals(4, VoiceCodec.admit(8, { if (++asked < 3) -1 else 4 }, { drained++ }))
        assertEquals(2, drained)
        asked = 0
        drained = 0
        assertEquals(-1, VoiceCodec.admit(8, { asked++; -1 }, { drained++ }))
        assertEquals(8 to 7, asked to drained)
    }

    @Test
    fun `a command waits while the unit's Bluetooth starts`() {
        assertTrue(KswBluetoothLine.starting(madeAt = 100_000, now = 100_000))
        assertTrue(KswBluetoothLine.starting(madeAt = 100_000, now = 107_000))
        assertFalse(KswBluetoothLine.starting(madeAt = 100_000, now = 108_000))
        assertFalse("no such socket", KswBluetoothLine.starting(madeAt = 0, now = 1_800_000_000_000))
        assertFalse("the clock was set back", KswBluetoothLine.starting(madeAt = 100_000, now = 90_000))
    }

    @Test
    fun `the microphone peak reads signed little-endian samples`() {
        assertEquals(0, CallMicrophone.peak(ByteArray(16)))
        assertEquals(256, CallMicrophone.peak(bytes(0x00, 0xFF, 0, 0)))
    }

    @Test
    fun `CarPlay comes back over a call screen that opened just before the call was known`() {
        val policy = CallCoverPolicy()
        policy.covered(10_000)
        assertFalse(policy.raise(10_400, false))
        assertFalse(policy.raise(10_900, true))
        assertTrue(policy.raise(11_500, true))
        policy.uncovered()
        assertFalse(policy.raise(13_000, true))
    }

    @Test
    fun `it gives up after three tries in one call and starts anew in the next`() {
        val policy = CallCoverPolicy()
        policy.covered(10_000)
        val tries = (10_000L..30_000L step 400).count { policy.raise(it, true) }
        assertEquals(CallCoverPolicy.MAX_TRIES, tries)
        assertFalse(policy.raise(40_000, false))
        policy.covered(50_000)
        policy.raise(50_100, true)
        assertTrue(policy.raise(51_000, true))
    }

    @Test
    fun `the call screen that opens again at the answer is covered once, the next leave is the user's`() {
        val policy = CallCoverPolicy()
        policy.covered(10_000)
        assertFalse(policy.raise(10_010, true))
        assertTrue(policy.raise(10_700, true))
        policy.uncovered()
        policy.covered(30_000)
        assertEquals(1, (30_000L..40_000L step 400).count { policy.raise(it, true) })
        policy.uncovered()
        policy.covered(50_000)
        assertFalse((50_000L..60_000L step 400).any { policy.raise(it, true) })
    }

    @Test
    fun `whoever left before the call or without one is left alone`() {
        val idle = CallCoverPolicy()
        idle.covered(10_000)
        assertFalse((10_000L..20_000L step 400).any { idle.raise(it, false) })
        // A call that starts long after: the phone app is on top of something else, not of CarPlay.
        assertFalse((20_400L..30_000L step 400).any { idle.raise(it, true) })
    }

    @Test(timeout = 10_000)
    fun `a codec test that hangs is not known, and no second test goes into that codec while the first is still in it`() {
        val release = CountDownLatch(1)
        val calls = java.util.concurrent.atomic.AtomicInteger()
        val stubborn = {
            calls.incrementAndGet()
            while (true) try { release.await(); break } catch (_: InterruptedException) { /* a codec that ignores it */ }
            true
        }
        assertEquals(VoiceProbe.Verdict.UNKNOWN, VoiceProbe.run("Stubborn", 50, test = stubborn))
        assertEquals("still in its codec", VoiceProbe.Verdict.UNKNOWN, VoiceProbe.run("Stubborn", 50, test = stubborn))
        assertEquals("no second thread was put into it", 1, calls.get())
        release.countDown()
        val end = System.nanoTime() + 2_000_000_000
        while (VoiceProbe.run("Stubborn", 500) { true } == VoiceProbe.Verdict.UNKNOWN && System.nanoTime() < end) Thread.sleep(10)
        assertEquals(VoiceProbe.Verdict.WORKS, VoiceProbe.run("Stubborn", 500) { true })
        assertEquals(VoiceProbe.Verdict.FAILS, VoiceProbe.run("Stubborn", 500) { false })
    }

    @Test(timeout = 10_000)
    fun `R4-15 a capture test stuck in AAC-ELD keeps the playback test out of that codec, in both orders, and both recover`() {
        AacEld.forget()
        val release = CountDownLatch(1)
        val stuckIn = java.util.concurrent.atomic.AtomicInteger()
        val stuck: (Int, Int) -> VoiceEncoder = { _, _ ->
            stuckIn.incrementAndGet()
            while (true) try { release.await(); break } catch (_: InterruptedException) {}
            throw IllegalStateException("gone")
        }
        val plain = object : VoiceDecoder {
            override val sampleRate = 48_000
            override val channels = 1
            override fun decode(packet: ByteArray) = packet
            override fun close() = Unit
        }
        val opened = java.util.concurrent.atomic.AtomicInteger()
        val open: (Int, Int) -> VoiceDecoder = { _, _ -> opened.incrementAndGet(); object : VoiceDecoder {
            override val sampleRate = 48_000
            override val channels = 1
            override fun decode(packet: ByteArray) = packet
            override fun close() = Unit
        } }
        assertFalse("the capture test hangs: not known", AacEld.works(makeEncoder = stuck, makeDecoder = { _, _ -> plain }, limitMs = 50))
        assertFalse("playback is not tested while the capture test is in the codec", AacEld.decodes(open, limitMs = 500))
        assertEquals("no thread went into the codec", 0, opened.get())
        release.countDown()
        val end = System.nanoTime() + 3_000_000_000
        var works = false
        while (!works && System.nanoTime() < end) { works = AacEld.decodes(open, limitMs = 500); if (!works) Thread.sleep(10) }
        assertTrue("once the codec is free, playback is tested and known", works)
        assertEquals(4, opened.get())
        // The other order: a playback test that hangs keeps the capture test out.
        AacEld.forget()
        val again = CountDownLatch(1)
        val hangs: (Int, Int) -> VoiceDecoder = { _, _ -> while (true) try { again.await(); break } catch (_: InterruptedException) {}; throw IllegalStateException("gone") }
        val asked = java.util.concurrent.atomic.AtomicInteger()
        assertFalse(AacEld.decodes(hangs, limitMs = 50))
        assertFalse(AacEld.works(makeEncoder = { _, _ -> asked.incrementAndGet(); error("x") }, makeDecoder = { _, _ -> asked.incrementAndGet(); plain }, limitMs = 500))
        assertEquals("the capture test did not go into the codec", 0, asked.get())
        again.countDown()
        AacEld.forget()
    }

    @Test(timeout = 10_000)
    fun `an AAC-ELD test that did not finish is asked again, a clear answer is kept`() {
        AacEld.forget()
        val good = Tape(late = 0)
        assertFalse(AacEld.works({ _, _ -> Thread.sleep(300); good }, { _, _ -> good }, limitMs = 20))
        Thread.sleep(400)
        assertTrue("asked again, not kept as a failure", AacEld.works({ _, _ -> good }, { _, _ -> good }))
        AacEld.forget()
    }

    @Test
    fun `AAC-ELD is offered for the phone's sounds only where its decoder opens here`() {
        AacEld.forget()
        assertFalse(AacEld.decodes({ channels, _ -> if (channels == 2) throw java.io.IOException("no stereo") else Tape(late = 0) }))
        assertFalse("kept", AacEld.decodes({ _, _ -> Tape(late = 0) }))
        AacEld.forget()
        assertFalse("a packet length it does not take", AacEld.decodes({ _, frames -> if (frames == 512) throw java.io.IOException("no 512") else Tape(late = 0) }))
        AacEld.forget()
        val asked = java.util.concurrent.CopyOnWriteArrayList<Pair<Int, Int>>()
        assertTrue(AacEld.decodes({ channels, frames -> asked += channels to frames; Tape(late = 0) }))
        assertEquals(listOf(1 to 480, 1 to 512, 2 to 480, 2 to 512), asked)
        AacEld.forget()
    }

    @Test(timeout = 10_000)
    fun `an AAC-ELD playback test that hangs is not known, offers PCM for now, and is asked again`() {
        AacEld.forget()
        val letGo = java.util.concurrent.CountDownLatch(1)
        // A decoder that hangs in its driver does not answer an interrupt.
        fun hang() { while (true) try { letGo.await(); return } catch (_: InterruptedException) {} }
        assertFalse(AacEld.decodes({ _, _ -> hang(); Tape(late = 0) }, limitMs = 100))
        assertFalse("no second test while the first is still in the decoder", AacEld.decodes({ _, _ -> Tape(late = 0) }, limitMs = 100))
        letGo.countDown()
        Thread.sleep(100)
        assertTrue("asked again", AacEld.decodes({ _, _ -> Tape(late = 0) }, limitMs = 1_000))
        AacEld.forget()
    }
}
