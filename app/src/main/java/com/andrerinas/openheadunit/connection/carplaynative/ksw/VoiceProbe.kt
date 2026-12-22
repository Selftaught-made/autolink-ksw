// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.connection.carplaynative.ksw

import com.andrerinas.openheadunit.utils.AppLog
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.math.PI
import kotlin.math.sin

/**
 * Whether a voice codec of this unit really works: a listed codec may still fail, and then a call would be silent. A
 * short tone has to come through the encoder and the decoder, at each rate that is offered to the phone.
 */
internal object VoiceProbe {
    private const val PACKETS = 40
    private const val TONE = 10_000
    private const val LOUD = 3_000

    enum class Verdict { WORKS, FAILS, UNKNOWN }

    /**
     * The thread of each codec family's last test: one that is still in a codec of that family is never joined by a
     * second one, also not by another test of the same family (the microphone's and the playback's AAC-ELD share a driver).
     */
    private val testing = HashMap<String, Thread>()

    /**
     * Runs [test] on its own thread for at most [limitMs]; one that is too slow is interrupted, so its codecs are let go.
     * [Verdict.UNKNOWN] when it did not finish in time, or the one before still runs, as a codec may ignore the
     * interrupt: nothing is known then, and no second thread is put into that codec. [family] names the codecs [test]
     * uses; tests of one family never run at once.
     */
    fun run(name: String, limitMs: Long, family: String = name, test: () -> Boolean): Verdict {
        val task = FutureTask(test)
        val thread = Thread(task, "carplay-${name.lowercase()}-test").apply { isDaemon = true }
        synchronized(testing) {
            if (testing[family]?.isAlive == true) {
                AppLog.w("CarPlayMic: a test of $family from before is still in its codec; $name is not known now")
                return Verdict.UNKNOWN
            }
            testing[family] = thread
            // Started in the same step, so a second caller never finds a thread that is there but not alive yet.
            thread.start()
        }
        val result = runCatching { task.get(limitMs, TimeUnit.MILLISECONDS) }
        task.cancel(true)
        if (result.exceptionOrNull() !is TimeoutException) {
            // CR2-07: wait briefly for the finished probe thread to exit so an immediate
            // back-to-back probe in the same codec family does not spuriously see isAlive == true.
            try {
                thread.join(250)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        val verdict = when (val e = result.exceptionOrNull()) {
            null -> if (result.getOrThrow()) Verdict.WORKS else Verdict.FAILS
            is ExecutionException -> Verdict.FAILS
            is TimeoutException -> Verdict.UNKNOWN
            else -> Verdict.UNKNOWN
        }
        val words = when (verdict) { Verdict.WORKS -> "works"; Verdict.FAILS -> "does not work"; Verdict.UNKNOWN -> "is not known yet" }
        AppLog.i("CarPlayMic: $name $words on this unit${result.exceptionOrNull()?.let { " (${it.javaClass.simpleName}: ${it.message})" }.orEmpty()}")
        return verdict
    }

    fun toneComesThrough(rate: Int, frames: Int, makeEncoder: () -> VoiceEncoder, makeDecoder: () -> VoiceDecoder): Boolean =
        makeDecoder().use { decoder ->
            makeEncoder().use { encoder ->
                (0 until PACKETS).asSequence().takeWhile { !Thread.currentThread().isInterrupted }
                    .any { n -> encoder.encode(tone(n, rate, frames)).any { CallMicrophone.peak(decoder.decode(it.body)) > LOUD } }
            }
        }

    /** Packet [n] of a 500 Hz tone. */
    private fun tone(n: Int, rate: Int, frames: Int): ByteArray {
        val pcm = ByteBuffer.allocate(frames * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until frames) pcm.putShort((TONE * sin(2 * PI * 500 * (n.toLong() * frames + i) / rate)).toInt().toShort())
        return pcm.array()
    }
}
