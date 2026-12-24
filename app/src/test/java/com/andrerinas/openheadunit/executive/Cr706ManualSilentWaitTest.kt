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
import com.andrerinas.openheadunit.connection.carplaynative.ksw.KswModule
import com.andrerinas.openheadunit.connection.carplaynative.ksw.KswSession
import com.andrerinas.openheadunit.connection.carplaynative.ksw.KswSettingsCallCache
import com.andrerinas.openheadunit.connection.carplaynative.ksw.KswStatus
import com.andrerinas.openheadunit.connection.wifi.P2pGroupClaims
import com.andrerinas.openheadunit.executive.ExecutiveLauncherPolicy.AdmissionDecision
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
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * CR7-06 tests: after a manual 60 s timeout, accept the exact tapped phone silently for 2 minutes
 * (total 180 s from tap), retire the call token without tearing down listener/network, refuse
 * other phones / opaque AA guesses / 181 s arrivals (including deep sleep), and let Stop or tap end it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [Build.VERSION_CODES.Q])
class Cr706ManualSilentWaitTest {

    private lateinit var app: Application

    private val driverA = DriverProfile(
        id = "driver-a",
        driverName = "Alex",
        deviceLabel = "iPhone",
        protocol = ProjectionProtocol.CARPLAY,
        bluetoothAddress = "02:AA:00:00:00:01",
        carPlayPairingId = "cp-a",
        enrollmentState = EnrollmentState.ENROLLED,
    )

    private val driverB = DriverProfile(
        id = "driver-b",
        driverName = "Sam",
        deviceLabel = "Pixel",
        protocol = ProjectionProtocol.ANDROID_AUTO,
        bluetoothAddress = "02:BB:00:00:00:02",
        wppDeviceId = "aa-b",
        enrollmentState = EnrollmentState.ENROLLED,
    )

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication()
        P2pGroupClaims.resetForTest()
        app.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @After
    fun tearDown() {
        P2pGroupClaims.resetForTest()
    }

    private fun makeHarness(
        mode: ConnectionMode,
        clock: AtomicLong,
        prefsName: String,
        activeCall: () -> Boolean? = { false },
        btReady: () -> Pair<String?, String?> = { null to null },
    ): Triple<ExecutiveLauncherController, MutableList<Pair<String, Long>>, AtomicInteger> {
        val settings = Settings(app).apply { executiveLauncherEnabled = true }
        val store = ExecutiveProfileStore(
            prefs = app.getSharedPreferences(prefsName, Context.MODE_PRIVATE).also { it.edit().clear().commit() }
        )
        store.save(
            ExecutiveConfig(
                mode = mode,
                preferredProfileId = driverB.id,
                lastConnectedProfileId = driverB.id,
                lastConnectedAnchorAddress = driverB.bluetoothAddress,
                profiles = listOf(driverA, driverB),
            )
        )
        val started = ArrayList<Pair<String, Long>>()
        val teardowns = AtomicInteger(0)
        val ctrl = ExecutiveLauncherController(
            context = app,
            settings = settings,
            store = store,
            clockMs = { clock.get() },
            bootCountProvider = { 800 },
            activeCallProvider = activeCall,
            bluetoothReadyProvider = btReady,
        )
        ctrl.attachBridge(object : ExecutiveLauncherController.TransportBridge {
            override fun startAndroidAutoForProfile(profile: DriverProfile, attemptId: Long) {
                started += profile.id to attemptId
            }
            override fun startCarPlayForProfile(profile: DriverProfile, attemptId: Long) {
                started += profile.id to attemptId
            }
            override fun disconnectAndroidAuto(operationId: Long, reason: DisconnectReason) {
                teardowns.incrementAndGet()
                ctrl.onTeardownCompleted(operationId)
            }
            override fun disconnectCarPlay(operationId: Long, reason: DisconnectReason) {
                teardowns.incrementAndGet()
                ctrl.onTeardownCompleted(operationId)
            }
            override fun cancelPendingBringUp(operationId: Long, protocol: ProjectionProtocol) {
                teardowns.incrementAndGet()
                ctrl.onTeardownCompleted(operationId)
            }
            override fun releasePendingReservation(operationId: Long, transportToken: String, protocol: ProjectionProtocol) {
                teardowns.incrementAndGet()
                ctrl.onTeardownCompleted(operationId)
            }
        })
        ctrl.onServiceReady()
        shadowOf(Looper.getMainLooper()).idle()
        return Triple(ctrl, started, teardowns)
    }

