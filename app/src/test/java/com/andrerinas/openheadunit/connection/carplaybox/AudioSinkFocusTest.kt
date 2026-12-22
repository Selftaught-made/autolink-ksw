// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.connection.carplaybox

import com.andrerinas.openheadunit.aap.protocol.AudioConfigs
import com.andrerinas.openheadunit.aap.protocol.Channel
import com.andrerinas.openheadunit.connection.carplaynative.airplay.AudioChannelFormats
import com.andrerinas.openheadunit.decoder.audio.AudioDecoder
import com.andrerinas.openheadunit.decoder.audio.AudioTrackWrapper
import com.andrerinas.openheadunit.utils.Settings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.whenever
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch

/** The real CarPlay audio sink, with the player and Android's audio focus stood in for. */
@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, sdk = [28])
class AudioSinkFocusTest {
    private class Focus : BoxAudioFocus {
        val events = CopyOnWriteArrayList<String>()
        @Volatile var gate: CountDownLatch? = null
        override fun request(stream: Int, focusGain: Int) { events += "request $stream"; gate?.await() }
        override fun abandon() { events += "abandon" }
    }

    private val session = AudioDecoder.PlaybackSession(AudioDecoder.PlaybackCallbacks())
    private val track = mock<com.andrerinas.openheadunit.decoder.audio.AudioTrackWrapper>()
    private val decoder = mock<AudioDecoder> {
        on { openSession(any()) } doReturn session
        // A player is there once started: the sink looks for it before it asks for the focus.
        on { getTrack(any(), any()) } doReturn track
    }
    private val settings = mock<Settings> { on { enableAudioSink } doReturn true; on { audioLatencyMultiplier } doReturn 1 }
    private val focus = Focus()
    private val sink = AudioDecoderBoxSink(decoder, settings, focus)
    private val format = CarPlayBoxAudioFormat.Format(48_000, 2)
    private fun asked(channel: Int) = "request ${AudioConfigs.stream(channel, settings)}"

    @Test
    fun `music, a call, music again - the music gets its focus back and the call's player stops`() {
        sink.open()
        sink.configure(Channel.ID_AUD, format)
        sink.configure(Channel.ID_AU2, format)
        sink.ended(Channel.ID_AU2)
        assertEquals(listOf(asked(Channel.ID_AUD), asked(Channel.ID_AU2), asked(Channel.ID_AUD)), focus.events)
        verify(decoder, times(2)).stop(eq(Channel.ID_AU2), eq(session))
    }

    @Test
    fun `nothing asks for the focus after the close, not even an end or a configure that come late`() {
        sink.open()
        sink.configure(Channel.ID_AUD, format)
        sink.configure(Channel.ID_AU2, format)
        sink.close()
        sink.ended(Channel.ID_AU2)
        sink.configure(Channel.ID_AUD, format)
        assertEquals("abandon", focus.events.last())
        assertEquals(1, focus.events.count { it == "abandon" })
    }

    @Test(timeout = 5_000)
    fun `a close while an end asks for the focus comes after it, so the focus is let go last`() {
        sink.open()
        sink.configure(Channel.ID_AUD, format)
        sink.configure(Channel.ID_AU2, format)
        val gate = CountDownLatch(1)
        focus.gate = gate
        val ending = Thread { sink.ended(Channel.ID_AU2) }.apply { start() }
        while (focus.events.size < 3) Thread.sleep(1)
        val closing = Thread { sink.close() }.apply { start() }
        closing.join(100)
        assertTrue("the close waits for the end", closing.isAlive)
        gate.countDown()
        ending.join(2_000)
        closing.join(2_000)
        assertEquals("abandon", focus.events.last())
    }

    @Test
    fun `a configure that fails is tried again, and an older stream's end does not undo a newer stream's channel`() {
        val formats = AudioChannelFormats()
        val old = Any()
        val new = Any()
        var tries = 0
        assertTrue(runCatching { formats.configureIfNeeded(7, format, old) { tries++; error("no player") } }.isFailure)
        assertTrue("tried again", formats.configureIfNeeded(7, format, old) { tries++ })
        assertEquals(2, tries)
        assertFalse(formats.configureIfNeeded(7, format, new) { tries++ })
        var ended = 0
        assertFalse(formats.release(7, old) { ended++ })
        assertEquals("the newer stream keeps its channel", 0, ended)
        assertTrue(formats.release(7, new) { ended++ })
        assertEquals(1, ended)
    }

