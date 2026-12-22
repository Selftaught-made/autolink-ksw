// SPDX-License-Identifier: AGPL-3.0-or-later
@file:SuppressLint("InlinedApi", "NewApi") // VoiceCodec.open refuses below API 21.

package com.andrerinas.openheadunit.connection.carplaynative.ksw

import android.annotation.SuppressLint
import android.media.MediaFormat
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Opus, the codec of calls and Siri in wireless CarPlay: one mono packet each 20 ms. It always plays at 48 kHz.
 * Follows xcertplay (https://github.com/shilapi/xcertplay) `media/OpusFormat.kt` and `OpusEncoder.kt`.
 */
object Opus {
    const val RATE = 48_000
    private const val NAME = "Opus"
    private const val PRE_SKIP = 312
    private const val SEEK_PRE_ROLL_NS = 80_000_000L
    /** The rates our microphone is offered at (the Opus bits of the info): each one is tested. */
    val MICROPHONE_RATES = listOf(16_000, 24_000, 48_000)
    private const val TEST_LIMIT_MS = 3_000L
    @Volatile private var proven = false

    /** The samples of one packet. */
    fun frames(sampleRate: Int): Int = sampleRate / 50

    /** The identification header of RFC 7845 for one channel. */
    fun head(): ByteArray = ByteBuffer.allocate(19).order(ByteOrder.LITTLE_ENDIAN)
        .put("OpusHead".toByteArray()).put(1).put(1).putShort(PRE_SKIP.toShort()).putInt(RATE).putShort(0).put(0).array()

    fun decoder(): VoiceDecoder {
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, RATE, 1).apply {
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 8 * 1024)
            setByteBuffer("csd-0", ByteBuffer.wrap(head()))
            setByteBuffer("csd-1", ByteBuffer.wrap(nanoseconds(PRE_SKIP * 1_000_000_000L / RATE)))
            setByteBuffer("csd-2", ByteBuffer.wrap(nanoseconds(SEEK_PRE_ROLL_NS)))
        }
        return VoiceCodec.decoder(VoiceCodec.open(format, encoder = false, NAME), RATE, 1)
    }

    fun encoder(sampleRate: Int): VoiceEncoder {
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, sampleRate, 1).apply {
            setInteger(MediaFormat.KEY_BIT_RATE, if (sampleRate <= 24_000) 48_000 else 96_000)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 4 * 1024)
        }
        return VoiceCodec.encoder(VoiceCodec.open(format, encoder = true, NAME), sampleRate)
    }

    /**
     * Whether this unit can pack and unpack Opus at every rate that is offered. A listed codec may still fail, and then a
     * call would be silent, so a short tone has to come through. Blocks for a moment, up to the first time that it does, and never for longer than
     * [limitMs]: CarPlay starts after this.
     */
    @Synchronized
    fun works(
        makeEncoder: (Int) -> VoiceEncoder = ::encoder,
        makeDecoder: () -> VoiceDecoder = ::decoder,
        limitMs: Long = TEST_LIMIT_MS,
    ): Boolean {
        if (proven) return true
        // A failure is not kept: a later start tests anew.
        proven = VoiceProbe.run(NAME, limitMs) {
            MICROPHONE_RATES.all { rate -> VoiceProbe.toneComesThrough(rate, frames(rate), { makeEncoder(rate) }, makeDecoder) }
        } == VoiceProbe.Verdict.WORKS
        return proven
    }

    /** For tests: the next [works] tests anew. */
    internal fun forget() { proven = false }

    private fun nanoseconds(value: Long): ByteArray = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(value).array()
}
