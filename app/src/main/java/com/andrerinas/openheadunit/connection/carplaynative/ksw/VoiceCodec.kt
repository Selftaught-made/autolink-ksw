// SPDX-License-Identifier: AGPL-3.0-or-later
@file:SuppressLint("NewApi") // VoiceCodec.open refuses below API 21.

package com.andrerinas.openheadunit.connection.carplaynative.ksw

import android.annotation.SuppressLint
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import com.andrerinas.openheadunit.utils.AppLog
import java.io.Closeable
import java.io.IOException

/** A single PCM block tagged with the exact sample rate and channel count active when it was decoded. */
class PcmChunk(val bytes: ByteArray, val sampleRate: Int, val channels: Int)

/** Turns the packets of one stream into 16-bit little-endian PCM. One thread only. */
interface VoiceDecoder : Closeable {
    val sampleRate: Int
    val channels: Int
    fun decode(packet: ByteArray): ByteArray

    /** Decodes [packet] into format-tagged PCM chunks so a mid-drain format change never mixes sample formats. */
    fun decodeChunks(packet: ByteArray): List<PcmChunk> {
        val bytes = decode(packet)
        return if (bytes.isEmpty()) emptyList() else listOf(PcmChunk(bytes, sampleRate, channels))
    }
}

/** Packs 16-bit little-endian mono PCM, one packet's samples at a time. One thread only. */
interface VoiceEncoder : Closeable {
    fun encode(pcm: ByteArray): List<Encoded>
}

/** One encoded packet and the position of its first sample among all samples captured, dropped ones included. */
class Encoded(val body: ByteArray, val sample: Long)

/**
 * The unit's own codecs for calls, Siri and spoken directions in wireless CarPlay.
 * Follows xcertplay (https://github.com/shilapi/xcertplay) `media/AudioDecoders.kt`.
 */