    @Test
    fun `arrives at 90s after tap is accepted in all five connection modes without tearing down listener`() {
        for (mode in ConnectionMode.values()) {
            val clock = AtomicLong(100_000L)
            val (ctrl, started, teardowns) = makeHarness(mode, clock, "cr706_mode_${mode.name}")
            // If mode auto-started driverB, cancel/clear or tap driverA directly
            ctrl.onUserTapProfile(driverA.id)
            shadowOf(Looper.getMainLooper()).idle()
            val startsAtTap = started.size
            val teardownsAtTap = teardowns.get()

            // Advance 60 s -> manual attempt times out into 2-minute silent wait!
            clock.addAndGet(60_000L)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(60))

            val waitSnap = ctrl.snapshot.value
            assertTrue("mode=$mode: manualHold must be set on entry", waitSnap.manualHold)
            assertNotNull("mode=$mode: silent wait attempt must stay active", waitSnap.activeAttempt)
            assertEquals("mode=$mode: listener/network must NOT be torn down on entry", teardownsAtTap, teardowns.get())
            assertEquals(
                "mode=$mode: tile must show Waiting for Alex's phone",
                "Waiting for Alex's phone",
                waitSnap.tiles.first { it.profile.id == driverA.id }.statusLabel,
            )

            // Advance 30 s more (90 s from tap -> inside 2-min wait); 2s polls must start nobody!
            clock.addAndGet(30_000L)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(30))
            assertEquals("mode=$mode: 2s poll must start nobody during silent wait", startsAtTap, started.size)

