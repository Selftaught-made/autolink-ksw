// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.connection.carplaynative.airplay

import android.app.Application
import android.content.Intent
import android.location.Location
import android.os.Build
import com.andrerinas.openheadunit.R
import com.andrerinas.openheadunit.connection.carplaynative.airplay.AirPlayCommands
import com.andrerinas.openheadunit.connection.carplaynative.codec.BinaryPlist
import com.andrerinas.openheadunit.connection.carplaynative.codec.PlistValue
import com.andrerinas.openheadunit.connection.carplaynative.wireless.CarPlayWirelessManager
import com.andrerinas.openheadunit.contract.LocationUpdateIntent
import com.andrerinas.openheadunit.location.LastKnownLocationStorePolicy
import com.andrerinas.openheadunit.utils.NightMode
import com.andrerinas.openheadunit.utils.NightModeManager
import com.andrerinas.openheadunit.utils.Settings
import com.andrerinas.openheadunit.utils.TwilightCalculator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.util.Calendar
import java.util.TimeZone
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * CR7-11 tests: live CarPlay night mode (O8 + O9).
 * Covers:
 * - AirPlayCommands.setNightMode payload format
 * - AirPlayServer gating on RECORD answered + eventReady, no duplicate sends, live /info value
 * - Auto sunrise/sunset parity with Android Auto in June & December (just before/after sunrise & sunset)
 * - Auto ignoring Android dark mode once a place is known
 * - Auto without a place following Android dark mode, then switching over when a fix arrives
 * - First real fix close to built-in default coordinates still stored & detected by key presence
 * - System mode following dark mode live
 * - Unresolved readings (e.g. missing light sensor / O9) sending nothing live and falling back at connect
 * - EffectiveOfferConfig excluding nightMode so night changes never restart the listener
 * - UI labels & help text mentioning CarPlay and System
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [Build.VERSION_CODES.Q])
class Cr711CarPlayNightModeTest {

    private fun testInfo() = InfoPlist.Config(
        deviceName = "AutoLink", deviceId = "02:00:00:00:00:02", btMac = "02:00:00:00:00:02", sourceVersion = "1.0",
        model = "OpenHeadunit1,1", manufacturer = "AutoLink", hevc = false,
        main = InfoPlist.Display(1280, 720, viewArea = InfoPlist.Insets()),
        entertainmentSampleRate = 48000, disableAudioOutput = false, oemLabel = "AutoLink", rightHandDrive = false,
        appearanceSetting = 1, offerMainHighMedia = false, offerOpus = false,
    )

    @Test
    fun `AirPlayCommands setNightMode encodes type and params nightMode boolean`() {
        val dark = AirPlayCommands.setNightMode(true)
        assertEquals("setNightMode", dark["type"]?.asText)
        assertEquals(true, (dark["params"] as PlistValue.Dict)["nightMode"]?.asBool)

        val light = AirPlayCommands.setNightMode(false)
        assertEquals("setNightMode", light["type"]?.asText)
        assertEquals(false, (light["params"] as PlistValue.Dict)["nightMode"]?.asBool)
    }

