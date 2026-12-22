// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.decoder.audio

import android.Manifest
import android.app.Application
import com.andrerinas.openheadunit.connection.carplaynative.ksw.PhysicalMicrophone
import com.andrerinas.openheadunit.utils.Settings
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * R5-6: Android Auto's real [MicRecorder] and the one physical microphone it shares with CarPlay's recorder. Android's
 * recorder and the foreground service are Robolectric's and a stand-in; which microphone the unit routes is for the car.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [29])
class MicRecorderSharedMicrophoneTest {
    private val app: Application = RuntimeEnvironment.getApplication()
    private val mic = PhysicalMicrophone.owner
    private val claim = mock<MicRecorder.ForegroundMicrophoneClaim> { on { claim() } doReturn true }
    private val current = AtomicBoolean(true)
    private lateinit var recorder: MicRecorder
    private var carPlayHolds = false

    @Before fun setUp() {
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        Settings(app).useHeadUnitMicrophone = true
        MicRecorder.foregroundClaim = claim
        recorder = MicRecorder(app) { it() }
        recorder.listener = object : MicRecorder.Listener {
            override fun onMicDataAvailable(mic_buf: ByteArray, mic_audio_len: Int, peak: Int) = Unit
            override fun isCurrent(): Boolean = current.get()
        }
    }

    @After fun tearDown() {
        recorder.stop()
        if (carPlayHolds) mic.give()
        MicRecorder.foregroundClaim = null
    }

    /** CarPlay's recorder holds the microphone, as while its driver's stop is slow. */
    private fun carPlayTakes() { assertTrue(mic.take(0)); carPlayHolds = true }
    private fun carPlayGives() { carPlayHolds = false; mic.give() }

    private fun startInBackground(result: AtomicInteger) = Thread { result.set(recorder.start()) }.apply { start() }

    @Test(timeout = 10_000)
    fun `a request withdrawn while CarPlay holds the microphone ends its wait early, opens nothing and holds nothing`() {
        carPlayTakes()
        val result = AtomicInteger(1)
        val began = System.nanoTime()
        val starting = startInBackground(result)
        Thread.sleep(200)
        assertTrue("it waits for the microphone", starting.isAlive)
        current.set(false)
        starting.join(1_000)
        assertFalse(starting.isAlive)
        assertTrue("well before the 2 s bound", System.nanoTime() - began < 1_500_000_000L)
        assertEquals(MicRecorder.ERROR_RECORDER_FAILED, result.get())
        verify(claim, never()).claim()
        carPlayGives()
        assertTrue("Android Auto holds nothing", mic.take(0))
        mic.give()
    }

    @Test(timeout = 10_000)
    fun `a request still current when CarPlay's slow stop ends records, and keeps CarPlay out until its own stop`() {
        carPlayTakes()
        val result = AtomicInteger(1)
        val starting = startInBackground(result)
        Thread.sleep(300)
        verify(claim, never()).claim()
        carPlayGives()
        starting.join(2_000)
        assertEquals(0, result.get())
        verify(claim, times(1)).claim()
        assertFalse("CarPlay's recorder waits while Android Auto records", mic.take(100))
        val withdrawn = AtomicBoolean(false)
        val carPlay = Thread { withdrawn.set(!mic.take(PhysicalMicrophone.WAIT_MS) { true }) }.apply { start() }
        carPlay.join(500)
        assertTrue("a CarPlay wait whose stream was retired gives up at once", withdrawn.get())
        recorder.stop()
        verify(claim).release()
        assertTrue("free after Android Auto's stop", mic.take(0))
        mic.give()
    }

    @Test(timeout = 10_000)
    fun `withdrawn between taking the microphone and opening the recorder, nothing is opened and the microphone goes back`() {
        // The wait's look sees the request current and takes the free microphone; every later look sees it withdrawn.
        val looks = AtomicInteger()
        recorder.listener = object : MicRecorder.Listener {
            override fun onMicDataAvailable(mic_buf: ByteArray, mic_audio_len: Int, peak: Int) = Unit
            override fun isCurrent(): Boolean = looks.incrementAndGet() == 1
        }
        assertEquals(MicRecorder.ERROR_RECORDER_FAILED, recorder.start())
        assertTrue("the wait looked once, the step after it once more", looks.get() >= 2)
        verify(claim, never()).claim()
        assertTrue("given back", mic.take(0))
        mic.give()
    }

    @Test(timeout = 10_000)
    fun `R6-4 a start that fails after the foreground claim keeps the microphone until the stop has let go of the claim`() {
        val failing = mock<MicRecorder.ForegroundMicrophoneClaim>()
        var freeAtRelease: Boolean? = null
        org.mockito.kotlin.whenever(failing.claim()).thenAnswer {
            // The setting is turned off just after the claim: the recorder is then never made.
            Settings(app).useHeadUnitMicrophone = false
            true
        }
        org.mockito.kotlin.whenever(failing.release()).thenAnswer {
            freeAtRelease = mic.take(0).also { if (it) mic.give() }
            Unit
        }
        MicRecorder.foregroundClaim = failing
        assertEquals(MicRecorder.ERROR_DISABLED, recorder.start())
        assertFalse("still Android Auto's while its claim is held", mic.take(0).also { if (it) mic.give() })
        recorder.stop()
        verify(failing, times(1)).release()
        assertEquals("not free while the claim was being let go of", false, freeAtRelease)
        assertTrue("free after the stop", mic.take(0))
        mic.give()
    }
}
