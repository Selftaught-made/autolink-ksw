// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.connection.carplaynative.ksw

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder.AudioSource
import android.media.audiofx.AcousticEchoCanceler
import android.os.Process
import androidx.core.content.PermissionChecker
import com.andrerinas.openheadunit.connection.carplaynative.airplay.AirPlayAudioRouting.Codec
import com.andrerinas.openheadunit.connection.carplaynative.airplay.AudioPacketOpener
import com.andrerinas.openheadunit.connection.carplaynative.crypto.CarPlayCrypto
import com.andrerinas.openheadunit.decoder.audio.MicRecorder
import com.andrerinas.openheadunit.utils.AppLog
import com.andrerinas.openheadunit.utils.Settings
import java.io.IOException

/** Records for the phone during a call or Siri. */
fun interface CarPlayMicrophone {
    /**
     * Mono at [sampleRate], [frames] samples a packet, as Opus, AAC-ELD or else big-endian PCM, each packet with the
     * position of its first sample. Returns when [send] throws, the thread is interrupted or [retire] was called for it.
     */
    fun capture(sampleRate: Int, frames: Int, codec: Codec, send: (Encoded) -> Unit)

    /** Ends the recording of [capture] on [thread] from another thread, also while it waits for the microphone. */
    fun retire(thread: Thread) {}
}

/**
 * Seals one microphone packet as the phone seals its own: RTP header, sealed body with its tag, nonce counter.
 * Follows xcertplay (https://github.com/shilapi/xcertplay) `airplay/MicrophonePacketizer.kt`.
 */
class MicrophonePackets(
    private val key: ByteArray,
    private val payloadType: Int,
    private val frames: Int,
    private val counter: java.util.concurrent.atomic.AtomicLong = java.util.concurrent.atomic.AtomicLong(0L),
) {
    /** [sample] is where the packet's first sample was captured, so a packet lost before it leaves a gap, not a shift. */
    fun seal(body: ByteArray, sample: Long = counter.get() * frames): ByteArray {
        val seq = counter.getAndIncrement()
        val header = ByteArray(AudioPacketOpener.RTP_HEADER_LEN)
        header[0] = 0x80.toByte()
        header[1] = (payloadType and 0x7f).toByte()
        // The sequence number and the nonce count packets; only the timestamp follows the samples.
        val timestamp = sample
        for (i in 0 until 2) header[2 + i] = (seq ushr (8 - 8 * i)).toByte()
        for (i in 0 until 4) header[4 + i] = (timestamp ushr (24 - 8 * i)).toByte()
        val nonceTail = ByteArray(8) { (seq ushr (8 * it)).toByte() }
        return header + CarPlayCrypto.chachaSeal(key, ByteArray(4) + nonceTail, body, header.copyOfRange(4, header.size)) + nonceTail
    }
}

/**
 * One recording's owner, between the stream that wants it and the thread that records. Once [retire] was called, no
 * recorder starts any more, and one that runs is stopped, without the caller waiting for the driver.
 */
internal class CaptureHandle(private val inBackground: (() -> Unit) -> Unit = { Thread(it, "carplay-mic-stop").apply { isDaemon = true }.start() }) {
    private var retired = false
    private var starting = false
    private var stop: (() -> Unit)? = null
    private val stopped = java.util.concurrent.CountDownLatch(1)

    val isRetired: Boolean get() = synchronized(this) { retired }

    /**
     * Runs [start] unless retired, and keeps [stop] for [retire], which is the only one that runs it, once. A retire
     * during [start] waits for nothing: the stop runs as soon as the start ended. A start that throws leaves nothing to
     * stop, and still lets a retire that came meanwhile finish. False when nothing runs.
     */
    fun begin(start: () -> Unit, stop: () -> Unit): Boolean {
        synchronized(this) {
            if (retired) return false
            starting = true
        }
        try {
            start()
        } catch (e: Throwable) {
            val late = synchronized(this) { starting = false; retired }
            if (late) stopped.countDown()
            throw e
        }
        val late = synchronized(this) {
            starting = false
            this.stop = stop
            retired
        }
        if (late) stopNow(stop)
        return !late
    }

    /** From any thread; returns at once. The stop runs off the caller's thread, so a driver that hangs holds nobody. */
    fun retire() {
        val now = synchronized(this) {
            if (retired) return
            retired = true
            if (starting) return
            stop
        }
        if (now == null) stopped.countDown() else stopNow(now)
    }

    private fun stopNow(stop: () -> Unit) {
        val job = {
            try {
                stop()
            } catch (e: RuntimeException) {
                com.andrerinas.openheadunit.utils.AppLog.w("CarPlayMic: driver stop failed (${e.javaClass.simpleName}: ${e.message})")
            } finally {
                stopped.countDown()
            }
        }
        // A thread that cannot be made: the stop runs here rather than never, so nobody waits for it in vain.
        try {
            inBackground(job)
        } catch (e: Throwable) {
            com.andrerinas.openheadunit.utils.AppLog.w("CarPlayMic: the stop could not go to its own thread (${e.javaClass.simpleName}); it runs here")
            job()
        }
    }