    @Test
    fun `AirPlayServer holds setNightMode before RECORD, sends once after RECORD+eventReady, deduplicates, and serves live info`() {
        val loopback = InetAddress.getLoopbackAddress()
        val identity = AirPlayIdentity.generate()
        val liveNight = AtomicBoolean(true)
        val listener = object : AirPlayServer.Listener {
            override fun onControlConnection(peer: String) {}
            override fun onVideoSize(width: Int, height: Int) {}
            override fun onStreaming() {}
            override fun onEnded(reason: String) {}
            override fun onEndedBeforeSetup(reason: String) {}
        }
        val server = AirPlayServer(
            bindAddress = loopback,
            info = testInfo(),
            identity = identity,
            pairings = PairingStore(),
            signer = StubSigner(),
            video = RecordingVideoSink(),
            audio = RecordingAudioSink(),
            listener = listener,
            elapsed = { 1000L },
            acceptsPeer = { true },
            currentNightMode = { liveNight.get() },
        )
        val port = server.start()
        val phone = FakeAirPlayPhone(loopback, port)
        try {
            phone.pair(identity)
            // Connect /info MUST reflect liveNight == true (even though static testInfo had false!)
            val infoDict = phone.info()
            val displays = infoDict["displays"]!!.asItems!!
            val mainDisplay = displays.first() as PlistValue.Dict
            assertEquals("connect /info must equal live night mode", 1L, mainDisplay["uiAppearanceMode"]?.asLong)
            assertEquals("connect /info mapAppearanceMode must equal live night mode", 1L, mainDisplay["mapAppearanceMode"]?.asLong)

            val ports = phone.setupSession(timingSocket = null, keepAlive = false, offerTunnel = false)
            phone.connectEvents(ports.event)

            // Queue changes BEFORE RECORD: last wanted value (false) must be held, NOT sent before RECORD!
            server.setNightMode(true)
            server.setNightMode(false)

            // Now send RECORD -> server answers 200, THEN flushes pending setNightMode(false) ONCE
            assertEquals(200, phone.record().status)
            val evt1 = phone.nextEvent()
            assertEquals(AirPlayCommands.TYPE_NIGHT_MODE, phone.eventType(evt1))
            val body1 = BinaryPlist.decode(evt1.body) as PlistValue.Dict
            assertEquals(false, (body1["params"] as PlistValue.Dict)["nightMode"]?.asBool)
            phone.answerEvent(evt1)

            // Duplicate false must NOT send again; true MUST send once
            server.setNightMode(false)
            server.setNightMode(true)
            val evt2 = phone.nextEvent()
            assertEquals(AirPlayCommands.TYPE_NIGHT_MODE, phone.eventType(evt2))
            val body2 = BinaryPlist.decode(evt2.body) as PlistValue.Dict
            assertEquals(true, (body2["params"] as PlistValue.Dict)["nightMode"]?.asBool)
            phone.answerEvent(evt2)
        } finally {
            runCatching { phone.close() }
            runCatching { server.close() }
        }
    }

