// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.connection.carplaynative

import android.app.Application
import com.andrerinas.openheadunit.aap.protocol.Channel
import com.andrerinas.openheadunit.app.BootCompleteReceiver
import com.andrerinas.openheadunit.app.BootRaiseGate
import com.andrerinas.openheadunit.app.BootScreenPolicy
import com.andrerinas.openheadunit.app.BootWakeCorroborationPolicy
import com.andrerinas.openheadunit.connection.carplaybox.AudioDecoderBoxSink
import com.andrerinas.openheadunit.connection.carplaybox.BoxAudioFocus
import com.andrerinas.openheadunit.connection.carplaybox.BoxAudioSink
import com.andrerinas.openheadunit.connection.carplaybox.BoxVideoSink
import com.andrerinas.openheadunit.connection.carplaybox.CarPlayBoxAudioFormat
import com.andrerinas.openheadunit.connection.carplaynative.airplay.AirPlayServer
import com.andrerinas.openheadunit.connection.carplaynative.airplay.InfoPlist
import com.andrerinas.openheadunit.connection.carplaynative.wireless.CarPlayWirelessManager
import com.andrerinas.openheadunit.decoder.audio.AudioDecoder
import com.andrerinas.openheadunit.decoder.audio.AudioTrackWrapper
import com.andrerinas.openheadunit.utils.AppLog
import com.andrerinas.openheadunit.utils.Settings
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Deterministic regression tests for CarPlay audio sync, AirPlay control replacement, FPS policy,
 * boot deduplication, wake epochs, and OEM broadcast corroboration:
 * - Finding 05 (P1): Missing/null boot_count still permits first boot UI raise and deduplicates duplicates.
 * - Finding 11 (P1): Audio Sink ON->OFF immediately retires playback tracks & focus, and CarPlayWirelessManager
 *   detects audio/FPS config divergence to refresh retained listeners (idle immediately, live after session end).
 * - Finding 12 (P1): BootRaiseGate separates same-boot ACC wake epochs from boot duplicates, unifies
 *   manifest/dynamic debounce in both orderings, and only consumes token on successful launch.
 * - Finding 16 (P2): Superseded AirPlay control connection cannot call selectFormat after rekey rotates videoLease.
 * - Finding 18 (P2): CarPlayFpsPolicy matrix across sustainsRequested / sustains30 / 30fps / 60fps.
 * - Finding 20 (P2): BootWakeCorroborationPolicy accepts OS boot broadcasts and corroborated OEM wakes,
 *   while rejecting uncorroborated custom OEM broadcasts when service is already awake.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [29])
class AuditRemediationCarPlayAndBootTest {

    private val app: Application = RuntimeEnvironment.getApplication()
    private val previousLogger = AppLog.LOGGER

    @Before
    fun setUp() {
        AppLog.LOGGER = object : AppLog.Logger {
            override fun println(priority: Int, tag: String, msg: String) = Unit
        }
    }

    @After
    fun tearDown() {
        AppLog.LOGGER = previousLogger
    }

    // -------------------------------------------------------------------------
    // Finding 11 (P1): Audio Sink OFF/ON transitions, track & focus retirement, offer identity
    // -------------------------------------------------------------------------