    /**
     * For the recording thread as it ends, whatever ended it: retires, and waits up to [ms] for the stop. True when the
     * recorder may be released now. An interrupt does not cut the wait short; it is kept for the caller.
     */
    fun finish(ms: Long): Boolean {
        retire()
        return awaitStopped(ms)
    }

    /** False when a stop of [retire] did not return in time. Not interruptible: the interrupt stays set afterwards. */
    fun awaitStopped(ms: Long): Boolean {
        if (!isRetired) return true
        val forever = ms >= Long.MAX_VALUE / 1_000_000
        val end = if (forever) 0L else System.nanoTime() + ms * 1_000_000
        var interrupted = false
        try {
            while (true) {
                try {
                    if (forever) { stopped.await(); return true }
                    return stopped.await(maxOf(0L, end - System.nanoTime()), java.util.concurrent.TimeUnit.NANOSECONDS)
                } catch (e: InterruptedException) {
                    interrupted = true
                }
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt()
        }
    }
}

/**
 * The unit's microphone as one physical thing: held from the recorder's creation until it is released, which may be
 * after its recording thread ended when the driver's stop is slow. A new recording waits a while for the one before, and
 * records nothing while it is still held.
 */
internal class MicOwner {
    private val lock = java.util.concurrent.locks.ReentrantLock()
    private val free = lock.newCondition()
    private var held = false

    /**
     * True when taken. A caller that was interrupted, or is [cancelled], before or while it waits gets false, also when
     * the microphone is free: a recording that ended does not take it. The interrupt is kept. [cancelled] is looked at
     * every [SLICE_MS] while waiting.
     */
    fun take(ms: Long, cancelled: () -> Boolean = { false }): Boolean {
        lock.lock()
        try {
            var left = java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(ms)
            while (true) {
                if (Thread.currentThread().isInterrupted || cancelled()) return false
                if (!held) break
                if (left <= 0L) return false
                val slice = minOf(left, java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(SLICE_MS))
                left -= try { slice - free.awaitNanos(slice) } catch (e: InterruptedException) { Thread.currentThread().interrupt(); return false }
            }
            held = true
            return true
        } finally {
            lock.unlock()
        }
    }

    private companion object {
        const val SLICE_MS = 50L
    }

    fun give() {
        lock.lock()
        try { held = false; free.signalAll() } finally { lock.unlock() }
    }

    val isHeld: Boolean get() { lock.lock(); try { return held } finally { lock.unlock() } }
}

/**
 * The unit's one physical microphone, for every recorder of this app: CarPlay's here and Android Auto's MicRecorder. Held
 * from a recorder's creation until it was released, so one of them never opens it while the other's driver still lets go.
 */
object PhysicalMicrophone {
    internal val owner = MicOwner()
    /** How long a new recorder waits for the one before. */
    const val WAIT_MS = 2_000L
}

/** The unit's microphone, with the choices of the app's microphone settings. */
class CallMicrophone(private val context: Context) : CarPlayMicrophone {
    /** Each recording's owner, made by whichever comes first, the recording or its retire. */
    private val handles = java.util.WeakHashMap<Thread, CaptureHandle>()

    private fun handle(thread: Thread): CaptureHandle = synchronized(handles) { handles.getOrPut(thread) { CaptureHandle() } }

    /** Stopping the recorder ends a read that waits; its thread then releases everything. Also before it began. */
    override fun retire(thread: Thread) = handle(thread).retire()

