package com.andrerinas.openheadunit.connection.carplaybox

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import com.andrerinas.openheadunit.aap.protocol.AudioConfigs
import com.andrerinas.openheadunit.aap.protocol.Channel
import com.andrerinas.openheadunit.decoder.audio.AudioDecoder
import com.andrerinas.openheadunit.decoder.audio.MicRecorder
import com.andrerinas.openheadunit.decoder.video.VideoDecoder
import com.andrerinas.openheadunit.utils.AppLog
import com.andrerinas.openheadunit.utils.Settings
import com.andrerinas.openheadunit.utils.TsMainUiAudioChannel

/** The manager reaches the decoders only through these, so video and audio never see each other. */
interface BoxVideoSink {
    fun decode(buf: ByteArray, off: Int, len: Int)
    /** Updates decoder format/FPS expectations when a CarPlay video stream opens. */
    fun selectFormat(width: Int, height: Int, fps: Int) = Unit
    /** One callback for the decoder's three recovery hooks. */
    fun hookKeyframeRequests(request: (reason: String) -> Unit)
    fun unhookKeyframeRequests()
    fun stop(reason: String)

    /** CR7-14: total frames dropped by the underlying video decoder so CarPlay can fall back to 30 fps next session. */
    fun droppedFrames(): Long = 0L

    /** This sink as it is now: once it was stopped, what goes through the returned one reaches nothing. */
    fun lease(): BoxVideoSink = this
}

interface BoxAudioSink {
    fun open()
    fun configure(channel: Int, format: CarPlayBoxAudioFormat.Format)
    /** Configures [channel] with an optional negotiated PCM reserve in milliseconds (null keeps default policy). */
    fun configure(channel: Int, format: CarPlayBoxAudioFormat.Format, reserveMs: Long?) = configure(channel, format)
    fun write(channel: Int, buf: ByteArray, off: Int, len: Int)
    fun close()

    /** The stream that played last on [channel] ended; the session goes on. */
    fun ended(channel: Int) {}

    /** This sink's session as it is now: once it closed, what goes through the returned one reaches nothing. */
    fun lease(): BoxAudioSink = this

    /** False when [channel] has no working player now, so that it is configured again. */
    fun live(channel: Int): Boolean = true

    /** Retires any active playback tracks and abandons audio focus when Audio Sink is disabled live. */
    fun retirePlaybackForAudioSinkDisabled() {}
}

interface BoxMic {
    fun start(onData: (buf: ByteArray, len: Int) -> Unit)
    fun stop()
}

class VideoDecoderBoxSink(private val videoDecoder: VideoDecoder) : BoxVideoSink {

    private var onError: ((String) -> Unit)? = null
    private var onStarved: (() -> Unit)? = null
    private var onDropped: (() -> Unit)? = null

    override fun decode(buf: ByteArray, off: Int, len: Int) =
        videoDecoder.decode(buf, off, len, false, VideoDecoder.CodecType.H264)

    override fun selectFormat(width: Int, height: Int, fps: Int) {
        videoDecoder.selectFormat(width, height, fps)
    }

    override fun droppedFrames(): Long = videoDecoder.sessionHealth().framesDropped

    /** Advanced by [stop]; a lease decodes only while it is the one it was made at. */
    private val generation = java.util.concurrent.atomic.AtomicInteger()
    /** Leased decodes hold it to read; [stop] takes it to write, so none is still in the decoder once it went on. */
    private val use = java.util.concurrent.locks.ReentrantReadWriteLock()

    override fun lease(): BoxVideoSink {
        val mine = generation.get()
        val base = this
        return object : BoxVideoSink by base {
            override fun decode(buf: ByteArray, off: Int, len: Int) {
                if (!use.readLock().tryLock()) return
                try { if (generation.get() == mine) base.decode(buf, off, len) } finally { use.readLock().unlock() }
            }
            override fun selectFormat(width: Int, height: Int, fps: Int) {
                if (!use.readLock().tryLock()) return
                try { if (generation.get() == mine) base.selectFormat(width, height, fps) } finally { use.readLock().unlock() }
            }
            override fun lease(): BoxVideoSink = this
        }
    }

