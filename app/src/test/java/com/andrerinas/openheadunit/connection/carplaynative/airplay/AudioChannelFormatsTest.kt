package com.andrerinas.openheadunit.connection.carplaynative.airplay

import com.andrerinas.openheadunit.connection.carplaybox.CarPlayBoxAudioFormat.Format
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioChannelFormatsTest {

    @Test fun aChannelIsConfiguredOnceForOneFormat() {
        val formats = AudioChannelFormats()
        assertTrue(formats.needsConfigure(6, Format(48_000, 2)))
        assertFalse(formats.needsConfigure(6, Format(48_000, 2)))
    }

    @Test fun anotherFormatOnTheSameChannelReconfiguresIt() {
        val formats = AudioChannelFormats()
        formats.needsConfigure(6, Format(48_000, 2))
        assertTrue(formats.needsConfigure(6, Format(16_000, 1)))
        assertTrue(formats.needsConfigure(6, Format(48_000, 2)))
    }

    @Test fun anotherChannelHasItsOwnFormat() {
        val formats = AudioChannelFormats()
        formats.needsConfigure(6, Format(48_000, 2))
        assertTrue(formats.needsConfigure(4, Format(48_000, 2)))
    }

    @Test fun `R4-05 a retired stream neither configures nor writes, also with another format, and its end frees nothing`() {
        val formats = AudioChannelFormats()
        val new = Any()
        val old = Any()
        var configured = 0
        var written = 0
        assertTrue(formats.play(1, Format(48_000, 2), new, live = { true }, configure = { configured++ }) { written++ })
        assertFalse(formats.play(1, Format(16_000, 1), old, live = { false }, configure = { configured++ }) { written++ })
        org.junit.Assert.assertEquals("the new stream's player was not configured again", 1, configured)
        org.junit.Assert.assertEquals(1, written)
        assertFalse("the channel is still the new stream's", formats.release(1, old))
        assertTrue(formats.release(1, new))
    }

    @Test fun `R6-2 a stream that takes over a channel with its format but without a player configures it before it writes, short streams too`() {
        val formats = AudioChannelFormats()
        val main = Any()
        val mainHigh = Any()
        var player = true
        val events = ArrayList<String>()
        fun play(owner: Any, name: String) = formats.play(
            1, Format(48_000, 2), owner, live = { true }, playerLive = { player },
            configure = { events += "configure $name"; player = true },
        ) { events += "write $name" }
        assertTrue(play(main, "main"))
        // The channel's player ended (or did not start) while main high audio, same format, takes the channel over.
        player = false
        assertTrue(play(mainHigh, "high"))
        org.junit.Assert.assertEquals(listOf("configure main", "write main", "configure high", "write high"), events)
        // A short stream: one packet, then its end, which frees the channel for the next one.
        assertTrue(formats.release(1, mainHigh))
        player = false
        events.clear()
        assertTrue(play(main, "main"))
        org.junit.Assert.assertEquals(listOf("configure main", "write main"), events)
        // A live player is not configured again on a change of owner.
        events.clear()
        assertTrue(play(mainHigh, "high"))
        org.junit.Assert.assertEquals(listOf("write high"), events)
    }
}
