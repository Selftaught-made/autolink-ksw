package com.andrerinas.openheadunit.connection.carplaynative

import com.andrerinas.openheadunit.connection.carplaynative.airplay.InfoPlist
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CarPlayNativeInfoTest {
    @Test fun additionalMediaRequiresActiveWirelessModuleAndAudioOutput() {
        for (wireless in listOf(false, true)) for (module in listOf(false, true)) for (disabled in listOf(false, true)) {
            val cfg = CarPlayNativeInfo.config(
                product, "", 1280, 720, 160, CarPlayNativeOptions(disableAudioOutput = disabled),
                wireless = wireless, overKswModule = module,
            )
            assertEquals(wireless && module && !disabled, cfg.kswMainMedia)
        }
    }


    private val product = CarPlayNativeProduct("Open Headunit", "OpenHeadunit1,1", "Open Headunit", "4.2.0", "1.0")

    @Test
    fun `default options keep 60 fps, audio enabled, left-hand drive, and display dpi`() {
        val cfg = CarPlayNativeInfo.config(product, "AA:BB:CC:DD:EE:FF", 1280, 736, 160)
        assertEquals(60L, cfg.main.fps)
        assertFalse(cfg.disableAudioOutput)
        assertFalse(cfg.rightHandDrive)
        assertFalse(cfg.main.uiNight)
        assertFalse(cfg.main.mapNight)
        assertEquals(InfoPlist.mmAtDpi(cfg.main.widthPixels, 160.0), cfg.main.widthPhysicalMm)
    }

    @Test
    fun `custom options forward RHD, night mode, audio sink off, clamped fps, and override dpi`() {
        val opts = CarPlayNativeOptions(
            rightHandDrive = true,
            nightMode = true,
            disableAudioOutput = true,
            fps = 30,
            overrideDpi = 240,
        )
        val cfg = CarPlayNativeInfo.config(product, "AA:BB:CC:DD:EE:FF", 1280, 736, 160, opts)
        assertTrue(cfg.rightHandDrive)
        assertTrue(cfg.disableAudioOutput)
        assertTrue(cfg.main.uiNight)
        assertTrue(cfg.main.mapNight)
        assertEquals(30L, cfg.main.fps)
        assertEquals(InfoPlist.mmAtDpi(cfg.main.widthPixels, 240.0), cfg.main.widthPhysicalMm)
    }

    @Test
    fun `fps is clamped to valid range`() {
        val low = CarPlayNativeInfo.config(product, "AA:BB:CC:DD:EE:FF", 1280, 720, 160, CarPlayNativeOptions(fps = 5))
        val high = CarPlayNativeInfo.config(product, "AA:BB:CC:DD:EE:FF", 1280, 720, 160, CarPlayNativeOptions(fps = 120))
        assertEquals(CarPlayNativeOptions.MIN_FPS.toLong(), low.main.fps)
        assertEquals(CarPlayNativeOptions.MAX_FPS.toLong(), high.main.fps)
    }

    @Test
    fun `auto CarPlay DPI uses recommended density for screen preset`() {
        val opts = CarPlayNativeOptions(
            overrideDpi = 0,
            displaySizePreset = com.andrerinas.openheadunit.utils.SystemOptimizer.DisplaySizePreset.STANDARD_9_10,
        )
        val cfg = CarPlayNativeInfo.config(product, "AA:BB:CC:DD:EE:FF", 1920, 1200, 320, opts)
        assertEquals(InfoPlist.mmAtDpi(cfg.main.widthPixels, 200.0), cfg.main.widthPhysicalMm)
    }

    @Test
    fun `CarPlay FPS steps down to 30 when hardware decoder reports sustains=false at 60`() {
        val capped = CarPlayNativeInfo.config(
            product, "AA:BB:CC:DD:EE:FF", 1920, 720, 240,
            CarPlayNativeOptions(fps = 60),
            sustainsRequestedFps = false,
            sustains30Fps = true,
        )
        assertEquals(30L, capped.main.fps)

        val unknownSustains = CarPlayNativeInfo.config(
            product, "AA:BB:CC:DD:EE:FF", 1920, 720, 240,
            CarPlayNativeOptions(fps = 60),
            sustainsRequestedFps = null,
            sustains30Fps = null,
        )
        assertEquals(60L, unknownSustains.main.fps)

        val sustains60 = CarPlayNativeInfo.config(
            product, "AA:BB:CC:DD:EE:FF", 1920, 720, 240,
            CarPlayNativeOptions(fps = 60),
            sustainsRequestedFps = true,
            sustains30Fps = true,
        )
        assertEquals(60L, sustains60.main.fps)

        val sustainsNeither = CarPlayNativeInfo.config(
            product, "AA:BB:CC:DD:EE:FF", 1920, 720, 240,
            CarPlayNativeOptions(fps = 60),
            sustainsRequestedFps = false,
            sustains30Fps = false,
        )
        assertEquals(30L, sustainsNeither.main.fps)
        assertEquals(
            CarPlayFpsPolicy.Decision(30, CarPlayFpsPolicy.Reason.CAPPED_BEST_EFFORT_UNPROVEN_30),
            CarPlayFpsPolicy.decide(60, sustainsRequestedFps = false, sustainsCapFps = false),
        )
        assertEquals(
            CarPlayFpsPolicy.Decision(30, CarPlayFpsPolicy.Reason.CAPPED_SUSTAINS_30),
            CarPlayFpsPolicy.decide(60, sustainsRequestedFps = false, sustainsCapFps = true),
        )
    }
}