    @Test
    fun `F11 AndroidBoxAudioSink ON to OFF retires active playback tracks and abandons audio focus`() {
        val settings = Settings(app)
        val origAudioSink = settings.enableAudioSink
        settings.enableAudioSink = true

        val focusRequests = AtomicInteger(0)
        val focusAbandons = AtomicInteger(0)
        val focus = object : BoxAudioFocus {
            override fun request(stream: Int, focusGain: Int) { focusRequests.incrementAndGet() }
            override fun abandon() { focusAbandons.incrementAndGet() }
        }
        val fakeTrack = mock(AudioTrackWrapper::class.java)
        val playbackSession = mock(AudioDecoder.PlaybackSession::class.java)
        val audioDecoder = mock(AudioDecoder::class.java)
        whenever(audioDecoder.openSession(any())).thenReturn(playbackSession)
        whenever(audioDecoder.getTrack(Channel.ID_AUD, playbackSession)).thenReturn(fakeTrack)
        whenever(audioDecoder.detachTracks(listOf(Channel.ID_AUD), playbackSession)).thenReturn(listOf(fakeTrack))

        val sink = AudioDecoderBoxSink(audioDecoder, settings, focus)
        try {
            sink.open()
            val leased = sink.lease()
            leased.configure(Channel.ID_AUD, CarPlayBoxAudioFormat.Format(48_000, 2, isAac = false))
            assertEquals("focus acquired when Audio Sink ON", 1, focusRequests.get())

            // Toggle Audio Sink OFF during live session -> retirePlaybackForAudioSinkDisabled MUST stop track & abandon focus!
            settings.enableAudioSink = false
            sink.retirePlaybackForAudioSinkDisabled()
            verify(fakeTrack).stopPlayback()
            assertEquals("audio focus must be abandoned immediately on OFF", 1, focusAbandons.get())

            // Subsequent writes/configures while OFF must not re-acquire focus.
            leased.configure(Channel.ID_AUD, CarPlayBoxAudioFormat.Format(48_000, 2, isAac = false))
            assertEquals("no focus re-acquired while Audio Sink OFF", 1, focusRequests.get())
        } finally {
            sink.close()
            settings.enableAudioSink = origAudioSink
        }
    }

    @Test
    fun `F11 CarPlayWirelessManager EffectiveOfferConfig tracks Audio Sink and FPS changes and retires audio on OFF`() {
        var disableAudio = false
        var fps = 60
        val retireCalls = AtomicInteger(0)
        val fakeAudio = object : BoxAudioSink {
            override fun open() = Unit
            override fun configure(channel: Int, format: CarPlayBoxAudioFormat.Format) = Unit
            override fun write(channel: Int, buf: ByteArray, off: Int, len: Int) = Unit
            override fun close() = Unit
            override fun retirePlaybackForAudioSinkDisabled() { retireCalls.incrementAndGet() }
        }
        val fakeVideo = object : BoxVideoSink {
            override fun decode(buf: ByteArray, off: Int, len: Int) = Unit
            override fun hookKeyframeRequests(request: (reason: String) -> Unit) = Unit
            override fun unhookKeyframeRequests() = Unit
            override fun stop(reason: String) = Unit
        }
        val mgr = CarPlayWirelessManager(
            context = app,
            video = fakeVideo,
            audio = fakeAudio,
            gate = object : BoxGate {
                override fun begin(what: String, aaSessionLive: Boolean) = true
                override fun end() = Unit
            },
            aaSessionLive = { false },
            displaySize = { 1920 to 720 },
            densityDpi = { 240 },
            onRaiseScreen = {},
            options = { CarPlayNativeOptions(disableAudioOutput = disableAudio, fps = fps) },
        )
        try {
            val offerOn60 = mgr.currentOfferConfig()
            disableAudio = true
            val offerOff60 = mgr.currentOfferConfig()
            assertNotEquals("Audio Sink toggle must change effective offer identity", offerOn60, offerOff60)

            fps = 30
            val offerOff30 = mgr.currentOfferConfig()
            assertNotEquals("FPS change must change effective offer identity", offerOff60, offerOff30)

            // Verify toggling OFF invokes audio retirement and schedules post-session refresh when live!
            CarPlayWirelessManager::class.java.getDeclaredField("activeOfferConfig").apply {
                isAccessible = true
                set(mgr, offerOn60)
            }
            CarPlayWirelessManager::class.java.getDeclaredField("isLive").apply {
                isAccessible = true
                setBoolean(mgr, true)
            }
            mgr.onAudioOrDisplaySettingsChanged()
            assertEquals("toggling Audio Sink OFF must retire active playback/focus immediately", 1, retireCalls.get())
            val pendingRefresh = CarPlayWirelessManager::class.java
                .getDeclaredField("restartListenerAfterSessionEnd")
                .apply { isAccessible = true }
                .getBoolean(mgr)
            assertTrue("live session must defer listener refresh until session end", pendingRefresh)
        } finally {
            mgr.shutDown()
        }
    }

    // -------------------------------------------------------------------------
    // Finding 16 (P2): AirPlay superseded control connection cannot call selectFormat
    // -------------------------------------------------------------------------