    override fun hookKeyframeRequests(request: (String) -> Unit) {
        val error: (String) -> Unit = { request("decoder error: $it") }
        val starved: () -> Unit = { request("keyframe starved") }
        val dropped: () -> Unit = { request("frame dropped") }
        onError = error
        onStarved = starved
        onDropped = dropped
        videoDecoder.onDecoderError = error
        videoDecoder.onKeyframeStarved = starved
        videoDecoder.onFrameDropped = dropped
    }

    /** Clears each hook only when it is still ours. */
    override fun unhookKeyframeRequests() {
        if (videoDecoder.onDecoderError === onError) videoDecoder.onDecoderError = null
        if (videoDecoder.onKeyframeStarved === onStarved) videoDecoder.onKeyframeStarved = null
        if (videoDecoder.onFrameDropped === onDropped) videoDecoder.onFrameDropped = null
        onError = null
        onStarved = null
        onDropped = null
    }

    override fun stop(reason: String) {
        generation.incrementAndGet()
        // A frame already in the decoder is waited for, briefly: the decoder is shared with the next projection.
        val write = use.writeLock()
        val got = try { write.tryLock(STOP_WAIT_MS, java.util.concurrent.TimeUnit.MILLISECONDS) } catch (_: InterruptedException) {
            Thread.currentThread().interrupt(); false
        }
        if (got) write.unlock() else com.andrerinas.openheadunit.utils.AppLog.w("CarPlayBox: a screen frame is still in the decoder after ${STOP_WAIT_MS} ms; the next projection asks for a key frame")
        videoDecoder.stop(reason)
    }

    private companion object {
        const val STOP_WAIT_MS = 1_000L
    }
}

interface BoxAudioFocus {
    fun request(stream: Int, focusGain: Int)
    fun abandon()
}

object NoOpBoxAudioFocus : BoxAudioFocus {
    override fun request(stream: Int, focusGain: Int) = Unit
    override fun abandon() = Unit
}

/**
 * Acquires Android Audio Focus for CarPlay audio playback so OEM head units (e.g. Geely/Neusoft,
 * Topway, FYT) route amplifier output to Android's audio stream, and releases it on session end.
 */
class AndroidBoxAudioFocus(context: Context) : BoxAudioFocus {
    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private val lock = Any()
    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        AppLog.i("CarPlayAudioFocus: focus change=$change")
        if (change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
            synchronized(lock) {
                activeStream = null
                activeGain = null
            }
        }
    }
    private var activeRequest: Any? = null // AudioFocusRequest on API 26+
    private var activeStream: Int? = null
    private var activeGain: Int? = null

    override fun request(stream: Int, focusGain: Int) {
        val am = audioManager ?: return
        synchronized(lock) {
            // Avoid redundant requests if we already hold permanent gain on the same stream.
            if (activeGain == AudioManager.AUDIOFOCUS_GAIN && activeStream == stream && focusGain == AudioManager.AUDIOFOCUS_GAIN) {
                return
            }
            abandonLocked(am)
            val result = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val usage = when (stream) {
                    AudioManager.STREAM_NOTIFICATION -> AudioAttributes.USAGE_NOTIFICATION
                    AudioManager.STREAM_VOICE_CALL -> AudioAttributes.USAGE_VOICE_COMMUNICATION
                    else -> AudioAttributes.USAGE_MEDIA
                }
                val contentType = if (usage == AudioAttributes.USAGE_MEDIA) {
                    AudioAttributes.CONTENT_TYPE_MUSIC
                } else {
                    AudioAttributes.CONTENT_TYPE_SPEECH
                }
                val attrs = AudioAttributes.Builder()
                    .setUsage(usage)
                    .setContentType(contentType)
                    .build()
                val req = AudioFocusRequest.Builder(focusGain)
                    .setAudioAttributes(attrs)
                    .setWillPauseWhenDucked(false)
                    .setOnAudioFocusChangeListener(focusListener)
                    .build()
                activeRequest = req
                am.requestAudioFocus(req)
            } else {
                @Suppress("DEPRECATION")
                am.requestAudioFocus(focusListener, stream, focusGain)
            }
            val granted = result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            if (granted) {
                activeStream = stream
                activeGain = focusGain
            } else {
                activeRequest = null
                activeStream = null
                activeGain = null
            }
            AppLog.i("CarPlayAudioFocus: request stream=$stream gain=$focusGain -> ${if (granted) "GRANTED" else "FAILED ($result)"}")
            if (granted) TsMainUiAudioChannel.restore(appContext, "CarPlay audio", true)
        }
    }

    override fun abandon() {
        val am = audioManager ?: return
        synchronized(lock) {
            if (activeStream == null && activeRequest == null) return
            abandonLocked(am)
            AppLog.i("CarPlayAudioFocus: abandoned")
        }
    }

    private fun abandonLocked(am: AudioManager) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            (activeRequest as? AudioFocusRequest)?.let { am.abandonAudioFocusRequest(it) }
            activeRequest = null
        } else if (activeStream != null) {
            @Suppress("DEPRECATION")
            am.abandonAudioFocus(focusListener)
        }
        activeStream = null
        activeGain = null
    }
}