            // Exact tapped phone arrives at 90 s from tap -> ACCEPTED!
            val res = ctrl.tryReserveAdmission(
                transportToken = "cp-90s-${mode.name}",
                protocol = ProjectionProtocol.CARPLAY,
                verifiedAddress = driverA.bluetoothAddress,
                carPlayPairingId = driverA.carPlayPairingId,
            )
            assertEquals("mode=$mode: tapped phone at 90s must be admitted", AdmissionDecision.ALLOW, res.decision)
            val token = ctrl.commitReservation(
                reservationId = res.reservation!!.reservationId,
                verifiedAddress = driverA.bluetoothAddress,
                carPlayPairingId = driverA.carPlayPairingId,
            )
            assertNotNull("mode=$mode: commit must succeed", token)
            assertFalse("mode=$mode: commit must clear manualHold", ctrl.snapshot.value.manualHold)
        }
    }

    @Test
    fun `arrival at 181s is refused including after deep sleep, other phone and opaque AA guess refused, Stop ends wait`() {
        // Case 1: Deep sleep past 181 s (clock advances without Handler firing!) -> refused!
        run {
            val clock = AtomicLong(100_000L)
            val (ctrl, _, _) = makeHarness(ConnectionMode.MANUAL, clock, "cr706_181s")
            ctrl.onUserTapProfile(driverA.id)
            shadowOf(Looper.getMainLooper()).idle()
            clock.addAndGet(60_000L)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(60))
            assertNotNull(ctrl.snapshot.value.activeAttempt)

            // Deep sleep: advance ONLY elapsedRealtime clock by 121s (181s from tap) WITHOUT advancing Handler!
            clock.addAndGet(121_000L)
            val late = ctrl.tryReserveAdmission(
                transportToken = "cp-181s",
                protocol = ProjectionProtocol.CARPLAY,
                verifiedAddress = driverA.bluetoothAddress,
                carPlayPairingId = driverA.carPlayPairingId,
            )
            assertTrue("arrival at 181s must be refused", late.decision != AdmissionDecision.ALLOW)
            assertNull("expired silent wait must be cleared", ctrl.snapshot.value.activeAttempt)
        }

        // Case 2: Stop during 2-min wait ends it and refuses arrival
        run {
            val clock = AtomicLong(100_000L)
            val (ctrl, _, teardowns) = makeHarness(ConnectionMode.MANUAL, clock, "cr706_stop")
            ctrl.onUserTapProfile(driverA.id)
            shadowOf(Looper.getMainLooper()).idle()
            clock.addAndGet(60_000L)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(60))
            val tdBefore = teardowns.get()

            ctrl.onUserCancel()
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue("Stop during silent wait must tear down listener/network", teardowns.get() > tdBefore)
            assertNull(ctrl.snapshot.value.activeAttempt)
            val afterStop = ctrl.tryReserveAdmission(
                transportToken = "cp-after-stop",
                protocol = ProjectionProtocol.CARPLAY,
                verifiedAddress = driverA.bluetoothAddress,
                carPlayPairingId = driverA.carPlayPairingId,
            )
            assertTrue("arrival after Stop must be refused", afterStop.decision != AdmissionDecision.ALLOW)
        }

        // Case 3: Other driver refused & opaque AA guess (observedModuleMac == null) refused during AA silent wait
        run {
            val clock = AtomicLong(100_000L)
            val (ctrl, started, _) = makeHarness(ConnectionMode.MANUAL, clock, "cr706_other")
            ctrl.onUserTapProfile(driverB.id)
            shadowOf(Looper.getMainLooper()).idle()
            clock.addAndGet(60_000L)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(60))
            assertNotNull(ctrl.snapshot.value.activeAttempt)

            // Other driver phone refused
            val other = ctrl.tryReserveAdmission(
                transportToken = "cp-other",
                protocol = ProjectionProtocol.CARPLAY,
                verifiedAddress = driverA.bluetoothAddress,
                carPlayPairingId = driverA.carPlayPairingId,
            )
            assertTrue("other driver must be refused during silent wait", other.decision != AdmissionDecision.ALLOW)

            // Opaque AA arrival (no MAC -> would be a 6s AA guess) MUST be refused during silent wait!
            assertFalse(
                "no Android Auto guess allowed during silent wait",
                ctrl.allowsOpaqueZjArrival(observedModuleMac = null, hasSharedControlLine = true),
            )

            // Tapping the SAME tile replaces the silent wait with a fresh dialing attempt!
            val startsBefore = started.size
            ctrl.onUserTapProfile(driverB.id)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("tapping same tile during silent wait must start a fresh dialing attempt", startsBefore + 1, started.size)
        }
    }

    @Test
    fun `car start ends silent wait and real KswCallBack sends zero AT#CC during 2-min wait even on DT`() {
        val writes = ArrayList<String>()
        val origWriter = KswBluetoothLine.writer
        val origStarting = KswBluetoothLine.startingCheck
        val origClock = KswBluetoothLine.clockMs
        val origSleep = KswBluetoothLine.sleepMs
        try {
            KswStatus.resetCallStatusForTest()
            KswStatus.setCallStatusOverrideForTest(KswStatus.VendorCallState.CLEAR)
            KswSettingsCallCache.resetForTest()
            AndroidSettings.System.putInt(app.contentResolver, KswCallCover.CALLING, 0)
            KswBluetoothLine.resetForTest()
            KswBluetoothLine.startingCheck = { false }
            KswBluetoothLine.clockMs = { 50_000L }
            KswBluetoothLine.sleepMs = {}
            KswBluetoothLine.writer = { _, b -> writes += String(b).trim(); true }

            val cb = KswCallBack(app, object : KswCallBack.Host {
                override fun busy() = false
                override fun live(): KswSession? = null
                override fun stopped() = true
                override fun stoppedByUser() = true
                override fun arriving() = false
                override fun mayStartAndroidAuto() = false
                override fun onOtherPhone() = false
                override fun androidAutoUp() = true
                override fun onAndroidAutoDown() = false
            })
            try {
                val clock = AtomicLong(100_000L)
                val settings = Settings(app).apply { executiveLauncherEnabled = true }
                val store = ExecutiveProfileStore(
                    prefs = app.getSharedPreferences("cr706_carstart_nocc", Context.MODE_PRIVATE).also { it.edit().clear().commit() }
                )
                store.save(ExecutiveConfig(mode = ConnectionMode.PREFERRED, preferredProfileId = driverB.id, profiles = listOf(driverA, driverB)))
                var activeTok: KswCallRetirementToken? = null
                val started = ArrayList<String>()
                val ctrl = ExecutiveLauncherController(app, settings, store, clockMs = { clock.get() }, bootCountProvider = { 801 }, activeCallProvider = { false })
                ctrl.attachBridge(object : ExecutiveLauncherController.TransportBridge {
                    override fun startAndroidAutoForProfile(profile: DriverProfile, attemptId: Long) { started += profile.id }
                    override fun startCarPlayForProfile(profile: DriverProfile, attemptId: Long) {
                        started += profile.id
                        val tok = KswCallRetirementToken(attemptId)
                        activeTok = tok
                        cb.callAddressWithResult(profile.bluetoothAddress!!, iphone = true, retirement = tok, automatic = false)
                        cb.lookForTest(clock.get())
                    }
                    override fun retireAttemptCall(attemptId: Long, protocol: ProjectionProtocol, targetAddress: String?) {
                        activeTok?.let { cb.retireCall(it) }
                    }
                    override fun disconnectAndroidAuto(operationId: Long, reason: DisconnectReason) { ctrl.onTeardownCompleted(operationId) }
                    override fun disconnectCarPlay(operationId: Long, reason: DisconnectReason) { ctrl.onTeardownCompleted(operationId) }
                    override fun cancelPendingBringUp(operationId: Long, protocol: ProjectionProtocol) { ctrl.onTeardownCompleted(operationId) }
                    override fun releasePendingReservation(operationId: Long, transportToken: String, protocol: ProjectionProtocol) { ctrl.onTeardownCompleted(operationId) }
                })
                ctrl.onServiceReady()
                shadowOf(Looper.getMainLooper()).idle()

                // Tap driverA -> sends 1 initial AT#CC
                ctrl.onUserTapProfile(driverA.id)
                shadowOf(Looper.getMainLooper()).idle()
                assertEquals(1, writes.size)

                // 60s timeout -> enters silent wait, retires call token!
                clock.addAndGet(60_000L)
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(60))
                assertTrue(ctrl.snapshot.value.activeAttempt?.silentWait == true)
                assertEquals(TileStatus.WAITING, ctrl.snapshot.value.tiles.first { it.profile.id == driverA.id }.status)
                assertTrue("call token must be retired on silent wait entry", activeTok?.isRetired == true)

                // DT arrives during 2-min wait -> ZERO additional AT#CC!
                KswModule.notifyDisconnectForTest()
                for (dt in 5_000L..60_000L step 5_000L) {
                    cb.lookForTest(clock.get() + dt)
                }
                assertEquals("zero AT#CC allowed during silent wait even on DT", 1, writes.size)

                // Car start (onVerifiedWakeOrBoot) ends silent wait and starts preferred driverB!
                ctrl.onVerifiedWakeOrBoot(isWakeEvent = true)
                shadowOf(Looper.getMainLooper()).idle()
                assertFalse("silent wait must be ended by car start", ctrl.snapshot.value.activeAttempt?.silentWait == true)
                assertEquals("car start must evaluate auto-connect for preferred driverB", driverB.id, ctrl.snapshot.value.activeAttempt?.profileId)
            } finally {
                cb.stop()
            }
        } finally {
            KswBluetoothLine.writer = origWriter
            KswBluetoothLine.startingCheck = origStarting
            KswBluetoothLine.clockMs = origClock
            KswBluetoothLine.sleepMs = origSleep
            KswBluetoothLine.resetForTest()
            KswStatus.resetCallStatusForTest()
            KswSettingsCallCache.resetForTest()
        }
    }
}