    @Test
    fun `F16 superseded AirPlay control connection videoLease ignores selectFormat after rekey`() {
        val selectedFormats = CopyOnWriteArrayList<Triple<Int, Int, Int>>()
        val decodedFrames = AtomicInteger(0)
        val fakeVideo = object : BoxVideoSink {
            override fun decode(buf: ByteArray, off: Int, len: Int) { decodedFrames.incrementAndGet() }
            override fun selectFormat(width: Int, height: Int, fps: Int) {
                selectedFormats += Triple(width, height, fps)
            }
            override fun hookKeyframeRequests(request: (reason: String) -> Unit) = Unit
            override fun unhookKeyframeRequests() = Unit
            override fun stop(reason: String) = Unit
        }

        val info = CarPlayNativeInfo.config(
            product = CarPlayNativeProduct("OpenHU", "OpenHU1,1", "OpenHU", "4.2.1", "1.0"),
            deviceId = "02:11:22:33:44:55",
            displayWidth = 1920,
            displayHeight = 720,
            densityDpi = 240,
            wireless = true,
        )
        val storage = com.andrerinas.openheadunit.connection.carplaynative.airplay.AirPlayStorage(
            java.io.File(app.cacheDir, "f16_airplay_storage"),
        )
        val server = AirPlayServer(
            bindAddress = java.net.InetAddress.getLoopbackAddress(),
            info = info,
            identity = storage.identity(),
            pairings = storage.pairings(),
            signer = object : CarPlaySigner {
                override fun protocolMajor(): Int = 3
                override fun certificate(): ByteArray = ByteArray(16)
                override fun sign(challenge: ByteArray): ByteArray = ByteArray(64)
            },
            video = fakeVideo,
            audio = object : BoxAudioSink {
                override fun open() = Unit
                override fun configure(channel: Int, format: CarPlayBoxAudioFormat.Format) = Unit
                override fun write(channel: Int, buf: ByteArray, off: Int, len: Int) = Unit
                override fun close() = Unit
            },
            listener = object : AirPlayServer.Listener {
                override fun onControlConnection(peer: String) = Unit
                override fun onVideoSize(width: Int, height: Int) = Unit
                override fun onStreaming() = Unit
                override fun onEnded(reason: String) = Unit
                override fun onEndedBeforeSetup(reason: String) = Unit
            },
            elapsed = { 10_000L },
        )

        // Instantiate two inner Connection objects and attach leases sequentially (emulating authenticated rekey).
        val connClass = AirPlayServer::class.java.declaredClasses.first { it.simpleName == "Connection" }
        val ctor = connClass.declaredConstructors.single().apply { isAccessible = true }
        val tcpClass = Class.forName("com.andrerinas.openheadunit.connection.carplaynative.net.AirPlayTcpStream")
        val mockTcp = mock(tcpClass)
        val loopback = java.net.InetAddress.getLoopbackAddress()

        val conn1 = ctor.newInstance(server, mockTcp, loopback, 1, "127.0.0.1", true)
        val conn2 = ctor.newInstance(server, mockTcp, loopback, 2, "127.0.0.1", true)
        val attach = connClass.getDeclaredMethod("attachMediaLeases").apply { isAccessible = true }
        val videoLeaseField = connClass.getDeclaredField("videoLease").apply { isAccessible = true }

        attach.invoke(conn1)
        val lease1 = videoLeaseField.get(conn1) as BoxVideoSink
        // Rekey: conn2 rotates activeVideoLeaseGen!
        attach.invoke(conn2)
        val lease2 = videoLeaseField.get(conn2) as BoxVideoSink

        // Old superseded conn1 resumes and tries selectFormat + decode -> MUST BE IGNORED!
        lease1.selectFormat(1280, 720, 60)
        lease1.decode(byteArrayOf(0, 0, 0, 1), 0, 4)
        assertTrue("superseded connection must NOT mutate VideoDecoder format", selectedFormats.isEmpty())
        assertEquals("superseded connection must NOT decode frames", 0, decodedFrames.get())

        // Winning conn2 calls selectFormat + decode -> MUST SUCCEED!
        lease2.selectFormat(1920, 720, 30)
        lease2.decode(byteArrayOf(0, 0, 0, 1), 0, 4)
        assertEquals(listOf(Triple(1920, 720, 30)), selectedFormats)
        assertEquals(1, decodedFrames.get())
    }