    @Test
    fun `R4-07 a player that did not start asks for no focus, the lease says it failed, and the next try plays`() {
        val other = AudioDecoder.PlaybackSession(AudioDecoder.PlaybackCallbacks())
        var started = false
        val failing = mock<AudioDecoder> {
            on { openSession(any()) } doReturn other
            on { getTrack(any(), any()) } doAnswer { if (started) track else null }
        }
        val sink = AudioDecoderBoxSink(failing, settings, focus)
        sink.open()
        val lease = sink.lease()
        assertTrue("taken for failed, not for done", runCatching { lease.configure(Channel.ID_AU2, format) }.isFailure)
        assertTrue("no focus for a player that is not there", focus.events.isEmpty())
        assertFalse("the channel's player is reported gone, so it is configured again", lease.live(Channel.ID_AU2))
        started = true
        lease.configure(Channel.ID_AU2, format)
        assertEquals(listOf(asked(Channel.ID_AU2)), focus.events)
        assertTrue(lease.live(Channel.ID_AU2))
    }

    @Test
    fun `R4-04 a lease of a closed session reaches neither the next session's players nor its focus`() {
        val first = AudioDecoder.PlaybackSession(AudioDecoder.PlaybackCallbacks())
        val second = AudioDecoder.PlaybackSession(AudioDecoder.PlaybackCallbacks())
        var next = first
        val dec = mock<AudioDecoder> {
            on { openSession(any()) } doAnswer { next.also { next = second } }
            on { getTrack(any(), any()) } doReturn track
        }
        val sink = AudioDecoderBoxSink(dec, settings, focus)
        sink.open()
        val old = sink.lease()
        old.configure(Channel.ID_AUD, format)
        sink.close()
        sink.open()
        val before = focus.events.toList()
        old.configure(Channel.ID_AUD, format)
        old.write(Channel.ID_AUD, ByteArray(4), 0, 4)
        old.ended(Channel.ID_AUD)
        assertEquals("no focus change from the old session's stream", before, focus.events.toList())
        verify(dec, org.mockito.kotlin.never()).decode(any(), any(), any(), any(), eq(second), any())
        verify(dec, org.mockito.kotlin.never()).decode(any(), any(), any(), any(), eq(second), any(), any())
        verify(dec, org.mockito.kotlin.never()).start(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), eq(second), any())
        verify(dec, times(1)).decode(any(), any(), any(), any(), eq(first), any(), any())
    }

    @Test(timeout = 10_000)
    fun `R4-06 a video lease of a stopped projection decodes nothing, and the stop waits for a decode in the decoder, bounded`() {
        val video = mock<com.andrerinas.openheadunit.decoder.video.VideoDecoder>()
        val inside = CountDownLatch(1)
        val release = CountDownLatch(1)
        org.mockito.kotlin.doAnswer { inside.countDown(); while (true) try { release.await(); break } catch (_: InterruptedException) {}; Unit }
            .whenever(video).decode(any(), any(), any(), any(), any(), org.mockito.kotlin.anyOrNull(), any())
        val sink = VideoDecoderBoxSink(video)
        val old = sink.lease()
        val decoding = Thread { old.decode(ByteArray(3), 0, 3) }.apply { start() }
        assertTrue(inside.await(2, java.util.concurrent.TimeUnit.SECONDS))
        val t = System.nanoTime()
        sink.stop("projection ended")
        val waited = System.nanoTime() - t
        assertTrue("waited for the decode in the decoder", waited >= java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(900))
        assertTrue("bounded", waited < java.util.concurrent.TimeUnit.SECONDS.toNanos(3))
        verify(video).stop("projection ended")
        release.countDown()
        decoding.join(2_000)
        old.decode(ByteArray(3), 0, 3)
        verify(video, times(1)).decode(any(), any(), any(), any(), any(), org.mockito.kotlin.anyOrNull(), any())
        val fresh = sink.lease()
        fresh.decode(ByteArray(3), 0, 3)
        verify(video, times(2)).decode(any(), any(), any(), any(), any(), org.mockito.kotlin.anyOrNull(), any())
    }

    /** A decoder whose channel [top] gets no player, or throws, while [failing]; [hang] holds its start. */
    private class Rig(top: Int, throws: Boolean, session: AudioDecoder.PlaybackSession, track: com.andrerinas.openheadunit.decoder.audio.AudioTrackWrapper) {
        val failing = java.util.concurrent.atomic.AtomicBoolean(false)
        @Volatile var hang: CountDownLatch? = null
        val entered = CountDownLatch(1)
        val decoder = mock<AudioDecoder> {
            on { openSession(any()) } doReturn session
            on { getTrack(any(), any()) } doAnswer { if (failing.get() && it.getArgument<Int>(0) == top) null else track }
        }
        init {
            doAnswer {
                hang?.let { h -> entered.countDown(); h.await() }
                if (throws && failing.get() && it.getArgument<Int>(0) == top) throw IllegalStateException("AudioTrack did not initialise")
                Unit
            }.whenever(decoder).start(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        }
    }

    @Test
    fun `R5-5 a channel holding the focus whose new player does not come up gives the focus back, for every pair of music, guidance and system or voice`() {
        val channels = listOf(Channel.ID_AUD, Channel.ID_AU1, Channel.ID_AU2)
        for (base in channels) for (top in channels) for (throws in listOf(false, true)) {
            if (base == top) continue
            val rig = Rig(top, throws, session, track)
            val f = Focus()
            val s = AudioDecoderBoxSink(rig.decoder, settings, f)
            s.open()
            s.configure(base, format)
            s.configure(top, format)
            rig.failing.set(true)
            val replaced = runCatching { s.configure(top, CarPlayBoxAudioFormat.Format(44_100, 2)) }
            val what = "$base under $top, ${if (throws) "the player throws" else "no player"}"
            assertEquals(what, throws, replaced.isFailure)
            assertEquals(what, listOf(asked(base), asked(top), asked(base)), f.events.toList())
            // A short stream on the failed channel that ends: nothing to give back, the focus stays with the one playing.
            s.ended(top)
            assertEquals(what, 3, f.events.size)
            // The player comes back on the next try, and the channel holds the focus again until its end.
            rig.failing.set(false)
            s.configure(top, format)
            s.ended(top)
            assertEquals(what, listOf(asked(base), asked(top), asked(base), asked(top), asked(base)), f.events.toList())
        }
    }

    @Test
    fun `R5-5 a short stream whose first player does not come up changes nothing of the focus the music holds`() {
        val rig = Rig(Channel.ID_AU1, throws = false, session, track)
        val s = AudioDecoderBoxSink(rig.decoder, settings, focus)
        s.open()
        s.configure(Channel.ID_AUD, format)
        rig.failing.set(true)
        s.configure(Channel.ID_AU1, format)
        s.ended(Channel.ID_AU1)
        assertEquals(listOf(asked(Channel.ID_AUD)), focus.events.toList())
    }

    @Test
    fun `R5-3 a decoder whose close throws still leaves the sink closed, with the focus given up and no write reaching the old session`() {
        val dec = mock<AudioDecoder> {
            on { openSession(any()) } doReturn session
            on { getTrack(any(), any()) } doReturn track
            on { closeSession(any()) } doThrow IllegalStateException("native close failed")
        }
        val s = AudioDecoderBoxSink(dec, settings, focus)
        s.open()
        s.configure(Channel.ID_AUD, format)
        val old = s.lease()
        assertTrue(runCatching { s.close() }.isFailure)
        assertEquals("abandon", focus.events.last())
        s.write(Channel.ID_AUD, ByteArray(4), 0, 4)
        old.configure(Channel.ID_AUD, format)
        s.ended(Channel.ID_AUD)
        verify(dec, org.mockito.kotlin.never()).decode(any(), any(), any(), any(), any(), any())
        assertEquals(listOf(asked(Channel.ID_AUD), "abandon"), focus.events.toList())
    }

    @Test(timeout = 10_000)
    fun `R5-3 a close waits for a configure that is inside the platform's player, is not cut short, and gives the focus up last`() {
        val rig = Rig(Channel.ID_AU2, throws = false, session, track)
        val s = AudioDecoderBoxSink(rig.decoder, settings, focus)
        s.open()
        s.configure(Channel.ID_AUD, format)
        val hang = CountDownLatch(1)
        rig.hang = hang
        val configuring = Thread { s.configure(Channel.ID_AU2, format) }.apply { start() }
        assertTrue(rig.entered.await(2, java.util.concurrent.TimeUnit.SECONDS))
        val closing = Thread { s.close() }.apply { start() }
        closing.join(500)
        assertTrue("the close waits for the call in the player", closing.isAlive)
        hang.countDown()
        configuring.join(2_000)
        closing.join(2_000)
        assertFalse(closing.isAlive)
        assertEquals("abandon", focus.events.last())
        // The next session's open comes after that close, never in between.
        verify(rig.decoder, times(1)).closeSession(session)
    }

    @Test(timeout = 10_000)
    fun `RC7-01 RC8-01 already-admitted stale write blocked on AudioDecoder monitor cannot write to replacement track in same PlaybackSession`() {
        val decoder = AudioDecoder()
        val sink = AudioDecoderBoxSink(decoder, settings, focus)
        sink.open()
        val old = sink.lease()
        val tracksField = AudioDecoder::class.java.getDeclaredField("audioTracks").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val map = tracksField.get(decoder) as java.util.concurrent.ConcurrentHashMap<Int, AudioTrackWrapper>
        val playingField = AudioDecoderBoxSink::class.java.getDeclaredField("playing").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val playing = playingField.get(sink) as MutableSet<Int>

        val channel = Channel.ID_AUD
        val oldTrack = mock<AudioTrackWrapper> { on { isOutputOwnerAlive() } doReturn true }
        val newTrack = mock<AudioTrackWrapper> { on { isOutputOwnerAlive() } doReturn true }
        map[channel] = oldTrack
        playing.add(channel)

        val oldPcm = byteArrayOf(4, 5)
        val newPcm = byteArrayOf(6, 7)
        val worker = Thread({ old.write(channel, oldPcm, 0, 2) }, "test-stale-pcm")
        val replacement: BoxAudioSink
        synchronized(decoder) {
            worker.start()
            val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(3)
            while (worker.state != Thread.State.BLOCKED && System.nanoTime() < deadline) Thread.sleep(1)
            assertEquals("old write must be blocked on AudioDecoder monitor after passing Leased pre-check", Thread.State.BLOCKED, worker.state)
            assertTrue(
                "old write must be parked inside production AudioDecoder.decode",
                worker.stackTrace.any { it.className.endsWith(".AudioDecoder") && it.methodName == "decode" },
            )
            replacement = sink.lease()
            verify(oldTrack, times(1)).stopPlayback()
            assertFalse("detached old track must be removed from audioTracks", map.containsKey(channel))
            map[channel] = newTrack
            playing.add(channel)
            // Superseded ended() and newly started write() must be complete no-ops.
            old.ended(channel)
            assertEquals(newTrack, map[channel])
            verify(newTrack, org.mockito.kotlin.never()).stopPlayback()
            old.write(channel, byteArrayOf(8, 9), 0, 2)
            verify(newTrack, org.mockito.kotlin.never()).write(any<ByteArray>(), any(), any(), any())
        }
        worker.join(3_000)
        assertFalse("worker must finish cleanly", worker.isAlive)
        // RC8-01: the already-admitted stale write MUST NOT reach newTrack after resuming on AudioDecoder monitor!
        verify(newTrack, org.mockito.kotlin.never()).write(org.mockito.kotlin.same(oldPcm), any(), any(), any())

        // Replacement lease writes and ends normally.
        replacement.write(channel, newPcm, 0, 2)
        verify(newTrack, times(1)).write(org.mockito.kotlin.same(newPcm), eq(0), eq(2), any())
        replacement.ended(channel)
        verify(newTrack, times(1)).stopPlayback()
        sink.close()
    }

    @Test(timeout = 10_000)
    fun `RC8-04 wedged old track stopPlayback does not stall replacement lease acquisition beyond bounded wait`() {
        val decoder = AudioDecoder()
        val sink = AudioDecoderBoxSink(decoder, settings, focus)
        sink.open()
        sink.lease()
        val tracksField = AudioDecoder::class.java.getDeclaredField("audioTracks").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val map = tracksField.get(decoder) as java.util.concurrent.ConcurrentHashMap<Int, AudioTrackWrapper>
        val playingField = AudioDecoderBoxSink::class.java.getDeclaredField("playing").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val playing = playingField.get(sink) as MutableSet<Int>

        val enteredStop = CountDownLatch(1)
        val releaseStop = CountDownLatch(1)
        val stopped = CountDownLatch(1)
        val wedgedTrack = mock<AudioTrackWrapper> {
            on { isOutputOwnerAlive() } doReturn true
            on { stopPlayback() } doAnswer {
                enteredStop.countDown()
                releaseStop.await(5, java.util.concurrent.TimeUnit.SECONDS)
                stopped.countDown()
                Unit
            }
        }
        map[Channel.ID_AUD] = wedgedTrack
        playing.add(Channel.ID_AUD)

        val t0 = System.nanoTime()
        sink.lease()
        val elapsedMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)
        assertTrue("lease() must return promptly even when old stopPlayback() is wedged, took ${elapsedMs}ms", elapsedMs < 400L)
        assertFalse("wedged track must already be detached from audioTracks", map.containsKey(Channel.ID_AUD))
        assertTrue(enteredStop.await(2, java.util.concurrent.TimeUnit.SECONDS))
        releaseStop.countDown()
        assertTrue("wedged track retirement must still complete asynchronously", stopped.await(2, java.util.concurrent.TimeUnit.SECONDS))
        sink.close()
    }
}