    @SuppressLint("MissingPermission")
    override fun capture(sampleRate: Int, frames: Int, codec: Codec, send: (Encoded) -> Unit) {
        val handle = handle(Thread.currentThread())
        if (handle.isRetired) return
        val settings = Settings(context)
        if (!settings.useHeadUnitMicrophone) return AppLog.w("CarPlayMic: switched off in the settings")
        if (PermissionChecker.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PermissionChecker.PERMISSION_GRANTED) {
            return AppLog.w("CarPlayMic: no microphone permission")
        }
        // The stream may have ended already.
        if (Thread.currentThread().isInterrupted) return
        val claim = MicRecorder.foregroundClaim
        if (claim == null || !claim.claim()) return AppLog.w("CarPlayMic: the service may not record now")
        // The recorder before, also Android Auto's, is released first, also when its driver's stop was slow. A stream that
        // ended while this waited takes nothing.
        if (!MIC.take(STOP_WAIT_MS) { handle.isRetired }) {
            runCatching { claim.release() }
            return AppLog.w("CarPlayMic: the microphone is still held by the recording before, or the stream ended; not recording")
        }
        if (handle.isRetired || Thread.currentThread().isInterrupted) {
            MIC.give()
            runCatching { claim.release() }
            return
        }
        var recorder: AudioRecord? = null
        var echo: AcousticEchoCanceler? = null
        var encoder: VoiceEncoder? = null
        var packets = 0
        var peak = 0
        var captured = 0L
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            encoder = when (codec) {
                Codec.OPUS -> Opus.encoder(sampleRate)
                Codec.AAC_ELD -> AacEld.encoder(sampleRate, frames)
                else -> null
            }
            val pcm = ByteArray(frames * 2)
            val source = source(settings.micInputSource)
            val least = AudioRecord.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val record = AudioRecord(source, sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(least * 2, pcm.size * 4))
            recorder = record
            if (record.state != AudioRecord.STATE_INITIALIZED) throw IOException("the microphone did not open at $sampleRate Hz")
            if (AcousticEchoCanceler.isAvailable()) echo = AcousticEchoCanceler.create(record.audioSessionId)?.also { it.enabled = true }
            if (Thread.currentThread().isInterrupted || !handle.begin({ record.startRecording() }, { record.stop() })) {
                throw IOException("the stream ended before the recording began")
            }
            AppLog.i("CarPlayMic: recording at $sampleRate Hz, $frames samples a packet, source=$source, codec=$codec, echo canceller=${echo != null}")
            while (!Thread.currentThread().isInterrupted && !handle.isRetired) {
                var filled = 0
                while (filled < pcm.size) {
                    val read = record.read(pcm, filled, pcm.size - filled)
                    if (read <= 0) throw IOException("the microphone stopped ($read)")
                    filled += read
                }
                peak = maxOf(peak, peak(pcm))
                val bodies = encoder?.encode(pcm) ?: listOf(Encoded(AudioPacketOpener.swapS16InPlace(pcm.copyOf()), captured))
                captured += frames
                for (body in bodies) { send(body); packets++ }
            }
        } catch (e: Exception) {
            // Also the normal end: the call's socket closes under us.
            AppLog.i("CarPlayMic: ended (${e.javaClass.simpleName}: ${e.message})")
        } finally {
            AppLog.i("CarPlayMic: $packets packets sent, loudest sample $peak")
            runCatching { echo?.release() }
            // The one stop runs through the handle, once, also after an interrupt or a start that threw; the recorder is
            // released, and the microphone given back, only once that stop returned.
            val made = recorder
            if (handle.finish(STOP_WAIT_MS)) {
                releaseThenGive(made)
            } else {
                AppLog.w("CarPlayMic: the microphone's driver did not return from its stop; no recording until it does")
                Thread({ handle.awaitStopped(Long.MAX_VALUE); releaseThenGive(made) }, "carplay-mic-release").apply { isDaemon = true }.start()
            }
            runCatching { encoder?.close() }
            runCatching { claim.release() }
            synchronized(handles) { handles.remove(Thread.currentThread()) }
        }
    }

    /**
     * Releases the recorder, then gives the microphone back. A release that throws is said apart: Android's release
     * frees the native recorder at its start, so the microphone is given back all the same, never kept for good.
     */
    private fun releaseThenGive(made: AudioRecord?) {
        try { made?.release() } catch (e: Exception) {
            AppLog.w("CarPlayMic: the recorder's release failed (${e.javaClass.simpleName}); the microphone is given back all the same")
        } finally {
            MIC.give()
        }
    }

    companion object {
        private const val STOP_WAIT_MS = PhysicalMicrophone.WAIT_MS
        /** The unit's microphone, held until its last recorder was released; shared with Android Auto's recorder. */
        private val MIC get() = PhysicalMicrophone.owner

        /** Why this unit's microphone would not record for a call now, or null: told once per start, so a silent call has a reason in the log. */
        fun problem(context: Context): String? = when {
            !Settings(context).useHeadUnitMicrophone -> "it is switched off in the settings"
            PermissionChecker.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PermissionChecker.PERMISSION_GRANTED -> "the app may not record"
            else -> null
        }

        /** The source chosen in the settings; with no choice made, the one meant for calls, for its echo cancelling. */
        fun source(setting: Int): Int = when (setting) {
            1 -> AudioSource.MIC
            2 -> AudioSource.VOICE_RECOGNITION
            else -> AudioSource.VOICE_COMMUNICATION
        }

        /** The loudest 16-bit sample, every fourth one looked at: tells a dead microphone from a working one in the log. */
        fun peak(pcm: ByteArray): Int {
            var peak = 0
            for (i in 0 until pcm.size - 1 step 8) peak = maxOf(peak, Math.abs((pcm[i].toInt() and 0xff) or (pcm[i + 1].toInt() shl 8)))
            return peak
        }
    }
}
