// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.connection.carplaynative

import android.app.Application
import android.os.Build
import com.andrerinas.openheadunit.connection.carplaybox.BoxVideoSink
import com.andrerinas.openheadunit.utils.Settings
import com.andrerinas.openheadunit.utils.SystemOptimizer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * CR7-14 tests: CarPlay-only FPS setting (Automatic default [O6], 30, 60), Android Auto fpsLimit
 * untouched, 60 skips sustains=false ONLY when rateSupported==true (stays 30 on false/null [O9]),
 * and dropped-frame fallback applies to the NEXT session only.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [Build.VERSION_CODES.Q])
class Cr714CarPlayFpsSettingTest {

    private val product = CarPlayNativeProduct("AutoLink", "OpenHeadunit1,1", "AutoLink", "4.2.0", "1.0")

    @Test
    fun `Automatic is default, Android Auto fpsLimit is completely independent of CarPlay FPS mode`() {
        val ctx = RuntimeEnvironment.getApplication()
        val settings = Settings(ctx)
        assertEquals("O6: CarPlay FPS default must be AUTO", Settings.CarPlayFpsMode.AUTO, settings.carPlayFpsMode)
        assertEquals("Android Auto fpsLimit default must stay 60", 60, settings.fpsLimit)

        // Changing CarPlay FPS mode NEVER touches Android Auto's fpsLimit
        settings.carPlayFpsMode = Settings.CarPlayFpsMode.FPS_30
        assertEquals(60, settings.fpsLimit)
        assertEquals(30, CarPlayNativeOptions.fromSettings(settings, false, SystemOptimizer.DisplaySizePreset.STANDARD_9_10).fps)

        // CR8-12: CarPlay Automatic uses today's rule including stored fpsLimit (30) as requested rate,
        // without changing Android Auto's fpsLimit; explicit FPS_60 requests 60 independently.
        settings.carPlayFpsMode = Settings.CarPlayFpsMode.AUTO
        settings.fpsLimit = 30
        val cpOpts = CarPlayNativeOptions.fromSettings(settings, false, SystemOptimizer.DisplaySizePreset.STANDARD_9_10)
        assertEquals(Settings.CarPlayFpsMode.AUTO, cpOpts.fpsMode)
        assertEquals(30, cpOpts.fps)
        assertEquals(30, settings.fpsLimit)

        settings.carPlayFpsMode = Settings.CarPlayFpsMode.FPS_60
        val cpOpts60 = CarPlayNativeOptions.fromSettings(settings, false, SystemOptimizer.DisplaySizePreset.STANDARD_9_10)
        assertEquals(60, cpOpts60.fps)
        assertEquals(30, settings.fpsLimit)
    }

    @Test
    fun `Automatic equals today, 30 always 30, and 60 skips sustains=false ONLY when rateSupported is true (O9)`() {
        // 1. AUTO equals today's exact decide() across every (sustainsReq, sustains30) pair
        for (sustainsReq in listOf(null, true, false)) {
            for (sustains30 in listOf(null, true, false)) {
                val today = CarPlayFpsPolicy.decide(60, sustainsRequestedFps = sustainsReq, sustainsCapFps = sustains30)
                val auto = CarPlayFpsPolicy.decideForMode(
                    mode = Settings.CarPlayFpsMode.AUTO,
                    requestedFps = 60,
                    sustainsRequestedFps = sustainsReq,
                    sustainsCapFps = sustains30,
                    rateSupported = true,
                )
                assertEquals("AUTO must match today's rule for sustainsReq=$sustainsReq sustains30=$sustains30", today, auto)
            }
        }

        // 2. FPS_30 always offers 30 even when decoder sustains 60
        assertEquals(
            CarPlayFpsPolicy.Decision(30, CarPlayFpsPolicy.Reason.WITHIN_CAP),
            CarPlayFpsPolicy.decideForMode(Settings.CarPlayFpsMode.FPS_30, sustainsRequestedFps = true, rateSupported = true),
        )

        // 3. FPS_60 skips sustains=false ONLY when rateSupported == true
        val forced60 = CarPlayFpsPolicy.decideForMode(
            mode = Settings.CarPlayFpsMode.FPS_60,
            sustainsRequestedFps = false,
            sustainsCapFps = true,
            rateSupported = true,
        )
        assertEquals(60, forced60.fps)
        assertEquals(CarPlayFpsPolicy.Reason.FORCED_60_RATE_SUPPORTED, forced60.reason)

        // 4. FPS_60 with rateSupported == false OR null (O9: < API 29 / null performance points) MUST stay 30!
        val unsupported60 = CarPlayFpsPolicy.decideForMode(
            mode = Settings.CarPlayFpsMode.FPS_60,
            sustainsRequestedFps = false,
            sustainsCapFps = true,
            rateSupported = false,
        )
        assertEquals(30, unsupported60.fps)
        assertEquals(CarPlayFpsPolicy.Reason.CAPPED_RATE_UNSUPPORTED_30, unsupported60.reason)

        val unknownRate60 = CarPlayFpsPolicy.decideForMode(
            mode = Settings.CarPlayFpsMode.FPS_60,
            sustainsRequestedFps = null,
            sustainsCapFps = null,
            rateSupported = null,
        )
        assertEquals("O9: rateSupported=null must stay 30 under FPS_60", 30, unknownRate60.fps)
        assertEquals(CarPlayFpsPolicy.Reason.CAPPED_RATE_UNSUPPORTED_30, unknownRate60.reason)
        // O9: missing codec / performance points lookup never throws
        assertEquals("n/a", CarPlayFpsPolicy.formatPerformancePoints(null, "video/avc"))
        val unknownPts = CarPlayFpsPolicy.formatPerformancePoints("OMX.nonexistent.codec", "video/avc")
        assertEquals(true, unknownPts == "none" || unknownPts == "unavailable" || unknownPts == "n/a")
    }

    @Test
    fun `dropped-frame fallback caps the NEXT session to 30 without changing the current session`() {
        val opts60 = CarPlayNativeOptions(fps = 60, fpsMode = Settings.CarPlayFpsMode.FPS_60)
        // Session 1 (no fallback yet): negotiates 60 fps when rateSupported == true
        val session1 = CarPlayNativeInfo.config(
            product, "02:AA:00:00:00:01", 1920, 720, 240, opts60,
            sustainsRequestedFps = false, sustains30Fps = true,
            rateSupported = true, droppedFramesFallback = false,
        )
        assertEquals(60L, session1.main.fps)

        // After dropped frames occurred during session 1 -> NEXT session (session 2) falls back to 30 fps!
        val session2 = CarPlayNativeInfo.config(
            product, "02:AA:00:00:00:01", 1920, 720, 240, opts60,
            sustainsRequestedFps = false, sustains30Fps = true,
            rateSupported = true, droppedFramesFallback = true,
        )
        assertEquals(30L, session2.main.fps)
        assertNotEquals(session1.main.fps, session2.main.fps)

        // Default BoxVideoSink.droppedFrames() is 0L
        val stubSink = object : BoxVideoSink {
            override fun decode(buf: ByteArray, off: Int, len: Int) {}
            override fun hookKeyframeRequests(request: (String) -> Unit) {}
            override fun unhookKeyframeRequests() {}
            override fun stop(reason: String) {}
        }
        assertEquals(0L, stubSink.droppedFrames())
    }
}
