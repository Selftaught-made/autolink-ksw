// SPDX-License-Identifier: AGPL-3.0-or-later
@file:SuppressLint("InlinedApi", "NewApi") // VoiceCodec.open refuses below API 21.

package com.andrerinas.openheadunit.connection.carplaynative.ksw

import android.annotation.SuppressLint
import android.media.MediaCodecInfo
import android.media.MediaFormat
import java.io.IOException
import java.nio.ByteBuffer

/**
 * AAC-ELD, the codec of spoken directions and alerts in wireless CarPlay, and of calls and Siri where [Opus] does not
 * work. Android 10 packs 512 samples at a time and cannot be told otherwise; a phone that wants 480 then hears nothing.
 * Follows xcertplay (https://github.com/shilapi/xcertplay) `media/AacEldFormat.kt` and `AacEldEncoder.kt`.
 */
object AacEld {
    const val DEFAULT_FRAMES = 480
    private const val NAME = "AAC-ELD"
    private val RATES = listOf(96_000, 88_200, 64_000, 48_000, 44_100, 32_000, 24_000, 22_050, 16_000, 12_000, 11_025, 8_000, 7_350)

    /** The rates of the AAC-ELD bits offered for our microphone. */
    val MICROPHONE_RATES = listOf(16_000, 24_000)
    private var known: Boolean? = null

    /** The packet sizes the phone may ask for. */
    val MICROPHONE_FRAMES = listOf(480, 512)
    private var decodes: Boolean? = null

    /**
     * Whether this unit packs and unpacks the AAC-ELD offered for calls, mono at [MICROPHONE_RATES] with each of
     * [MICROPHONE_FRAMES] samples a packet. Asked only where Opus does not work. A clear answer is kept for the process,
     * as the test takes a moment; a test that did not finish is asked again at the next start.
     */
    @Synchronized
    fun works(
        makeEncoder: (Int, Int) -> VoiceEncoder = ::encoder,
        makeDecoder: (Int, Int) -> VoiceDecoder = { rate, frames -> decoder(rate, 1, frames) },
        limitMs: Long = 3_000L,
    ): Boolean = known ?: VoiceProbe.run(NAME, limitMs, family = NAME) {
        MICROPHONE_RATES.all { rate ->
            MICROPHONE_FRAMES.all { frames ->
                VoiceProbe.toneComesThrough(rate, frames, { makeEncoder(rate, frames) }, { makeDecoder(rate, frames) })
            }
        }
    }.let { verdict ->
        if (verdict != VoiceProbe.Verdict.UNKNOWN) known = verdict == VoiceProbe.Verdict.WORKS
        verdict == VoiceProbe.Verdict.WORKS
    }

    /**
     * Whether this unit's AAC-ELD decoder opens for what the phone may send us to play, 48 kHz mono and stereo, with each
     * packet length ELD has: alerts and the other sounds offered in AAC-ELD only. Tested as the microphone's codecs are,
     * within [limitMs] and never twice at once; a clear answer is kept for the process, one that did not come in time
     * counts as no for this start and is asked again at the next.
     */
    @Synchronized
    fun decodes(
        open: (Int, Int) -> VoiceDecoder = { channels, frames -> decoder(48_000, channels, frames) },
        limitMs: Long = 3_000L,
    ): Boolean = decodes ?: VoiceProbe.run(OUTPUT_NAME, limitMs, family = NAME) {
        listOf(1, 2).all { channels -> MICROPHONE_FRAMES.all { frames -> open(channels, frames).close(); true } }
    }.let { verdict ->
        if (verdict != VoiceProbe.Verdict.UNKNOWN) decodes = verdict == VoiceProbe.Verdict.WORKS
        verdict == VoiceProbe.Verdict.WORKS
    }

    /** What is tested: that the decoder opens for each format, not that it gives sound; that is for the car to show. */
    private const val OUTPUT_NAME = "AAC-ELD playback (the decoder opens)"

    /** For tests: the next [works] and [decodes] test anew. */
    internal fun forget() { known = null; decodes = null }

    /** The frames of one packet as the phone asked for them. ELD knows only 480 and 512. */
    fun frames(asked: Int): Int = if (asked == 512) 512 else DEFAULT_FRAMES

    /** Strict SETUP validation: absent (`0`) defaults to 480, explicit `480` or `512` passes, any other value is null. */
    fun framesOrNull(asked: Int): Int? = when (asked) {
        0, DEFAULT_FRAMES -> DEFAULT_FRAMES
        512 -> 512
        else -> null
    }

    /** The MPEG-4 AudioSpecificConfig: object type 39, without SBR and without error resilience. */
    fun specificConfig(sampleRate: Int, channels: Int, frames: Int): ByteArray {
        require(sampleRate in RATES && channels in 1..2 && (frames == 480 || frames == 512))
        val bits = "11111" + "000111" + RATES.indexOf(sampleRate).toString(2).padStart(4, '0') +
            channels.toString(2).padStart(4, '0') + (if (frames == 480) "1" else "0") + "00000000"
        return bits.padEnd((bits.length + 7) / 8 * 8, '0').chunked(8).map { it.toInt(2).toByte() }.toByteArray()
    }

    fun decoder(sampleRate: Int, channels: Int, frames: Int): VoiceDecoder {
        val format = format(sampleRate, channels).apply {
            setInteger(MediaFormat.KEY_IS_ADTS, 0)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 8 * 1024)
            setByteBuffer("csd-0", ByteBuffer.wrap(specificConfig(sampleRate, channels, frames)))
        }
        return VoiceCodec.decoder(VoiceCodec.open(format, encoder = false, NAME, ::knowsEld), sampleRate, channels, frames * 1_000_000L / sampleRate)
    }

    /** Mono. Refuses to send other frames than the phone asked for, which would only be noise to it. */
    fun encoder(sampleRate: Int, frames: Int): VoiceEncoder {
        val format = format(sampleRate, 1).apply {
            setInteger(MediaFormat.KEY_BIT_RATE, 48_000)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, frames * 2)
        }
        // The phone gets no format from us, only packets: an encoder that does not say what it makes is not used.
        return VoiceCodec.encoder(VoiceCodec.open(format, encoder = true, NAME, ::knowsEld), sampleRate, needsConfig = true) { config ->
            if (!config.take(3).toByteArray().contentEquals(specificConfig(sampleRate, 1, frames).copyOf(3))) {
                throw IOException("the AAC-ELD encoder made another format")
            }
        }
    }

    private fun format(sampleRate: Int, channels: Int) =
        MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, channels).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectELD)
        }

    private fun knowsEld(codec: MediaCodecInfo.CodecCapabilities) =
        codec.profileLevels.any { it.profile == MediaCodecInfo.CodecProfileLevel.AACObjectELD }
}
