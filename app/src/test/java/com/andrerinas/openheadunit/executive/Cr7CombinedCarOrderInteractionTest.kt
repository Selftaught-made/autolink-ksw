// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.executive

import android.app.Application
import android.content.Context
import android.os.Build
import android.os.Looper
import android.provider.Settings as AndroidSettings
import com.andrerinas.openheadunit.connection.carplaynative.ksw.KswBluetoothLine
import com.andrerinas.openheadunit.connection.carplaynative.ksw.KswCallBack
import com.andrerinas.openheadunit.connection.carplaynative.ksw.KswCallCover
import com.andrerinas.openheadunit.connection.carplaynative.ksw.KswCallRetirementToken
import com.andrerinas.openheadunit.connection.carplaynative.ksw.KswSession
import com.andrerinas.openheadunit.connection.carplaynative.ksw.KswSettingsCallCache
import com.andrerinas.openheadunit.connection.carplaynative.ksw.KswStatus
import com.andrerinas.openheadunit.connection.wifi.P2pGroupClaims
import com.andrerinas.openheadunit.connection.wifi.modes.nativeaa.IdentityProvenance
import com.andrerinas.openheadunit.utils.Settings
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Combined Round 7 car-order interaction suite: exercises Stop, 2-minute silent wait, 60 s
 * CarPlay network keep, ignition off (<8 s, 8-60 s, >=60 s, deep sleep, O9 ACC_OFF-only),
 * phone calls (active & unknown), unplanned drops, cross-protocol CarPlay+AA claims, and
 * returning to live CarPlay — using real classes and a single controlled clock (zero timed waits).
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [Build.VERSION_CODES.Q])
class Cr7CombinedCarOrderInteractionTest {

    private lateinit var app: Application
    private val now = AtomicLong(10_000L)
    private val boot = AtomicInteger(100)
    private val callState = AtomicReference<Boolean?>(false)
    private val uartWrites = CopyOnWriteArrayList<String>()

    private lateinit var origWriter: (String, ByteArray) -> Boolean
    private lateinit var origStarting: () -> Boolean
    private lateinit var origClock: () -> Long
    private lateinit var origSleep: (Long) -> Unit

    private val driverCp = DriverProfile(
        id = "drv-cp",
        driverName = "Alex",
        deviceLabel = "iPhone",
        protocol = ProjectionProtocol.CARPLAY,
        bluetoothAddress = "02:AA:00:00:00:01",
        carPlayPairingId = "cp-alex",
        enrollmentState = EnrollmentState.ENROLLED,
        sortOrder = 0,
    )

