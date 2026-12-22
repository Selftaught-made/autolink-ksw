package com.andrerinas.openheadunit.connection.carplaynative.airplay

import com.andrerinas.openheadunit.aap.protocol.Channel
import com.andrerinas.openheadunit.connection.carplaybox.CarPlayBoxAudioFormat
import com.andrerinas.openheadunit.connection.carplaynative.codec.PlistValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.Closeable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class AudioLifecycleTest {
    @Test
    fun `a stream replaced many times leaves nothing held by its connection`() {
        val own = Resources()
        repeat(1_000) {
            val group = own.child()
            group.track(Closeable { })
            group.close()
        }
        assertEquals(0 to 0, own.held())
        own.close()
    }

    @Test
    fun `a thread that ended leaves the list, and a close after a spawn always sees the thread`() {
        val group = Resources()
        val done = CountDownLatch(1)
        group.spawn("t") { done.countDown() }
        assertTrue(done.await(2, TimeUnit.SECONDS))
        val until = System.nanoTime() + 2_000_000_000
        while (group.held().second != 0 && System.nanoTime() < until) Thread.sleep(5)
        assertEquals(0, group.held().second)
        val stopped = CountDownLatch(1)
        group.spawn("u") { try { Thread.sleep(60_000) } catch (_: InterruptedException) { stopped.countDown() } }
        group.close()
        assertTrue(stopped.await(2, TimeUnit.SECONDS))
    }

    @Test
    fun `only the stream that wrote last frees its channel`() {
        val formats = AudioChannelFormats()
        val old = Any()
        val new = Any()
        val f = CarPlayBoxAudioFormat.Format(24_000, 1)
        assertTrue(formats.needsConfigure(7, f, old))
        assertFalse(formats.needsConfigure(7, f, new))
        assertFalse("the old one is no longer the owner", formats.release(7, old))
        assertTrue(formats.release(7, new))
        assertTrue("free for any format again", formats.needsConfigure(7, f, new))
    }

    @Test
    fun `calls and Siri get the voice channel whatever their codec, media does not`() {
        val pcm = AirPlayAudioRouting.formatFor(0x10)
        assertEquals(Channel.ID_AU2, AirPlayAudioRouting.channelFor(100, pcm, "telephony"))
        assertEquals(Channel.ID_AU2, AirPlayAudioRouting.channelFor(100, pcm, "speechRecognition"))
        assertEquals(Channel.ID_AUD, AirPlayAudioRouting.channelFor(100, pcm, "media"))
        assertEquals(Channel.ID_AUD, AirPlayAudioRouting.channelFor(102, pcm, "media"))
    }

    @Test
    fun `without a working AAC-ELD our microphone is offered in PCM only`() {
        val config = InfoPlist.Config(
            deviceName = "Unit", deviceId = "AA:BB:CC:DD:EE:FF", btMac = "11:22:33:44:55:66", sourceVersion = "320.17",
            model = "Unit", manufacturer = "Maker", hevc = false, main = InfoPlist.Display(1280, 720),
            entertainmentSampleRate = 48000, disableAudioOutput = false, oemLabel = "App", rightHandDrive = false,
            appearanceSetting = 1, offerMainHighMedia = true, offerOpus = false, wirelessMediaAudio = true, offerEld = false,
        )
        val formats = (InfoPlist.build(config)["audioFormats"] as PlistValue.Items).items.map { it as PlistValue.Dict }
        val inputs = formats.mapNotNull { it["audioInputFormats"]?.asLong }
        assertTrue(inputs.isNotEmpty())
        for (bits in inputs) for (bit in 0 until 63) if (bits and (1L shl bit) != 0L) {
            assertEquals("bit $bit", AirPlayAudioRouting.Codec.LPCM, AirPlayAudioRouting.formatFor(1L shl bit).codec)
        }
    }

    @Test(timeout = 10_000)
    fun `a thread that ignores its interrupt stays held, with its group in the parent, until it really ends`() {
        val parent = Resources()
        val child = parent.child()
        val release = CountDownLatch(1)
        val started = CountDownLatch(1)
        child.spawn("stubborn") {
            started.countDown()
            while (true) try { release.await(); break } catch (_: InterruptedException) { /* ignored, as a driver may */ }
        }
        started.await()
        child.close()
        assertEquals("still running after the close", 1, child.held().second)
        assertEquals("the parent still holds the group", 1, parent.held().first)
        release.countDown()
        val end = System.nanoTime() + 5_000_000_000
        while ((child.held().second != 0 || parent.held().first != 0) && System.nanoTime() < end) Thread.sleep(5)
        assertEquals(0, child.held().second)
        assertEquals("let go of once the thread ended", 0, parent.held().first)
    }

    @Test
    fun `without a working AAC-ELD decoder the phone's sounds are offered in PCM only`() {
        val config = InfoPlist.Config(
            deviceName = "Unit", deviceId = "AA:BB:CC:DD:EE:FF", btMac = "11:22:33:44:55:66", sourceVersion = "320.17",
            model = "Unit", manufacturer = "Maker", hevc = false, main = InfoPlist.Display(1280, 720),
            entertainmentSampleRate = 48000, disableAudioOutput = false, oemLabel = "App", rightHandDrive = false,
            appearanceSetting = 1, offerMainHighMedia = true, offerOpus = false, wirelessMediaAudio = true, offerEld = false, eldOutput = false,
        )
        val formats = (InfoPlist.build(config)["audioFormats"] as PlistValue.Items).items.map { it as PlistValue.Dict }
        for (entry in formats.filter { it["type"]?.asLong != 102L }) {
            val bits = entry["audioOutputFormats"]!!.asLong!!
            assertTrue(bits != 0L)
            for (bit in 0 until 63) if (bits and (1L shl bit) != 0L) {
                assertEquals("bit $bit", AirPlayAudioRouting.Codec.LPCM, AirPlayAudioRouting.formatFor(1L shl bit).codec)
            }
        }
    }

    @Test(timeout = 10_000)
    fun `a stream of a closed connection never reaches the sink of the next session, over three sessions`() {
        // The sink is one object for all sessions, as the manager's is; each session opens and closes it.
        val lifetime = java.util.concurrent.atomic.AtomicInteger()
        val writes = java.util.concurrent.ConcurrentHashMap<Int, Int>()
        val inWrite = CountDownLatch(1)
        val letGo = CountDownLatch(1)
        val stop = java.util.concurrent.atomic.AtomicBoolean()
        val lingering = ArrayList<Thread>()
        for (session in 1..3) {
            lifetime.set(session)
            val connection = Resources()
            // A stream thread that ignores its interrupt and goes on after the close, as a stuck receiver may.
            lingering += Thread {
                while (!stop.get()) {
                    connection.whileOpen {
                        val life = lifetime.get()
                        if (session == 1 && life == 1) { inWrite.countDown(); letGo.await(5, TimeUnit.SECONDS) }
                        writes.merge(life * 10 + session, 1, Int::plus)
                    }
                }
            }.apply { isDaemon = true; start() }
            if (session == 1) {
                assertTrue(inWrite.await(5, TimeUnit.SECONDS))
                val closing = Thread { connection.close() }.apply { start() }
                Thread.sleep(100)
                assertTrue("the close waits for the sink call under way", closing.isAlive)
                letGo.countDown()
                closing.join(2_000)
                assertFalse(closing.isAlive)
            } else {
                Thread.sleep(50)
                connection.close()
            }
        }
        Thread.sleep(100)
        stop.set(true)
        lingering.forEach { it.join(2_000) }
        assertEquals("each stream wrote only into its own session's sink", emptySet<Int>(), writes.keys.filter { it / 10 != it % 10 }.toSet())
        assertTrue(writes.keys.containsAll(listOf(11, 22, 33)))
    }
}