    // -------------------------------------------------------------------------
    // Finding 18 (P2): CarPlayFpsPolicy capability matrix
    // -------------------------------------------------------------------------

    @Test
    fun `F18 CarPlayFpsPolicy matrix across sustainsRequested and sustains30 combinations`() {
        // Requested 60, decoder fails 60, sustains 30 true -> verified 30fps cap; null or false -> conservative best-effort 30fps
        assertEquals(
            CarPlayFpsPolicy.Decision(30, CarPlayFpsPolicy.Reason.CAPPED_SUSTAINS_30),
            CarPlayFpsPolicy.decide(60, sustainsRequestedFps = false, sustainsCapFps = true),
        )
        assertEquals(
            CarPlayFpsPolicy.Decision(30, CarPlayFpsPolicy.Reason.CAPPED_BEST_EFFORT_UNPROVEN_30),
            CarPlayFpsPolicy.decide(60, sustainsRequestedFps = false, sustainsCapFps = null),
        )
        assertEquals(
            CarPlayFpsPolicy.Decision(30, CarPlayFpsPolicy.Reason.CAPPED_BEST_EFFORT_UNPROVEN_30),
            CarPlayFpsPolicy.decide(60, sustainsRequestedFps = false, sustainsCapFps = false),
        )
        assertEquals(30, CarPlayFpsPolicy.effectiveFps(60, sustainsRequestedFps = false, sustainsCapFps = true))
        assertEquals(30, CarPlayFpsPolicy.effectiveFps(60, sustainsRequestedFps = false, sustainsCapFps = null))
        assertEquals(30, CarPlayFpsPolicy.effectiveFps(60, sustainsRequestedFps = false, sustainsCapFps = false))
        // Requested 60, decoder sustains 60 or unknown -> preserve requested 60
        assertEquals(60, CarPlayFpsPolicy.effectiveFps(60, sustainsRequestedFps = true, sustainsCapFps = true))
        assertEquals(60, CarPlayFpsPolicy.effectiveFps(60, sustainsRequestedFps = null, sustainsCapFps = null))
        // Requested 30 -> stays 30 regardless
        assertEquals(30, CarPlayFpsPolicy.effectiveFps(30, sustainsRequestedFps = false, sustainsCapFps = false))
        // InfoPlist reflects disableAudioOutput accurately
        val offInfo = CarPlayNativeInfo.config(
            CarPlayNativeProduct("OpenHU", "OpenHU1,1", "OpenHU", "4.2.1", "1.0"),
            "02:11:22:33:44:55", 1920, 720, 240,
            options = CarPlayNativeOptions(disableAudioOutput = true, fps = 60),
            wireless = true, overKswModule = true,
            sustainsRequestedFps = false, sustains30Fps = true,
        )
        assertEquals(30L, offInfo.main.fps)
        assertTrue(offInfo.disableAudioOutput)
        assertFalse("kswMainMedia must be false when audio sink is OFF", offInfo.kswMainMedia)
    }

    // -------------------------------------------------------------------------
    // Findings 05, 12, 20: Null boot count, wake epochs, failed launch retry, OEM corroboration
    // -------------------------------------------------------------------------