class AudioDecoderBoxSink(
    private val audioDecoder: AudioDecoder,
    private val settings: Settings,
    private val focus: BoxAudioFocus = NoOpBoxAudioFocus,
) : BoxAudioSink {

    @Volatile private var session: AudioDecoder.PlaybackSession? = null
    /** Channels in the order they were last configured: the last one holds the audio focus. Under [life]. */
    private val playing = LinkedHashSet<Int>()
    /** Open, configure, end and close one after the other, so that a stale end or configure never asks for focus after a close. */
    private val life = Any()

    override fun open() {
        if (!settings.enableAudioSink) return
        synchronized(life) { session = audioDecoder.openSession(AudioDecoder.PlaybackCallbacks()) }
    }

    override fun configure(channel: Int, format: CarPlayBoxAudioFormat.Format) {
        configure(channel, format, reserveMs = null)
    }

    override fun configure(channel: Int, format: CarPlayBoxAudioFormat.Format, reserveMs: Long?) {
        if (!settings.enableAudioSink) return
        synchronized(life) { configureNow(channel, format, reserveMs) }
    }

    /** False when the channel's player did not start; then it holds no focus of its own. */
    private fun configureNow(channel: Int, format: CarPlayBoxAudioFormat.Format, reserveMs: Long? = null): Boolean {
        val s = session ?: return false
        val stream = AudioConfigs.stream(channel, settings)
        val offset = when (channel) {
            Channel.ID_AUD -> settings.mediaVolumeOffset
            Channel.ID_AU1 -> settings.guidanceVolumeOffset
            Channel.ID_AU2 -> settings.systemVolumeOffset
            else -> 0
        }
        val gain = (1.0f + (offset / 100.0f)).coerceIn(0.0f, 2.5f)
        // Replacing a channel's player: when the new one does not come up, the channel holds nothing, and the focus it
        // held goes back to the one configured before it, as at that channel's end.
        val held = playing.lastOrNull() == channel
        playing.remove(channel)
        var up = false
        try {
            audioDecoder.stop(channel, s)
            startPlayer(channel, stream, format, gain, s, reserveMs)
            up = audioDecoder.getTrack(channel, s) != null
        } finally {
            if (!up && held) playing.lastOrNull()?.let { focus.request(AudioConfigs.stream(it, settings), focusGainFor(it)) }
        }
        // The decoder says nothing when it could not build the player: it is looked for, and only a player that is
        // there asks for the focus.
        if (!up) return false
        focus.request(stream, focusGainFor(channel))
        playing.add(channel)
        return true
    }

    private fun startPlayer(
        channel: Int,
        stream: Int,
        format: CarPlayBoxAudioFormat.Format,
        gain: Float,
        s: AudioDecoder.PlaybackSession,
        reserveMs: Long? = null,
    ) {
        if (reserveMs != null) {
            audioDecoder.startWithReserve(
                channel, stream, format.sampleRate, 16, format.channels,
                isAac = format.isAac,
                gain = gain,
                audioLatencyMultiplier = settings.audioLatencyMultiplier,
                audioQueueCapacity = settings.audioQueueCapacity,
                attachHwDspEqualizer = settings.attachHwDspEqualizer,
                preferAAudio = settings.useAAudioOutput,
                isAdts = false,
                session = s,
                negotiatedReserveMs = reserveMs,
            )
        } else {
            audioDecoder.start(
                channel, stream, format.sampleRate, 16, format.channels,
                isAac = format.isAac,
                gain = gain,
                audioLatencyMultiplier = settings.audioLatencyMultiplier,
                audioQueueCapacity = settings.audioQueueCapacity,
                attachHwDspEqualizer = settings.attachHwDspEqualizer,
                preferAAudio = settings.useAAudioOutput,
                isAdts = false,
                session = s,
            )
        }
    }

    private val leaseGeneration = java.util.concurrent.atomic.AtomicLong(0L)
    /** Bounded single-thread daemon executor (0 idle threads) so slow track retirement never stalls M4 or leaks threads (RC8-04). */
    private val retireExecutor = java.util.concurrent.ThreadPoolExecutor(
        0,
        1,
        30L,
        java.util.concurrent.TimeUnit.SECONDS,
        java.util.concurrent.LinkedBlockingQueue(),
    ) { r -> Thread(r, "carplay-audio-retire").apply { isDaemon = true } }

    override fun lease(): BoxAudioSink {
        val detached: List<com.andrerinas.openheadunit.decoder.audio.AudioTrackWrapper>
        val leased = synchronized(life) {
            val s = session
            val gen = leaseGeneration.incrementAndGet()
            detached = if (s != null) {
                val toDetach = if (playing.isNotEmpty()) playing.toList().also { playing.clear() } else emptyList()
                // Enters AudioDecoder's monitor even when toDetach is empty so leaseGeneration rotation
                // establishes a happens-before barrier with any in-flight AudioDecoder.decode(..., stillValid) (RC8-01).
                audioDecoder.detachTracks(toDetach, s)
            } else {
                emptyList()
            }
            Leased(s, gen)
        }
        if (detached.isNotEmpty()) {
            retireDetached(detached)
        }
        return leased
    }

    private fun retireDetached(tracks: List<com.andrerinas.openheadunit.decoder.audio.AudioTrackWrapper>) {
        val task = try {
            retireExecutor.submit {
                for (track in tracks) {
                    runCatching { track.stopPlayback() }
                }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            for (track in tracks) runCatching { track.stopPlayback() }
            return
        }
        // Normal live track stopPlayback() only interrupts its thread (<1 ms); bound the wait so a wedged driver never delays M4.
        try {
            task.get(RETIRE_WAIT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
        } catch (_: java.util.concurrent.TimeoutException) {
            AppLog.w("CarPlayBox: superseded audio track retirement exceeded ${RETIRE_WAIT_MS} ms; continuing asynchronously")
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (_: Exception) {
            // Logged/ignored in task.
        }
    }

    /**
     * The session [mine] and control-connection lease generation [gen] as they were when this control connection was
     * admitted. Its configure, end and write act on that session and generation only: a superseded connection within
     * the same PlaybackSession can neither write nor stop the replacement connection's tracks (RC7-01 / RC8-01).
     */
    private inner class Leased(
        private val mine: AudioDecoder.PlaybackSession?,
        private val gen: Long,
    ) : BoxAudioSink {
        private fun owned(): Boolean = mine != null && session === mine && leaseGeneration.get() == gen
        override fun open() = Unit
        override fun close() = Unit
        override fun lease(): BoxAudioSink = this
        override fun configure(channel: Int, format: CarPlayBoxAudioFormat.Format) {
            configure(channel, format, reserveMs = null)
        }
        override fun configure(channel: Int, format: CarPlayBoxAudioFormat.Format, reserveMs: Long?) {
            if (!settings.enableAudioSink) return
            synchronized(life) {
                if (!owned()) return
                check(configureNow(channel, format, reserveMs)) { "the player of channel $channel did not start" }
            }
        }
        override fun write(channel: Int, buf: ByteArray, off: Int, len: Int) {
            if (!settings.enableAudioSink || mine == null || leaseGeneration.get() != gen) return
            // Validate leaseGeneration again inside AudioDecoder's monitor before selecting the channel track (RC8-01).
            audioDecoder.decode(channel, buf, off, len, mine, { leaseGeneration.get() == gen }, Long.MIN_VALUE)
        }
        override fun ended(channel: Int) = synchronized(life) { if (owned()) endedNow(channel) }
        /** Only a player of this session and lease generation that is gone is reported. */
        override fun live(channel: Int): Boolean =
            !settings.enableAudioSink || !owned() || audioDecoder.getTrack(channel, mine!!) != null
    }

    /**
     * The channel's stream ended: its player stops, and when it held the focus, the one configured before it gets its
     * own focus again. When it was the last one, the session keeps the focus until it closes, as before, so that the
     * unit's own sources do not start between two songs.
     */
    override fun ended(channel: Int) = synchronized(life) { endedNow(channel) }

    private fun endedNow(channel: Int) {
        val s = session ?: return
        val held = playing.lastOrNull() == channel
        if (!playing.remove(channel)) return
        runCatching { audioDecoder.stop(channel, s) }
        val next = if (held) playing.lastOrNull() else null
        if (next != null) focus.request(AudioConfigs.stream(next, settings), focusGainFor(next))
    }

    override fun write(channel: Int, buf: ByteArray, off: Int, len: Int) {
        if (!settings.enableAudioSink) return
        val s = session ?: return
        audioDecoder.decode(channel, buf, off, len, s)
    }

    /**
     * Waits for a configure or end under way: that call may be in the platform's player, which cannot be cut short. The
     * session is let go of, the channels forgotten and the focus given up also when the decoder's close throws.
     */
    override fun close(): Unit = synchronized(life) {
        val s = session
        session = null
        playing.clear()
        try {
            s?.let { audioDecoder.closeSession(it) }
        } finally {
            focus.abandon()
        }
    }

    override fun retirePlaybackForAudioSinkDisabled() {
        val detached: List<com.andrerinas.openheadunit.decoder.audio.AudioTrackWrapper>
        synchronized(life) {
            leaseGeneration.incrementAndGet()
            val s = session
            detached = if (s != null) {
                val toDetach = if (playing.isNotEmpty()) playing.toList().also { playing.clear() } else emptyList()
                audioDecoder.detachTracks(toDetach, s)
            } else {
                emptyList()
            }
            focus.abandon()
        }
        if (detached.isNotEmpty()) {
            retireDetached(detached)
        }
    }

    companion object {
        private const val RETIRE_WAIT_MS = 50L

        internal fun focusGainFor(channel: Int): Int = when (channel) {
            Channel.ID_AU1 -> AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
            Channel.ID_AU2 -> AudioManager.AUDIOFOCUS_GAIN_TRANSIENT
            else -> AudioManager.AUDIOFOCUS_GAIN
        }
    }
}

class MicRecorderBoxMic(private val micRecorder: MicRecorder) : BoxMic {

    override fun start(onData: (ByteArray, Int) -> Unit) {
        micRecorder.listener = object : MicRecorder.Listener {
            override fun onMicDataAvailable(mic_buf: ByteArray, mic_audio_len: Int, peak: Int) =
                onData(mic_buf, mic_audio_len)
        }
        MicRecorder.postLifecycle { micRecorder.start() }
    }

    override fun stop() {
        MicRecorder.postLifecycle { micRecorder.stop() }
    }
}
