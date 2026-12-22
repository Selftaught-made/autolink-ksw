// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.decoder.audio

import com.andrerinas.openheadunit.connection.carplaynative.airplay.AirPlayAudioRouting
import com.andrerinas.openheadunit.connection.carplaynative.airplay.AudioRtpTracker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CarPlayMediaReserveTest {

    @Test
    fun `type 102 AAC-LC negotiated reserve absorbs sustained 750ms bursts with zero starvation`() {
        val sampleRate = 48_000
        val channels = 2
        val cycleFrames = sampleRate / 100 // 480 frames = 10 ms
        val buffer = AdaptivePcmBuffer(
            sampleRate = sampleRate,
            channels = channels,
            latencyMultiplier = AudioJitterBufferPolicy.DEFAULT_MULTIPLIER,
            isMediaSink = true,
            nativeTimeCorrection = false,
            negotiatedReserveMs = 1_000L,
        )
        val out = ShortArray(cycleFrames * channels)
        val burstFrames = 750 * sampleRate / 1000 // 36,000 frames = 750 ms burst (matching iOS AirPlay type=102)
        val burstPcm = ShortArray(burstFrames * channels) { ((it % 32) * 200).toShort() }

        // Initial 1,200 ms preroll burst, then 750 ms bursts every 750 ms for 30 seconds.
        val initialFrames = 1_200 * sampleRate / 1000
        val initialPcm = ShortArray(initialFrames * channels) { ((it % 32) * 200).toShort() }
        buffer.noteArrival(0L, initialFrames)
        buffer.write(initialPcm, initialPcm.size, 0L)

        var nowMs = 0L
        var nextBurstMs = 750L
        var renderedCycles = 0
        repeat(3_000) {
            if (nowMs >= nextBurstMs) {
                buffer.noteArrival(nowMs, burstFrames)
                buffer.write(burstPcm, burstPcm.size, nowMs)
                nextBurstMs += 750L
            }
            if (buffer.render(out, nowMs)) renderedCycles++
            nowMs += 10L
        }

        assertTrue("expected continuous playback", renderedCycles >= 2_900)
        assertEquals("expected zero underruns/rebanks", 0L, buffer.rebanks)
        assertEquals("expected zero concealed frames", 0L, buffer.concealedFrames)
        assertEquals("expected zero overflow drops", 0L, buffer.droppedFrames)
        assertTrue("target stays at or above 1000ms", buffer.targetFrames() >= sampleRate)
    }

    @Test
    fun `default reserve without negotiated override preserves 400ms ceiling for AA and voice`() {
        val policy = AdaptiveJitterPolicy(48_000, AudioJitterBufferPolicy.DEFAULT_MULTIPLIER)
        assertEquals(AudioJitterBufferPolicy.MAX_TARGET_MS, policy.maxTargetMs)
    }

    @Test
    fun `mediaReserveMs applies exclusively to type 102 AAC-LC`() {
        val aac48 = AirPlayAudioRouting.Format(AirPlayAudioRouting.Codec.AAC_LC, 48_000, 2)
        val opus = AirPlayAudioRouting.Format(AirPlayAudioRouting.Codec.OPUS, 48_000, 1)
        val lpcm = AirPlayAudioRouting.Format(AirPlayAudioRouting.Codec.LPCM, 48_000, 2)
        val eld = AirPlayAudioRouting.Format(AirPlayAudioRouting.Codec.AAC_ELD, 48_000, 1)

        assertEquals(1_000L, AirPlayAudioRouting.mediaReserveMs(102, aac48, 1_000))
        assertEquals(1_000L, AirPlayAudioRouting.mediaReserveMs(102, aac48, 0))
        assertEquals(600L, AirPlayAudioRouting.mediaReserveMs(102, aac48, 250))
        assertEquals(1_200L, AirPlayAudioRouting.mediaReserveMs(102, aac48, 2_500))

        assertNull(AirPlayAudioRouting.mediaReserveMs(100, opus, 80))
        assertNull(AirPlayAudioRouting.mediaReserveMs(100, lpcm, 1_000))
        assertNull(AirPlayAudioRouting.mediaReserveMs(101, eld, 1_000))
        assertNull(AirPlayAudioRouting.mediaReserveMs(102, lpcm, 1_000))
    }

    @Test
    fun `AudioRtpTracker handles 16-bit wraparound, missing packets, duplicates, and bounded reporting`() {
        val tracker = AudioRtpTracker(sampleRate = 48_000, reportIntervalMs = 30_000L)
        assertNull(tracker.summaryOrNull())
        assertNull(tracker.observe(sequence = 65_535, sample = 0L, nowMs = 1_000L))
        assertNull(tracker.observe(sequence = 0, sample = 1_024L, nowMs = 1_021L)) // wraparound, no gap
        assertNull(tracker.observe(sequence = 3, sample = 4_096L, nowMs = 1_740L)) // 2 missing, 719ms gap
        assertNull(tracker.observe(sequence = 2, sample = 3_072L, nowMs = 1_745L)) // late/out-of-order
        assertNull(tracker.observe(sequence = 3, sample = 4_096L, nowMs = 1_750L)) // duplicate
        val report = tracker.observe(sequence = 4, sample = 5_120L, nowMs = 31_000L)
        assertNotNull(report)
        assertTrue("report=$report", report!!.contains("packets=6"))
        assertTrue("report=$report", report.contains("missing=2"))
        assertTrue("report=$report", report.contains("dupOrOos=2"))
        assertTrue("report=$report", report.contains("maxGapMs=29250"))
        assertTrue("report=$report", report.contains("rtpMs=106"))
        assertTrue("report=$report", report.contains("wallMs=30000"))
    }
}