    @Test
    fun `F05 F12 BootRaiseGate handles null boot count, failed launch retry, and same-boot ACC wake epochs`() {
        // Case 1 (Finding 05): Missing / API <24 bootNumber == null MUST NOT suppress first boot raise!
        val gateNull = BootRaiseGate()
        assertFalse("first boot raise with null boot number must NOT be treated as duplicate", gateNull.isDuplicateBootRaise(null))
        assertTrue(BootScreenPolicy.opensScreen(startOnBoot = true, waitInBackground = false, sessionActive = false, alreadyRaisedThisBoot = gateNull.isDuplicateBootRaise(null)))
        // Simulate failed launch attempt -> token NOT committed -> retry still allowed!
        assertFalse("failed launch must NOT burn boot token", gateNull.isDuplicateBootRaise(null))
        // Successful launch commits token -> duplicate same-boot delivery suppressed!
        gateNull.recordBootRaiseSucceeded(null)
        assertTrue("second boot delivery after success with null boot count must be deduplicated", gateNull.isDuplicateBootRaise(null))

        // Case 2: Known boot counts 10 -> 10 (dedup) -> 11 (allowed)
        val gateKnown = BootRaiseGate()
        assertFalse(gateKnown.isDuplicateBootRaise(10))
        gateKnown.recordBootRaiseSucceeded(10)
        assertTrue(gateKnown.isDuplicateBootRaise(10))
        assertFalse("new boot count 11 must allow raise", gateKnown.isDuplicateBootRaise(11))

        // Case 3 (Finding 12): Same-boot ACC wakes across two epochs & receiver-order debounce!
        gateKnown.noteBootDeliveryAt(1_000L)
        // Dynamic broadcast arriving 2s after boot delivery -> debounced within 10s!
        assertNull("duplicate wake within 10s of boot delivery must debounce", gateKnown.beginWakeDelivery(3_000L))
        // Genuine ACC wake #1 60s later in the SAME boot (boot_count still 10!) -> allowed!
        val epoch1 = gateKnown.beginWakeDelivery(60_000L)
        assertNotNull("first physical ACC wake in same boot must allocate new wake epoch", epoch1)
        assertTrue(gateKnown.shouldRaiseForWake(epoch1!!))
        // Second receiver firing 1s later for the same wake #1 -> debounced regardless of order!
        assertNull("back-to-back manifest+dynamic delivery for same wake must debounce", gateKnown.beginWakeDelivery(61_000L))
        gateKnown.recordWakeRaiseSucceeded(epoch1)
        assertFalse(gateKnown.shouldRaiseForWake(epoch1))
        // Genuine ACC wake #2 2 minutes later in the SAME boot -> allowed!
        val epoch2 = gateKnown.beginWakeDelivery(180_000L)
        assertNotNull("second distinct physical wake must allocate epoch 2", epoch2)
        assertTrue(gateKnown.shouldRaiseForWake(epoch2!!))
    }

    @Test
    fun `F20 BootWakeCorroborationPolicy accepts system boot and corroborated OEM wakes while rejecting spoofed awake OEM broadcasts`() {
        // Protected system boot broadcasts always accepted.
        assertTrue(
            BootWakeCorroborationPolicy.shouldAccept(
                action = android.content.Intent.ACTION_BOOT_COMPLETED,
                serviceRunning = true,
                accPowerIsOff = false,
                recentSleepOrWake = false,
                uptimeMs = 500_000L,
            )
        )
        // Custom OEM wake accepted on cold start (service not running).
        assertTrue(
            BootWakeCorroborationPolicy.shouldAccept(
                action = "com.fyt.boot.ACCON",
                serviceRunning = false,
                accPowerIsOff = false,
                recentSleepOrWake = false,
                uptimeMs = 500_000L,
            )
        )
        // Custom OEM wake accepted when ACC_OFF or recent sleep transition corroborates it.
        assertTrue(
            BootWakeCorroborationPolicy.shouldAccept(
                action = "xy.android.acc.on",
                serviceRunning = true,
                accPowerIsOff = true,
                recentSleepOrWake = false,
                uptimeMs = 500_000L,
            )
        )
        assertTrue(
            BootWakeCorroborationPolicy.shouldAccept(
                action = "android.intent.action.QUICKBOOT_POWERON",
                serviceRunning = true,
                accPowerIsOff = false,
                recentSleepOrWake = true,
                uptimeMs = 500_000L,
            )
        )
        // Uncorroborated custom OEM wake while service is continuously awake (uptime > 120s, no ACC_OFF, no sleep) -> REJECTED!
        assertFalse(
            "uncorroborated custom OEM wake broadcast while awake must be rejected",
            BootWakeCorroborationPolicy.shouldAccept(
                action = "com.fyt.boot.ACCON",
                serviceRunning = true,
                accPowerIsOff = false,
                recentSleepOrWake = false,
                uptimeMs = 500_000L,
            )
        )
    }
}
