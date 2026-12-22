package com.andrerinas.openheadunit.connection.carplaynative.airplay

import com.andrerinas.openheadunit.aap.protocol.Channel
import com.andrerinas.openheadunit.connection.carplaybox.CarPlayBoxAudioFormat

/**
 * Where an AirPlay audio stream plays and what its format bits mean. Type 100 and 102 media streams play on
 * the media channel, type 101 on navigation, and type 100 voice (calls, Siri, Opus/AAC-ELD) on the voice channel.
 * Supports linear PCM, AAC-LC, AAC-ELD and Opus.
 * Follows xcertplay airplay/AudioStream.kt `AudioStreamCodec` and LIVI (https://github.com/f-io/LIVI) `stack.rs`.
 */
object AirPlayAudioRouting {
    const val STREAM_TYPE_AUDIO = 100
    const val STREAM_TYPE_ALT_AUDIO = 101
    const val STREAM_TYPE_MAIN_HIGH_AUDIO = 102
    const val MEDIA_AAC_DEFAULT_RESERVE_MS = 1_000L
    const val MEDIA_AAC_MIN_RESERVE_MS = 600L
    const val MEDIA_AAC_MAX_RESERVE_MS = 1_200L

    /** Negotiated PCM reserve for wireless CarPlay buffered media (type 102 AAC-LC) only; null keeps the default policy. */
    fun mediaReserveMs(streamType: Int, format: Format, requestedLatencyMs: Int): Long? {
        if (streamType != STREAM_TYPE_MAIN_HIGH_AUDIO || format.codec != Codec.AAC_LC) return null
        return if (requestedLatencyMs > 0) {
            requestedLatencyMs.toLong().coerceIn(MEDIA_AAC_MIN_RESERVE_MS, MEDIA_AAC_MAX_RESERVE_MS)
        } else {
            MEDIA_AAC_DEFAULT_RESERVE_MS
        }
    }

    enum class Codec { LPCM, AAC_LC, AAC_ELD, OPUS }

    /** @param microphoneRate the rate of our microphone on this stream; Opus plays at 48 kHz whatever that is */
    class Format(val codec: Codec, val sampleRate: Int, val channels: Int, val microphoneRate: Int = sampleRate) {
        /** Decoded here, before the sink. */
        val isVoice: Boolean get() = codec == Codec.AAC_ELD || codec == Codec.OPUS

        val sinkFormat: CarPlayBoxAudioFormat.Format
            get() = CarPlayBoxAudioFormat.Format(sampleRate, channels, isAac = codec == Codec.AAC_LC)
    }

    private const val AAC_LC_44K_STEREO = 0x40_0000L
    private const val AAC_LC_48K_STEREO = 0x80_0000L
    private const val OPUS_16K = 0x1000_0000L
    private const val OPUS_24K = 0x2000_0000L
    private const val OPUS_48K = 0x4000_0000L

    /** Calls, Siri, spoken directions and alerts over Wi-Fi. The bits are those of xcertplay `AudioStreamCodec`. */
    private val AAC_ELD = mapOf(
        (1L shl 24) to (44_100 to 2), (1L shl 25) to (48_000 to 2),
        (1L shl 26) to (16_000 to 1), (1L shl 27) to (24_000 to 1),
        (1L shl 31) to (44_100 to 1), (1L shl 32) to (48_000 to 1), (1L shl 43) to (32_000 to 1),
    )

    private val PCM = mapOf(
        0x4L to (8_000 to 1), 0x8L to (8_000 to 2),
        0x10L to (16_000 to 1), 0x20L to (16_000 to 2),
        0x40L to (24_000 to 1), 0x80L to (24_000 to 2),
        0x100L to (32_000 to 1), 0x200L to (32_000 to 2),
        0x400L to (44_100 to 1), 0x800L to (44_100 to 2),
        0x4000L to (48_000 to 1), 0x8000L to (48_000 to 2),
    )

    /** Null means the stream is not played. Type 100 and 102 go to the media channel, type 101 to navigation. */
    fun channelFor(streamType: Int): Int? = when (streamType) {
        STREAM_TYPE_AUDIO, STREAM_TYPE_MAIN_HIGH_AUDIO -> Channel.ID_AUD
        STREAM_TYPE_ALT_AUDIO -> Channel.ID_AU1
        else -> null
    }

    /**
     * Voice on stream 100 gets a channel of its own: music may go on beside it in another format. Calls and Siri are
     * voice by what they are for, whatever their codec, so PCM ones do not take the music's channel either.
     */
    fun channelFor(streamType: Int, format: Format, audioType: String = ""): Int? =
        if (streamType == STREAM_TYPE_AUDIO && (format.isVoice || audioType in VOICE_PURPOSES)) Channel.ID_AU2 else channelFor(streamType)

    private val VOICE_PURPOSES = setOf("telephony", "speechRecognition")

    /** Strict single-format lookup for SETUP admission; null for absent, unknown or ambiguous multi-bit format words. */
    fun formatOrNull(bits: Long): Format? {
        if (bits == 0L || java.lang.Long.bitCount(bits) != 1) return null
        return when (bits) {
            in AAC_ELD -> AAC_ELD.getValue(bits).let { Format(Codec.AAC_ELD, it.first, it.second) }
            OPUS_48K -> Format(Codec.OPUS, 48_000, 1)
            OPUS_24K -> Format(Codec.OPUS, 48_000, 1, microphoneRate = 24_000)
            OPUS_16K -> Format(Codec.OPUS, 48_000, 1, microphoneRate = 16_000)
            AAC_LC_48K_STEREO -> Format(Codec.AAC_LC, 48_000, 2)
            AAC_LC_44K_STEREO -> Format(Codec.AAC_LC, 44_100, 2)
            else -> PCM[bits]?.let { Format(Codec.LPCM, it.first, it.second) }
        }
    }

    /** A format word that names no known bit falls back to 44.1 kHz stereo PCM, as both references do. */
    fun formatFor(bits: Long): Format = formatOrNull(bits) ?: when {
        bits in AAC_ELD -> AAC_ELD.getValue(bits).let { Format(Codec.AAC_ELD, it.first, it.second) }
        bits and OPUS_48K != 0L -> Format(Codec.OPUS, 48_000, 1)
        bits and OPUS_24K != 0L -> Format(Codec.OPUS, 48_000, 1, microphoneRate = 24_000)
        bits and OPUS_16K != 0L -> Format(Codec.OPUS, 48_000, 1, microphoneRate = 16_000)
        bits and (AAC_LC_44K_STEREO or AAC_LC_48K_STEREO) != 0L ->
            Format(Codec.AAC_LC, if (bits and AAC_LC_48K_STEREO != 0L) 48_000 else 44_100, 2)
        else -> PCM[bits]?.let { Format(Codec.LPCM, it.first, it.second) } ?: Format(Codec.LPCM, 44_100, 2)
    }
}