    private val driverAa = DriverProfile(
        id = "drv-aa",
        driverName = "Sam",
        deviceLabel = "Pixel",
        protocol = ProjectionProtocol.ANDROID_AUTO,
        bluetoothAddress = "02:BB:00:00:00:02",
        wppDeviceId = "aa-sam",
        enrollmentState = EnrollmentState.ENROLLED,
        sortOrder = 1,
    )

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication()
        now.set(10_000L)
        boot.set(100)
        callState.set(false)
        uartWrites.clear()
        origWriter = KswBluetoothLine.writer
        origStarting = KswBluetoothLine.startingCheck
        origClock = KswBluetoothLine.clockMs
        origSleep = KswBluetoothLine.sleepMs
        KswBluetoothLine.resetForTest()
        KswBluetoothLine.startingCheck = { false }
        KswBluetoothLine.clockMs = { now.get() }
        KswBluetoothLine.sleepMs = {}
        KswBluetoothLine.writer = { _, b -> uartWrites += String(b).trim(); true }
        KswStatus.resetCallStatusForTest()
        KswSettingsCallCache.resetForTest()
        setUnitCallState(false)
        P2pGroupClaims.resetForTest()
        P2pGroupClaims.clockMs = { now.get() }
        app.getSharedPreferences("ksw_ignition_state", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @After
    fun tearDown() {
        KswBluetoothLine.writer = origWriter
        KswBluetoothLine.startingCheck = origStarting
        KswBluetoothLine.clockMs = origClock
        KswBluetoothLine.sleepMs = origSleep
        KswBluetoothLine.resetForTest()
        KswStatus.resetCallStatusForTest()
        KswSettingsCallCache.resetForTest()
        P2pGroupClaims.resetForTest()
    }

    private fun setUnitCallState(active: Boolean?) {
        callState.set(active)
        KswStatus.resetCallStatusForTest()
        KswSettingsCallCache.resetForTest()
        val cr = app.contentResolver
        when (active) {
            false -> AndroidSettings.System.putInt(cr, KswCallCover.CALLING, 0)
            true -> AndroidSettings.System.putInt(cr, KswCallCover.CALLING, 1)
            null -> AndroidSettings.System.putString(cr, KswCallCover.CALLING, null)
        }
    }

    private fun advance(ms: Long) {
        now.addAndGet(ms)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
    }

    /** Simulates deep sleep where elapsedRealtime advances while Handler/uptimeMillis pauses. */
    private fun sleepAdvance(ms: Long) {
        now.addAndGet(ms)
    }

    private data class Harness(
        val controller: ExecutiveLauncherController,
        val callBack: KswCallBack,
        val started: MutableList<Pair<String, Long>>,
        val raised: MutableList<ProjectionProtocol>,
        val retiredCalls: MutableList<Long>,
        val networkRemovals: AtomicInteger,
    )

    private fun buildHarness(
        mode: ConnectionMode = ConnectionMode.LAST_CONNECTED,
        preferredId: String? = null,
    ): Harness {
        val settings = Settings(app).apply {
            executiveLauncherEnabled = true
            carPlayKeepGroupSeconds = 60
        }
        val rawMap = HashMap<String, String>()
        val store = ExecutiveProfileStore(
            readRaw = { rawMap[it] },
            writeRawDurable = { k, v -> rawMap[k] = v; true },
            photoDirProvider = { app.cacheDir },
        )
        store.save(
            ExecutiveConfig(
                mode = mode,
                preferredProfileId = preferredId,
                profiles = listOf(driverCp, driverAa),
            )
        )
        val started = mutableListOf<Pair<String, Long>>()
        val raised = mutableListOf<ProjectionProtocol>()
        val retiredCalls = mutableListOf<Long>()
        val networkRemovals = AtomicInteger(0)
        val callTokens = HashMap<Long, KswCallRetirementToken>()

        val cb = KswCallBack(
            app,
            object : KswCallBack.Host {
                override fun busy() = false
                override fun live(): KswSession? = null
                override fun stopped() = true
                override fun stoppedByUser() = true
                override fun arriving() = false
                override fun mayStartAndroidAuto() = false
                override fun onOtherPhone() = false
                override fun androidAutoUp() = true
                override fun onAndroidAutoDown() = false
            },
        )

        val controller = ExecutiveLauncherController(
            context = app,
            settings = settings,
            store = store,
            clockMs = { now.get() },
            wallClockMs = { now.get() },
            bootCountProvider = { boot.get() },
            activeCallProvider = { callState.get() },
        )
        controller.onIgnitionOffNetworkTeardown = {
            if (P2pGroupClaims.requestRemoval(
                    P2pGroupClaims.Owner.CARPLAY,
                    P2pGroupClaims.RemovalOverride.IGNITION_OFF,
                ) == P2pGroupClaims.RemovalDecision.ALLOWED
            ) {
                networkRemovals.incrementAndGet()
            }
        }
        controller.attachBridge(object : ExecutiveLauncherController.TransportBridge {
            override fun startAndroidAutoForProfile(profile: DriverProfile, attemptId: Long) {
                started += profile.id to attemptId
                val addr = profile.bluetoothAddress ?: return
                val tok = KswCallRetirementToken(attemptId)
                callTokens[attemptId] = tok
                cb.callAddressWithResult(addr, iphone = false, retirement = tok, automatic = false)
                cb.lookForTest(now.get())
            }

            override fun startCarPlayForProfile(profile: DriverProfile, attemptId: Long) {
                started += profile.id to attemptId
                val addr = profile.bluetoothAddress ?: return
                val tok = KswCallRetirementToken(attemptId)
                callTokens[attemptId] = tok
                cb.callAddressWithResult(addr, iphone = true, retirement = tok, automatic = false)
                cb.lookForTest(now.get())
            }

            override fun disconnectAndroidAuto(operationId: Long, reason: DisconnectReason) {
                P2pGroupClaims.release(P2pGroupClaims.Owner.ANDROID_AUTO)
                if (reason == DisconnectReason.USER_DISCONNECT &&
                    P2pGroupClaims.requestRemoval(P2pGroupClaims.Owner.ANDROID_AUTO) == P2pGroupClaims.RemovalDecision.ALLOWED
                ) {
                    networkRemovals.incrementAndGet()
                }
                controller.onTeardownCompleted(operationId)
            }

            override fun disconnectCarPlay(operationId: Long, reason: DisconnectReason) {
                if (reason == DisconnectReason.USER_DISCONNECT) {
                    P2pGroupClaims.acquire(P2pGroupClaims.Owner.CARPLAY, P2pGroupClaims.ClaimKind.KEEP, 60_000L)
                    P2pGroupClaims.recordOwedRemoval(P2pGroupClaims.Owner.CARPLAY, action = { networkRemovals.incrementAndGet() })
                } else {
                    P2pGroupClaims.release(P2pGroupClaims.Owner.CARPLAY)
                }
                controller.onTeardownCompleted(operationId)
            }

            override fun retireAttemptCall(attemptId: Long, protocol: ProjectionProtocol, targetAddress: String?) {
                retiredCalls += attemptId
                callTokens.remove(attemptId)?.let { cb.retireCall(it) }
            }

            override fun cancelPendingBringUp(operationId: Long, protocol: ProjectionProtocol) {
                val owner = if (protocol == ProjectionProtocol.CARPLAY) P2pGroupClaims.Owner.CARPLAY else P2pGroupClaims.Owner.ANDROID_AUTO
                P2pGroupClaims.release(owner)
                controller.onTeardownCompleted(operationId)
            }

            override fun releasePendingReservation(operationId: Long, transportToken: String, protocol: ProjectionProtocol) {
                controller.onTeardownCompleted(operationId)
            }

            override fun raiseLiveProjection(protocol: ProjectionProtocol) {
                raised += protocol
            }
        })
        return Harness(controller, cb, started, raised, retiredCalls, networkRemovals)
    }

    private fun connectProfile(h: Harness, profile: DriverProfile, tokTag: String): Long {
        h.controller.onUserTapProfile(profile.id)
        shadowOf(Looper.getMainLooper()).idle()
        val res = h.controller.tryReserveAdmission(
            transportToken = tokTag,
            protocol = profile.protocol,
            verifiedAddress = profile.bluetoothAddress,
            provenance = IdentityProvenance.VERIFIED_PRIOR_BINDING,
            wppDeviceId = profile.wppDeviceId,
            carPlayPairingId = profile.carPlayPairingId,
        )
        assertNotNull("expected reservation for ${profile.id}", res.reservation)
        val owner = if (profile.protocol == ProjectionProtocol.CARPLAY) P2pGroupClaims.Owner.CARPLAY else P2pGroupClaims.Owner.ANDROID_AUTO
        P2pGroupClaims.acquire(owner, P2pGroupClaims.ClaimKind.LIVE)
        val committed = h.controller.commitReservation(
            reservationId = res.reservation!!.reservationId,
            verifiedAddress = profile.bluetoothAddress,
            provenance = IdentityProvenance.VERIFIED_PRIOR_BINDING,
            wppDeviceId = profile.wppDeviceId,
            carPlayPairingId = profile.carPlayPairingId,
        )
        assertNotNull(committed)
        return committed!!
    }

    @Test
    fun `1_Stop plus 60s keep plus same-tile tap plus non-extending 2nd Stop plus owed removal at 60s`() {
        val h = buildHarness()
        try {
            connectProfile(h, driverCp, "cp-1")
            h.controller.onUserDisconnect()
            shadowOf(Looper.getMainLooper()).idle()

            // 15 s into keep: AA removal refused, same-tile tap reuses surviving group
            advance(15_000L)
            assertEquals(
                P2pGroupClaims.RemovalDecision.REFUSED,
                P2pGroupClaims.requestRemoval(P2pGroupClaims.Owner.ANDROID_AUTO),
            )
            connectProfile(h, driverCp, "cp-2")

            // Non-extending KEEP test: acquire KEEP at t0, re-acquire at t0+20s -> expires at t0+60s ONCE!
            P2pGroupClaims.resetForTest()
            P2pGroupClaims.clockMs = { now.get() }
            val owedRuns = AtomicInteger(0)
            P2pGroupClaims.acquire(P2pGroupClaims.Owner.CARPLAY, P2pGroupClaims.ClaimKind.KEEP, 60_000L)
            P2pGroupClaims.recordOwedRemoval(P2pGroupClaims.Owner.CARPLAY, action = { owedRuns.incrementAndGet() })
            advance(20_000L)
            P2pGroupClaims.acquire(P2pGroupClaims.Owner.CARPLAY, P2pGroupClaims.ClaimKind.KEEP, 60_000L) // non-extending!

            advance(39_000L) // 59 s total
            P2pGroupClaims.checkExpired()
            assertEquals("must stay alive at 59 s", 0, owedRuns.get())

            advance(1_500L) // 60.5 s total (NOT 80 s!)
            P2pGroupClaims.checkExpired()
            assertEquals("non-extending keep expires at original 60 s", 1, owedRuns.get())
            P2pGroupClaims.checkExpired()
            assertEquals("owed removal fires at most once", 1, owedRuns.get())
        } finally {
            h.callBack.stop()
        }
    }

    @Test
    fun `2_3_4_Stop plus 60s keep with ignition blink, 8-60s short stop, and 60s+ car start`() {
        // #2: Ignition blink (4.3 s) during 60 s keep -> blink ignored, keep & Stop hold intact, 0 AT#CC
        run {
            val h = buildHarness(ConnectionMode.PREFERRED, preferredId = driverCp.id)
            try {
                connectProfile(h, driverCp, "cp-blink")
                h.controller.onUserDisconnect()
                shadowOf(Looper.getMainLooper()).idle()
                uartWrites.clear()
                h.started.clear()

                h.controller.onKswAccOff()
                advance(4_300L)
                h.controller.onKswAccOn()
                shadowOf(Looper.getMainLooper()).idle()
                assertEquals(0, h.networkRemovals.get())
                assertTrue(h.controller.snapshot.value.manualHold)
                assertTrue(uartWrites.isEmpty())
                assertTrue(h.started.isEmpty())
            } finally {
                h.callBack.stop()
            }
        }

        // #3: Ignition off 20 s during Stop+60s keep -> removed at 8 s, Stop stays a Stop on ACC_ON, ready label shown
        run {
            app.getSharedPreferences("ksw_ignition_state", Context.MODE_PRIVATE).edit().clear().commit()
            P2pGroupClaims.resetForTest()
            P2pGroupClaims.clockMs = { now.get() }
            val h = buildHarness(ConnectionMode.PREFERRED, preferredId = driverCp.id)
            try {
                connectProfile(h, driverCp, "cp-short")
                h.controller.onUserDisconnect()
                shadowOf(Looper.getMainLooper()).idle()
                uartWrites.clear()
                h.started.clear()

                h.controller.onKswAccOff()
                advance(8_100L)
                assertEquals("IGNITION_OFF must override 60 s keep at 8 s", 1, h.networkRemovals.get())
                advance(11_900L) // total 20 s
                h.controller.onKswAccOn()
                shadowOf(Looper.getMainLooper()).idle()
                assertTrue("Stop must stay a Stop after 8-60 s short stop", h.controller.snapshot.value.manualHold)
                assertTrue(h.started.isEmpty())
                assertTrue(uartWrites.isEmpty())

                h.controller.policy.onBluetoothReadyChanged(androidAddress = null, iphoneAddress = driverCp.bluetoothAddress)
                val tile = h.controller.policy.snapshot().tiles.first { it.profile.id == driverCp.id }
                assertEquals("Alex's phone is ready - Tap to connect", tile.statusLabel)
            } finally {
                h.callBack.stop()
            }
        }

        // #4: Ignition off 65 s during Stop+60s keep -> car start clears Stop hold & starts preferred driver
        run {
            app.getSharedPreferences("ksw_ignition_state", Context.MODE_PRIVATE).edit().clear().commit()
            P2pGroupClaims.resetForTest()
            P2pGroupClaims.clockMs = { now.get() }
            val h = buildHarness(ConnectionMode.PREFERRED, preferredId = driverCp.id)
            try {
                connectProfile(h, driverCp, "cp-long")
                h.controller.onUserDisconnect()
                shadowOf(Looper.getMainLooper()).idle()
                h.started.clear()

                h.controller.onKswAccOff()
                advance(8_100L)
                assertEquals(1, h.networkRemovals.get())
                advance(57_000L) // total 65.1 s
                h.controller.onKswAccOn()
                shadowOf(Looper.getMainLooper()).idle()
                assertFalse("65 s car start must clear Stop hold", h.controller.snapshot.value.manualHold)
                assertEquals(listOf(driverCp.id), h.started.map { it.first })
            } finally {
                h.callBack.stop()
            }
        }
    }

    @Test
    fun `5_6_Stop plus 60s keep during phone call AND cross-protocol AA connect plus immediate AA Stop`() {
        // #5: Active phone call during keep -> keep expires with 0 UART writes; non-connected tap blocked
        val h = buildHarness(ConnectionMode.MANUAL)
        try {
            connectProfile(h, driverCp, "cp-call")
            h.controller.onUserDisconnect()
            shadowOf(Looper.getMainLooper()).idle()
            uartWrites.clear()
            setUnitCallState(true)

            h.controller.onUserTapProfile(driverAa.id)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(FooterTone.ERROR, h.controller.snapshot.value.footerTone)
            advance(60_500L)
            P2pGroupClaims.checkExpired()
            assertEquals("keep expires cleanly during phone call", 1, h.networkRemovals.get())
            assertTrue("0 UART writes during active call", uartWrites.isEmpty())

            // #6: CarPlay Stop (60 s keep) -> AA connects at 15 s -> keep expires while AA LIVE -> AA Stop removes immediately (O1)
            setUnitCallState(false)
            P2pGroupClaims.resetForTest()
            P2pGroupClaims.clockMs = { now.get() }
            val cpKeepRemoved = AtomicInteger(0)
            P2pGroupClaims.acquire(P2pGroupClaims.Owner.CARPLAY, P2pGroupClaims.ClaimKind.KEEP, 60_000L)
            P2pGroupClaims.recordOwedRemoval(P2pGroupClaims.Owner.CARPLAY, action = { cpKeepRemoved.incrementAndGet() })
            advance(15_000L)
            connectProfile(h, driverAa, "aa-live")
            // Keep expires at 60 s while AA is LIVE -> MUST be refused!
            advance(46_000L)
            P2pGroupClaims.checkExpired()
            assertEquals("live AA must block CarPlay's 60 s owed removal", 0, cpKeepRemoved.get())
            // AA Stop -> removes immediately (0 s keep for AA, O1), running the owed CarPlay removal once!
            h.networkRemovals.set(0)
            h.controller.onUserDisconnect()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("AA Stop releases AA LIVE and drains CarPlay's owed removal exactly once", 1, cpKeepRemoved.get())
            assertEquals("AA Stop removes AA network immediately (0 s keep, O1)", 1, h.networkRemovals.get())
        } finally {
            h.callBack.stop()
        }
    }

    @Test
    fun `7_8_9_10_11_12_Manual 60s timeout plus 2-min silent wait permutations`() {
        // #7: Timeout -> 2-min wait -> exact phone admitted at 90 s (all 5 modes), opaque AA refused
        for (mode in ConnectionMode.entries) {
            P2pGroupClaims.resetForTest()
            P2pGroupClaims.clockMs = { now.get() }
            val h = buildHarness(mode = mode, preferredId = driverAa.id)
            try {
                h.controller.onUserTapProfile(driverCp.id)
                shadowOf(Looper.getMainLooper()).idle()
                advance(60_100L)
                assertTrue("$mode: must enter silent wait", h.controller.snapshot.value.activeAttempt?.silentWait == true)
                assertEquals("call token retired at 60 s", 1, h.retiredCalls.size)
                assertFalse(
                    "opaque AA guess blocked during wait",
                    h.controller.allowsOpaqueZjArrival(observedModuleMac = null, hasSharedControlLine = true),
                )

                // Wrong phone refused at 90 s (30 s into wait)
                advance(30_000L)
                val wrong = h.controller.tryReserveAdmission(
                    "wrong-1", ProjectionProtocol.ANDROID_AUTO, driverAa.bluetoothAddress,
                    IdentityProvenance.VERIFIED_PRIOR_BINDING, wppDeviceId = driverAa.wppDeviceId,
                )
                assertNull("wrong phone refused during silent wait", wrong.reservation)

                // Exact tapped phone accepted at 90 s in ALL 5 modes
                val ok = h.controller.tryReserveAdmission(
                    "cp-90s", ProjectionProtocol.CARPLAY, driverCp.bluetoothAddress,
                    IdentityProvenance.VERIFIED_PRIOR_BINDING, carPlayPairingId = driverCp.carPlayPairingId,
                )
                assertNotNull("$mode: tapped phone accepted at 90 s", ok.reservation)
            } finally {
                h.callBack.stop()
            }
        }

        // #8 & #9: Ignition blink (4.3 s) survives wait; Stop ends wait & blocks late arrival
        run {
            val h = buildHarness(ConnectionMode.MANUAL)
            try {
                h.controller.onUserTapProfile(driverCp.id)
                shadowOf(Looper.getMainLooper()).idle()
                advance(60_100L)
                h.controller.onKswAccOff()
                advance(4_300L)
                h.controller.onKswAccOn()
                shadowOf(Looper.getMainLooper()).idle()
                assertTrue("wait must survive 4.3 s ignition blink", h.controller.snapshot.value.activeAttempt?.silentWait == true)

                uartWrites.clear()
                h.controller.onUserCancel()
                shadowOf(Looper.getMainLooper()).idle()
                assertNull(h.controller.snapshot.value.activeAttempt)
                val late = h.controller.tryReserveAdmission(
                    "cp-late", ProjectionProtocol.CARPLAY, driverCp.bluetoothAddress,
                    IdentityProvenance.VERIFIED_PRIOR_BINDING, carPlayPairingId = driverCp.carPlayPairingId,
                )
                assertNull("Stop/Cancel ends wait and refuses late arrival", late.reservation)
                assertTrue(uartWrites.isEmpty())
            } finally {
                h.callBack.stop()
            }
        }

        // #10: Wait + ignition off 25 s -> Manual stays idle, non-Manual reconnects remembered driver (not Stop/Cancel)
        for (mode in listOf(ConnectionMode.MANUAL, ConnectionMode.PREFERRED)) {
            app.getSharedPreferences("ksw_ignition_state", Context.MODE_PRIVATE).edit().clear().commit()
            P2pGroupClaims.resetForTest()
            P2pGroupClaims.clockMs = { now.get() }
            val h = buildHarness(mode = mode, preferredId = driverAa.id)
            try {
                h.controller.onUserTapProfile(driverCp.id)
                shadowOf(Looper.getMainLooper()).idle()
                advance(60_100L)
                h.started.clear()

                h.controller.onKswAccOff()
                advance(8_100L)
                assertNull("8 s ignition off ends wait", h.controller.snapshot.value.activeAttempt)
                advance(16_900L) // total 25 s
                h.controller.onKswAccOn()
                shadowOf(Looper.getMainLooper()).idle()
                if (mode == ConnectionMode.MANUAL) {
                    assertTrue("Manual never auto-reconnects after short stop", h.started.isEmpty())
                } else {
                    assertEquals("Non-Manual reconnects remembered driverCp even when driverAa is preferred", listOf(driverCp.id), h.started.map { it.first })
                }
            } finally {
                h.callBack.stop()
            }
        }

        // #11: Deep-sleep expiry (sleepAdvance 125 s without Handler firing) + #12: other-tile tap replaces wait
        run {
            val h = buildHarness(ConnectionMode.MANUAL)
            try {
                h.controller.onUserTapProfile(driverCp.id)
                shadowOf(Looper.getMainLooper()).idle()
                advance(60_100L)
                assertTrue(h.controller.snapshot.value.activeAttempt?.silentWait == true)

                sleepAdvance(125_000L)
                val afterSleep = h.controller.tryReserveAdmission(
                    "cp-185s", ProjectionProtocol.CARPLAY, driverCp.bluetoothAddress,
                    IdentityProvenance.VERIFIED_PRIOR_BINDING, carPlayPairingId = driverCp.carPlayPairingId,
                )
                assertNull("deep-sleep elapsedRealtime expiry refuses arrival at 185 s", afterSleep.reservation)

                h.controller.onUserTapProfile(driverCp.id)
                shadowOf(Looper.getMainLooper()).idle()
                advance(60_100L)
                assertTrue(h.controller.snapshot.value.activeAttempt?.silentWait == true)
                h.started.clear()
                h.controller.onUserTapProfile(driverAa.id)
                shadowOf(Looper.getMainLooper()).idle()
                assertEquals(listOf(driverAa.id), h.started.map { it.first })
            } finally {
                h.callBack.stop()
            }
        }
    }

    @Test
    fun `13_14_15_16_Phone call plus ignition off, unplanned drop rejoin, deep-sleep restart plus O9, and live CarPlay tap during call`() {
        // #13: Live session + active call + ignition off 20 s + ACC_ON during call -> 0 AT#CC while call active/unknown
        run {
            app.getSharedPreferences("ksw_ignition_state", Context.MODE_PRIVATE).edit().clear().commit()
            val h = buildHarness(ConnectionMode.LAST_CONNECTED)
            try {
                connectProfile(h, driverCp, "cp-13")
                uartWrites.clear()
                h.started.clear()

                setUnitCallState(true)
                h.controller.onKswAccOff()
                advance(8_100L)
                advance(11_900L) // 20 s
                h.controller.onKswAccOn()
                shadowOf(Looper.getMainLooper()).idle()
                assertTrue("0 dials while call active on ACC_ON", h.started.isEmpty())
                assertTrue("0 UART writes during active call", uartWrites.isEmpty())

                setUnitCallState(null)
                h.controller.policy.onIgnitionShortStopReturn(driverCp.id, now.get(), activeCallOnUnit = null)
                assertTrue("0 UART writes when call state unknown", uartWrites.isEmpty())
            } finally {
                h.callBack.stop()
            }
        }

        // #14: Unplanned drop -> immediate 0 s backoff admits rejoin at 500 ms
        run {
            setUnitCallState(false)
            app.getSharedPreferences("ksw_ignition_state", Context.MODE_PRIVATE).edit().clear().commit()
            val h = buildHarness(ConnectionMode.LAST_CONNECTED)
            try {
                val tok = connectProfile(h, driverCp, "cp-14")
                h.started.clear()
                h.controller.onSessionEnded(tok, DisconnectReason.TRANSIENT_TRANSPORT_LOSS)
                advance(500L)
                val rejoin = h.controller.tryReserveAdmission(
                    "cp-rejoin", ProjectionProtocol.CARPLAY, driverCp.bluetoothAddress,
                    IdentityProvenance.VERIFIED_PRIOR_BINDING, carPlayPairingId = driverCp.carPlayPairingId,
                )
                assertNotNull("unplanned drop rejoin admitted cleanly", rejoin.reservation)
            } finally {
                h.callBack.stop()
            }
        }

        // #15: Ignition off >= 60 s + SCREEN_ON + Cancel + delayed ACC_ON -> ONE car start per off period (O9 too)
        run {
            setUnitCallState(false)
            app.getSharedPreferences("ksw_ignition_state", Context.MODE_PRIVATE).edit().clear().commit()
            val h = buildHarness(ConnectionMode.PREFERRED, preferredId = driverCp.id)
            try {
                h.controller.onUserCancel()
                shadowOf(Looper.getMainLooper()).idle()
                h.started.clear()

                val offAt = now.get()
                h.controller.onKswAccOff()
                sleepAdvance(70_000L)
                assertTrue(h.controller.onScreenOnAfterSleep(offAt, 70_000L))
                shadowOf(Looper.getMainLooper()).idle()
                assertEquals(1, h.started.size)

                h.controller.onUserCancel()
                shadowOf(Looper.getMainLooper()).idle()
                h.started.clear()
                advance(2_000L)
                h.controller.onKswAccOn()
                shadowOf(Looper.getMainLooper()).idle()
                assertTrue("delayed ACC_ON must NOT clear Cancel pressed after SCREEN_ON", h.controller.snapshot.value.manualHold)
                assertTrue("at most ONE car start per off period", h.started.isEmpty())
            } finally {
                h.callBack.stop()
            }
        }

        // #16: Live CarPlay + active phone call -> tap connected tile raises live CarPlay with 0 AT#CC; other tile blocked!
        run {
            setUnitCallState(false)
            val h = buildHarness(ConnectionMode.MANUAL)
            try {
                connectProfile(h, driverCp, "cp-16")
                uartWrites.clear()
                h.started.clear()
                setUnitCallState(true)

                h.controller.onUserTapProfile(driverCp.id)
                shadowOf(Looper.getMainLooper()).idle()
                assertEquals(listOf(ProjectionProtocol.CARPLAY), h.raised)
                assertTrue("0 dials on connected-tile tap", h.started.isEmpty())
                assertTrue("0 UART writes on connected-tile tap during call", uartWrites.isEmpty())

                h.controller.onUserTapProfile(driverAa.id)
                shadowOf(Looper.getMainLooper()).idle()
                assertEquals(FooterTone.ERROR, h.controller.snapshot.value.footerTone)
                assertTrue("other tile blocked during call", h.started.isEmpty())
                assertNotNull("live CarPlay session untouched", h.controller.snapshot.value.committedSession)
            } finally {
                h.callBack.stop()
            }
        }
    }
}