    @Test
    fun `Auto sunrise and sunset match Android Auto in June and December and ignore Android dark mode once place known`() {
        val ctx = RuntimeEnvironment.getApplication()
        val settings = Settings(ctx).apply {
            nightMode = Settings.NightMode.AUTO
            useFixedSunriseLocation = true
            fixedSunriseLatitude = 48.1351
            fixedSunriseLongitude = 11.5820
        }
        val clock = AtomicLong(0L)
        val systemDark = AtomicBoolean(false)
        val cpEvents = CopyOnWriteArrayList<Boolean>()
        val cpMgr = NightModeManager(
            context = ctx,
            settings = settings,
            onUpdate = { cpEvents.add(it) },
            suppressUnresolved = true,
            fallbackSystemWhenNoPlaceInAuto = true,
            clockMs = { clock.get() },
            systemDarkProvider = { systemDark.get() },
        )
        val aaCalc = NightMode(settings, hasGPSLocation = true, clockMs = { clock.get() })
        val tc = TwilightCalculator()

        // Test both June 21 and December 21 just before and after sunrise & sunset
        for (month in listOf(Calendar.JUNE, Calendar.DECEMBER)) {
            val noon = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
                set(2026, month, 21, 12, 0, 0)
                set(Calendar.MILLISECOND, 0)
            }.timeInMillis
            tc.calculateTwilight(noon, 48.1351, 11.5820)
            val sunrise = tc.mSunrise
            val sunset = tc.mSunset
            assertTrue("sunrise valid in month $month", sunrise > 0)
            assertTrue("sunset valid in month $month", sunset > 0)

            val checkpoints = listOf(
                sunrise - 60_000L, // 1 min before sunrise -> night
                sunrise + 60_000L, // 1 min after sunrise -> day
                sunset - 60_000L,  // 1 min before sunset -> day
                sunset + 60_000L,  // 1 min after sunset -> night
            )
            for (t in checkpoints) {
                clock.set(t)
                val aaAnswer = aaCalc.current
                // Flip Android dark mode BOTH ways: CarPlay Auto MUST ignore it when place is known!
                systemDark.set(!aaAnswer)
                val cpAnswer = cpMgr.resolveNowForConnect()
                assertEquals(
                    "CarPlay Auto must match Android Auto at month=$month t=$t regardless of systemDark",
                    aaAnswer,
                    cpAnswer,
                )
            }
        }
    }

    @Test
    fun `Auto without place follows Android dark mode then switches over when location arrives`() {
        val ctx = RuntimeEnvironment.getApplication()
        org.robolectric.Shadows.shadowOf(ctx).grantPermissions(
            "${ctx.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION"
        )
        val settings = Settings(ctx).apply {
            nightMode = Settings.NightMode.AUTO
            useFixedSunriseLocation = false
        }
        val prefs = ctx.getSharedPreferences(Settings.PREFS_NAME, android.content.Context.MODE_PRIVATE)
        prefs.edit().remove("last-loc-latitude").remove("last-loc-longitude").commit()
        assertFalse(settings.hasStoredLastKnownLocation)

        // Pick noon UTC in Munich (guaranteed DAY by sunrise/sunset) while systemDark == true
        val noonJuneUtc = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
            set(2026, Calendar.JUNE, 21, 12, 0, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
        val clock = AtomicLong(noonJuneUtc)
        val systemDark = AtomicBoolean(true)
        val emitted = CopyOnWriteArrayList<Boolean>()

        val cpMgr = NightModeManager(
            context = ctx,
            settings = settings,
            onUpdate = { emitted.add(it) },
            suppressUnresolved = true,
            fallbackSystemWhenNoPlaceInAuto = true,
            clockMs = { clock.get() },
            systemDarkProvider = { systemDark.get() },
        )
        cpMgr.start()
        try {
            // No place stored yet -> follows Android dark mode (true)
            assertEquals(true, cpMgr.resolveNowForConnect())
            assertEquals(listOf(true), emitted)

            // Flip Android dark mode to false -> follows live
            systemDark.set(false)
            cpMgr.update(debounce = false)
            assertEquals(listOf(true, false), emitted)

            // Flip back to true, then store real Munich location -> MUST switch to sunrise/sunset (DAY == false)!
            systemDark.set(true)
            cpMgr.update(debounce = false)
            assertEquals(true, cpMgr.resolveNowForConnect())

            settings.lastKnownLocation = Location("gps").apply {
                latitude = 48.1351
                longitude = 11.5820
            }
            assertTrue(settings.hasStoredLastKnownLocation)
            // O8: storing the first location must switch CarPlay Auto from Android dark mode to
            // sunrise/sunset AUTOMATICALLY (no manual resendCurrentState() required, safe against
            // BroadcastReceiver delivery order between AapBroadcastReceiver and NightModeManager!).
            assertEquals("once place is stored, Auto must switch to sunrise/sunset (day=false)", false, cpMgr.resolveNowForConnect())
            assertEquals("live emission must switch to sunrise/sunset as soon as first fix is stored", false, emitted.last())
        } finally {
            cpMgr.stop()
        }
    }

    @Test
    fun `every mode behaves per O8 and O9 unresolved modes emit nothing live and fall back at connect`() {
        val ctx = RuntimeEnvironment.getApplication()
        org.robolectric.Shadows.shadowOf(ctx).grantPermissions(
            "${ctx.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION"
        )
        val settings = Settings(ctx)
        val systemDark = AtomicBoolean(true)
        val clock = AtomicLong(
            Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
                set(2026, Calendar.JUNE, 21, 14, 0, 0)
                set(Calendar.MILLISECOND, 0)
            }.timeInMillis
        )
        val emitted = CopyOnWriteArrayList<Boolean>()
        val cpMgr = NightModeManager(
            context = ctx,
            settings = settings,
            onUpdate = { emitted.add(it) },
            suppressUnresolved = true,
            fallbackSystemWhenNoPlaceInAuto = true,
            clockMs = { clock.get() },
            systemDarkProvider = { systemDark.get() },
        )
        cpMgr.start()
        try {
            // 1. MANUAL_TIME: 20:00..06:00 -> at 14:00 local-adjusted, verify connect == live
            settings.nightMode = Settings.NightMode.MANUAL_TIME
            settings.nightModeManualStart = 20 * 60
            settings.nightModeManualEnd = 6 * 60
            emitted.clear()
            cpMgr.resendCurrentState()
            assertEquals(1, emitted.size)
            assertEquals("connect value must equal live value for MANUAL_TIME", emitted.last(), cpMgr.resolveNowForConnect())

            // 2. O9 CAR_SIGNAL when car_mode key is missing -> emits nothing live, connect falls back to last/systemDark
            android.provider.Settings.System.putString(ctx.contentResolver, "car_mode", null)
            emitted.clear()
            settings.nightMode = Settings.NightMode.CAR_SIGNAL
            cpMgr.resendCurrentState()
            assertTrue("missing car_mode key (O9) must emit nothing live", emitted.isEmpty())
            systemDark.set(true)
            assertEquals(true, cpMgr.resolveNowForConnect())

            // Once car_mode is present, emits live and matches connect
            android.provider.Settings.System.putInt(ctx.contentResolver, "car_mode", 1)
            cpMgr.update(debounce = false)
            assertEquals(listOf(true), emitted)
            assertEquals(true, cpMgr.resolveNowForConnect())

            // 3. O9 SYSTEM_SIGNAL when no theme profile exists -> emits nothing live
            emitted.clear()
            settings.nightMode = Settings.NightMode.SYSTEM_SIGNAL
            cpMgr.resendCurrentState()
            assertTrue("unresolved SYSTEM_SIGNAL (O9) must emit nothing live", emitted.isEmpty())

            // 4. O9 SCREEN_BRIGHTNESS when brightness keys are missing/unreadable -> emits nothing live
            android.provider.Settings.System.putString(ctx.contentResolver, android.provider.Settings.System.SCREEN_BRIGHTNESS, null)
            android.provider.Settings.System.putString(ctx.contentResolver, "screen_brightness_float", null)
            emitted.clear()
            settings.nightMode = Settings.NightMode.SCREEN_BRIGHTNESS
            cpMgr.resendCurrentState()
            assertTrue("unreadable SCREEN_BRIGHTNESS (O9) must emit nothing live", emitted.isEmpty())

            // 5. Connect optionsFor() uses the same NightModeManager source as live updates
            settings.nightMode = Settings.NightMode.SYSTEM
            systemDark.set(false)
            cpMgr.update(debounce = false)
            val opts = com.andrerinas.openheadunit.connection.carplaynative.CarPlayNativeWiring.optionsFor(
                ctx, settings, currentNightMode = { cpMgr.resolveNowForConnect() },
            )
            assertEquals(false, opts.nightMode)
            systemDark.set(true)
            cpMgr.update(debounce = false)
            val optsDark = com.andrerinas.openheadunit.connection.carplaynative.CarPlayNativeWiring.optionsFor(
                ctx, settings, currentNightMode = { cpMgr.resolveNowForConnect() },
            )
            assertEquals(true, optsDark.nightMode)
            assertEquals(emitted.last(), optsDark.nightMode)
        } finally {
            cpMgr.stop()
        }
    }

    @Test
    fun `System mode follows dark mode live and unresolved readings suppress initial false (O9)`() {
        val ctx = RuntimeEnvironment.getApplication()
        org.robolectric.Shadows.shadowOf(ctx).grantPermissions(
            "${ctx.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION"
        )
        val settings = Settings(ctx)
        val systemDark = AtomicBoolean(false)
        val emitted = CopyOnWriteArrayList<Boolean>()
        val cpMgr = NightModeManager(
            context = ctx,
            settings = settings,
            onUpdate = { emitted.add(it) },
            suppressUnresolved = true,
            fallbackSystemWhenNoPlaceInAuto = true,
            systemDarkProvider = { systemDark.get() },
        )
        // 1. System mode follows dark mode live
        settings.nightMode = Settings.NightMode.SYSTEM
        cpMgr.start()
        try {
            assertEquals(listOf(false), emitted)
            systemDark.set(true)
            cpMgr.update(debounce = false)
            assertEquals(listOf(false, true), emitted)
            assertEquals(true, cpMgr.resolveNowForConnect())

            // 2. DAY & NIGHT modes
            settings.nightMode = Settings.NightMode.DAY
            cpMgr.update(debounce = false)
            assertEquals(false, emitted.last())
            settings.nightMode = Settings.NightMode.NIGHT
            cpMgr.update(debounce = false)
            assertEquals(true, emitted.last())

            // 3. O9 unresolved LIGHT_SENSOR (no light sensor reading yet): MUST NOT emit bogus false!
            emitted.clear()
            settings.nightMode = Settings.NightMode.LIGHT_SENSOR
            cpMgr.resendCurrentState()
            assertTrue("unresolved light sensor must emit nothing live (no bogus false)", emitted.isEmpty())
            // Connect value falls back to systemDark (true)
            systemDark.set(true)
            assertEquals(true, cpMgr.resolveNowForConnect())
        } finally {
            cpMgr.stop()
        }
    }

    @Test
    fun `first real GPS fix close to built-in default coordinates is still persisted`() {
        val ctx = RuntimeEnvironment.getApplication()
        val settings = Settings(ctx)
        val prefs = ctx.getSharedPreferences(Settings.PREFS_NAME, android.content.Context.MODE_PRIVATE)
        prefs.edit().remove("last-loc-latitude").remove("last-loc-longitude").commit()

        assertFalse(settings.hasStoredLastKnownLocation)
        // Built-in default is (32.0864169, 34.7557871); a first real fix right next to it MUST be stored!
        assertTrue(
            "first real fix close to built-in default must pass store policy when nothing is stored yet",
            LastKnownLocationStorePolicy.shouldStore(
                hasStoredLocation = settings.hasStoredLastKnownLocation,
                storedLatitude = 32.0864169,
                storedLongitude = 34.7557871,
                latitude = 32.0865,
                longitude = 34.7558,
            ),
        )
        settings.lastKnownLocation = Location("gps").apply {
            latitude = 32.0865
            longitude = 34.7558
        }
        assertTrue(settings.hasStoredLastKnownLocation)
        // Once stored, tiny moves (< 0.01 deg) are still suppressed as before
        assertFalse(
            LastKnownLocationStorePolicy.shouldStore(
                hasStoredLocation = settings.hasStoredLastKnownLocation,
                storedLatitude = 32.0865,
                storedLongitude = 34.7558,
                latitude = 32.0866,
                longitude = 34.7559,
            ),
        )
    }

    @Test
    fun `EffectiveOfferConfig excludes nightMode so night changes never restart listener`() {
        val fieldNames = CarPlayWirelessManager.EffectiveOfferConfig::class.java.declaredFields.map { it.name }
        assertFalse(
            "nightMode must be removed from EffectiveOfferConfig so night changes never rebuild AirPlayServer",
            "nightMode" in fieldNames,
        )
    }

    @Test
    fun `night mode labels and help text name both Android Auto and CarPlay`() {
        val ctx = RuntimeEnvironment.getApplication()
        val both = ctx.getString(R.string.night_mode_both)
        assertTrue(both.contains("Android Auto") && both.contains("CarPlay"))
        val help = ctx.getString(R.string.night_mode_help)
        assertTrue("night_mode_help must mention CarPlay", help.contains("CarPlay", ignoreCase = true))
        assertTrue("night_mode_help must mention System", help.contains("System", ignoreCase = true))
        val onb = ctx.getString(R.string.onb_appearance_night_label)
        assertTrue("onb_appearance_night_label must mention CarPlay", onb.contains("CarPlay", ignoreCase = true))
    }
}