internal object VoiceCodec {
    /** The first codec for [format] that [fits] and starts. */
    fun open(format: MediaFormat, encoder: Boolean, name: String, fits: (MediaCodecInfo.CodecCapabilities) -> Boolean = { true }): MediaCodec {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP) throw IOException("$name needs Android 5")
        val type = format.getString(MediaFormat.KEY_MIME)
        var last: Exception? = null
        for (info in MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos) {
            if (info.isEncoder != encoder || type !in info.supportedTypes) continue
            var codec: MediaCodec? = null
            try {
                if (!fits(info.getCapabilitiesForType(type))) continue
                codec = MediaCodec.createByCodecName(info.name)
                codec.configure(format, null, null, if (encoder) MediaCodec.CONFIGURE_FLAG_ENCODE else 0)
                codec.start()
                return codec
            } catch (e: Exception) {
                last = e
                runCatching { codec?.release() }
            }
        }
        throw IOException("no $name ${if (encoder) "encoder" else "decoder"}", last)
    }

    /**
     * Asks [take] for an input buffer up to [tries] times, with [between] (taking out what is done) after each refusal,
     * so that a codec that is only behind does not lose a packet. -1 when none came: that packet is dropped.
     */
    fun admit(tries: Int, take: () -> Int, between: () -> Unit): Int {
        for (i in 1..tries) {
            val index = take()
            if (index >= 0) return index
            if (i < tries) between()
        }
        return -1
    }

    /**  packetUs the length of one packet; packet times go on across a dropped one */
    fun decoder(codec: MediaCodec, rate: Int, channelCount: Int, packetUs: Long = 20_000): VoiceDecoder = object : VoiceDecoder {
        override var sampleRate = rate
            private set
        override var channels = channelCount
            private set
        private val info = MediaCodec.BufferInfo()
        private var packets = 0L
        private var dropped = 0L

        override fun decode(packet: ByteArray): ByteArray {
            val chunks = decodeChunks(packet)
            if (chunks.isEmpty()) return ByteArray(0)
            if (chunks.size == 1) return chunks[0].bytes
            val total = chunks.sumOf { it.bytes.size }
            val merged = ByteArray(total)
            var pos = 0
            for (chunk in chunks) {
                chunk.bytes.copyInto(merged, pos)
                pos += chunk.bytes.size
            }
            return merged
        }

        override fun decodeChunks(packet: ByteArray): List<PcmChunk> {
            val chunks = ArrayList<PcmChunk>()
            val input = admit(INPUT_TRIES, { codec.dequeueInputBuffer(WAIT_US) }) { drain(chunks, 0) }
            if (input >= 0) {
                val pts = packets * packetUs
                try {
                    val buf = codec.getInputBuffer(input)
                    if (buf == null || buf.capacity() < packet.size) {
                        // Return the dequeued slot to MediaCodec immediately so repeated oversized packets cannot exhaust buffers.
                        runCatching { codec.queueInputBuffer(input, 0, 0, pts, 0) }
                        dropped++
                    } else {
                        buf.clear()
                        buf.put(packet)
                        codec.queueInputBuffer(input, 0, packet.size, pts, 0)
                    }
                } catch (e: RuntimeException) {
                    runCatching { codec.queueInputBuffer(input, 0, 0, pts, 0) }
                    throw e
                }
            } else {
                dropped++
            }
            packets++
            drain(chunks, if (chunks.isEmpty()) WAIT_US else 0)
            return chunks
        }

        private fun drain(chunks: MutableList<PcmChunk>, firstWaitUs: Long) {
            val out = java.io.ByteArrayOutputStream()
            fun flush() {
                if (out.size() > 0) {
                    chunks.add(PcmChunk(out.toByteArray(), sampleRate, channels))
                    out.reset()
                }
            }
            while (true) {
                val index = codec.dequeueOutputBuffer(info, if (out.size() == 0 && chunks.isEmpty()) firstWaitUs else 0)
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    flush()
                    sampleRate = codec.outputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    channels = codec.outputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                } else if (index >= 0) {
                    val bytes = codec.read(index, info)
                    if (bytes.isNotEmpty()) out.write(bytes)
                } else if (index == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    flush()
                    return
                }
            }
        }

        override fun close() {
            if (dropped > 0) AppLog.w("CarPlayNative: the voice decoder was too slow for $dropped of $packets packets")
            runCatching { codec.stop() }
            codec.release()
        }
    }

    /** Microseconds of sample [sample] at [rate]; [sampleAt] gives the sample back exactly. */
    fun timeOf(sample: Long, rate: Int): Long = sample * 1_000_000L / rate

    /** The sample at [us], as [timeOf] made it. */
    fun sampleAt(us: Long, rate: Int): Long = (us * rate + 999_999L) / 1_000_000L

    /**
     * [onConfig] sees the format the encoder names, from its output format or from its first configuration packet, and
     * may throw; with [needsConfig], an encoder that names none before its first packet is refused.
     */
    fun encoder(codec: MediaCodec, sampleRate: Int, needsConfig: Boolean = false, onConfig: (ByteArray) -> Unit = {}): VoiceEncoder = object : VoiceEncoder {
        private val info = MediaCodec.BufferInfo()
        private var samples = 0L
        private var blocks = 0L
        private var dropped = 0L
        private var configSeen = false

        override fun encode(pcm: ByteArray): List<Encoded> {
            val out = ArrayList<Encoded>()
            val input = admit(INPUT_TRIES, { codec.dequeueInputBuffer(WAIT_US) }) { drain(out, 0) }
            if (input >= 0) {
                val pts = timeOf(samples, sampleRate)
                try {
                    val buf = codec.getInputBuffer(input)
                    if (buf == null || buf.capacity() < pcm.size) {
                        runCatching { codec.queueInputBuffer(input, 0, 0, pts, 0) }
                        dropped++
                    } else {
                        buf.clear()
                        buf.put(pcm)
                        // The time of the block's first sample: each packet that comes out says where it belongs, so a dropped block
                        // leaves a gap of its length in the times the phone gets, instead of shifting what follows.
                        codec.queueInputBuffer(input, 0, pcm.size, pts, 0)
                    }
                } catch (e: RuntimeException) {
                    runCatching { codec.queueInputBuffer(input, 0, 0, pts, 0) }
                    throw e
                }
            } else {
                dropped++
            }
            // The time goes on also for samples that were dropped, so what follows keeps its place.
            samples += pcm.size / 2
            blocks++
            drain(out, if (out.isEmpty()) WAIT_US else 0)
            return out
        }

        private fun drain(out: MutableList<Encoded>, firstWaitUs: Long) {
            val before = out.size
            while (true) {
                val index = codec.dequeueOutputBuffer(info, if (out.size == before) firstWaitUs else 0)
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    codec.outputFormat.getByteBuffer("csd-0")?.duplicate()?.let { csd ->
                        onConfig(ByteArray(csd.remaining()).also(csd::get))
                        configSeen = true
                    }
                } else if (index >= 0) {
                    val config = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                    val at = info.presentationTimeUs
                    val bytes = codec.read(index, info)
                    if (config && bytes.isNotEmpty()) {
                        onConfig(bytes)
                        configSeen = true
                    } else if (bytes.isNotEmpty()) {
                        if (needsConfig && !configSeen) throw IOException("the encoder named no format before its first packet")
                        out += Encoded(bytes, sampleAt(at, sampleRate))
                    }
                } else if (index == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    return
                }
            }
        }

        override fun close() {
            if (dropped > 0) AppLog.w("CarPlayMic: the encoder was too slow for $dropped of $blocks blocks")
            runCatching { codec.stop() }
            codec.release()
        }
    }

    private fun MediaCodec.read(index: Int, info: MediaCodec.BufferInfo): ByteArray {
        try {
            val size = info.size
            if (size <= 0) return ByteArray(0)
            val buffer = getOutputBuffer(index) ?: return ByteArray(0)
            val duplicate = buffer.duplicate()
            if (info.offset < 0 || info.offset + size > duplicate.capacity()) return ByteArray(0)
            val bytes = ByteArray(size)
            duplicate.position(info.offset)
            duplicate.limit(info.offset + size)
            duplicate.get(bytes)
            return bytes
        } finally {
            runCatching { releaseOutputBuffer(index, false) }
        }
    }

    private const val WAIT_US = 5_000L
    /** About 40 ms in all before a packet is dropped: the recorder holds four packets meanwhile. */
    private const val INPUT_TRIES = 8
}
