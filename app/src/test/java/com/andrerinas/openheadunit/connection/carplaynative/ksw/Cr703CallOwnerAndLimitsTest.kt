// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.connection.carplaynative.ksw

import android.app.Application
import android.content.Context
import android.os.Build
import android.os.Looper
import android.provider.Settings as AndroidSettings
import com.andrerinas.openheadunit.executive.AttemptTrigger
import com.andrerinas.openheadunit.executive.ConnectionMode
import com.andrerinas.openheadunit.executive.DisconnectReason
import com.andrerinas.openheadunit.executive.DriverProfile
import com.andrerinas.openheadunit.executive.EnrollmentState
import com.andrerinas.openheadunit.executive.ExecutiveConfig
import com.andrerinas.openheadunit.executive.ExecutiveLauncherController
import com.andrerinas.openheadunit.executive.ExecutiveProfileStore
import com.andrerinas.openheadunit.executive.ProjectionProtocol
import com.andrerinas.openheadunit.utils.Settings
import org.junit.After
import org.junit.Assert.assertEquals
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
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * CR7-03 tests using real [KswCallBack], [ExecutiveLauncherController], and [ExecutiveLauncherPolicy].
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [Build.VERSION_CODES.Q])
class Cr703CallOwnerAndLimitsTest {

    private lateinit var app: Application
    private val writes = Collections.synchronizedList(ArrayList<String>())
    private val origWriter = KswBluetoothLine.writer
    private val origStarting = KswBluetoothLine.startingCheck
    private val origClock = KswBluetoothLine.clockMs
    private val origSleep = KswBluetoothLine.sleepMs

    private val driverAa = DriverProfile(
        id = "driver-aa",
        driverName = "Driver A",
        deviceLabel = "Android Phone",
        protocol = ProjectionProtocol.ANDROID_AUTO,
        bluetoothAddress = "02:AA:00:00:00:01",
        wppDeviceId = "aa-dev-1",
        enrollmentState = EnrollmentState.ENROLLED,
    )

    private val driverCp = DriverProfile(
        id = "driver-cp",
        driverName = "Driver B",
        deviceLabel = "iPhone",
        protocol = ProjectionProtocol.CARPLAY,
        bluetoothAddress = "02:BB:00:00:00:02",
        carPlayPairingId = "cp-pair-1",
        enrollmentState = EnrollmentState.ENROLLED,
    )

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication()
        writes.clear()
        KswStatus.resetCallStatusForTest()
        KswStatus.setCallStatusOverrideForTest(KswStatus.VendorCallState.CLEAR)
        KswSettingsCallCache.resetForTest()
        AndroidSettings.System.putInt(app.contentResolver, KswCallCover.CALLING, 0)
        KswBluetoothLine.resetForTest()
        KswBluetoothLine.startingCheck = { false }
        KswBluetoothLine.clockMs = { 50_000L }
        KswBluetoothLine.sleepMs = {}
        KswBluetoothLine.writer = { _, bytes ->
            writes += String(bytes).trim()
            true
        }
        app.getSharedPreferences("carplay_ksw", Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().clear().commit()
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
    }

    private fun makeController(
        mode: ConnectionMode,
        clock: AtomicLong,
        prefsName: String,
    ): Pair<ExecutiveLauncherController, MutableList<Pair<String, Long>>> {
        val settings = Settings(app).apply { executiveLauncherEnabled = true }
        val store = ExecutiveProfileStore(
            prefs = app.getSharedPreferences(prefsName, Context.MODE_PRIVATE).also { it.edit().clear().commit() }
        )
        store.save(
            ExecutiveConfig(
                mode = mode,
                preferredProfileId = driverCp.id,
                lastConnectedProfileId = driverAa.id,
                lastConnectedAnchorAddress = driverAa.bluetoothAddress,
                profiles = listOf(driverAa, driverCp),
            )
        )
        val started = ArrayList<Pair<String, Long>>()
        val ctrl = ExecutiveLauncherController(
            context = app,
            settings = settings,
            store = store,
            clockMs = { clock.get() },
            bootCountProvider = { 700 },
            activeCallProvider = { false },
        )
        ctrl.attachBridge(object : ExecutiveLauncherController.TransportBridge {
            override fun startAndroidAutoForProfile(profile: DriverProfile, attemptId: Long) {
                started += profile.id to attemptId
            }
            override fun startCarPlayForProfile(profile: DriverProfile, attemptId: Long) {
                started += profile.id to attemptId
            }
            override fun disconnectAndroidAuto(operationId: Long, reason: DisconnectReason) {
                ctrl.onTeardownCompleted(operationId)
            }
            override fun disconnectCarPlay(operationId: Long, reason: DisconnectReason) {
                ctrl.onTeardownCompleted(operationId)
            }
            override fun cancelPendingBringUp(operationId: Long, protocol: ProjectionProtocol) {
                ctrl.onTeardownCompleted(operationId)
            }
            override fun releasePendingReservation(operationId: Long, transportToken: String, protocol: ProjectionProtocol) {
                ctrl.onTeardownCompleted(operationId)
            }
        })
        ctrl.onServiceReady()
        shadowOf(Looper.getMainLooper()).idle()
        return ctrl to started
    }

    @Test
    fun `manual attempt times out at 60s not 30s`() {
        val clock = AtomicLong(100_000L)
        val (ctrl, _) = makeController(ConnectionMode.MANUAL, clock, "cr703_manual")
        ctrl.onUserTapProfile(driverCp.id)
        shadowOf(Looper.getMainLooper()).idle()
        assertNotNull(ctrl.snapshot.value.activeAttempt)

        // At 59s, manual attempt must still be active!
        clock.addAndGet(59_000L)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(59))
        assertEquals(
            "manual attempt must remain active at 59s (limit is 60s)",
            AttemptTrigger.MANUAL,
            ctrl.snapshot.value.activeAttempt?.trigger,
        )

        // At 60s, manual dialing attempt times out into the 2-minute silent wait (CR7-06), then expires at 180s.
        clock.addAndGet(1_000L)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertTrue("manual attempt enters silent wait at 60s", ctrl.snapshot.value.activeAttempt?.silentWait == true)
        clock.addAndGet(120_000L)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(120))
        assertNull("silent wait must expire at 180s", ctrl.snapshot.value.activeAttempt)
    }

    @Test
    fun `automatic attempt gets 60s from dial and 120s max cap`() {
        val clock = AtomicLong(10_000L)
        val (ctrl, started) = makeController(ConnectionMode.LAST_CONNECTED, clock, "cr703_auto")
        assertEquals(1, started.size)
        val attemptId = started[0].second

        // Dial queued while waiting behind boot/quiet -> waits up to 120s cap (not 90s).
        ctrl.onAutomaticAttemptDialQueued(attemptId)
        clock.addAndGet(95_000L)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(95))
        assertNotNull("automatic attempt must still be active at 95s (cap is 120s)", ctrl.snapshot.value.activeAttempt)

        // Dial goes out at +95s -> remaining cap is 25s (< 60s window), so expires at 120s total.
        ctrl.onAutomaticAttemptDialSent(attemptId)
        clock.addAndGet(24_000L)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(24))
        assertNotNull("must remain active at 119s", ctrl.snapshot.value.activeAttempt)
        clock.addAndGet(1_000L)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertNull("must expire at 120s cap", ctrl.snapshot.value.activeAttempt)

        // Second check: dial goes out at +10s -> gets full 60s from dial (expires at +70s, still alive at +69s).
        val clock2 = AtomicLong(50_000L)
        val (ctrl2, started2) = makeController(ConnectionMode.LAST_CONNECTED, clock2, "cr703_auto2")
        val id2 = started2[0].second
        ctrl2.onAutomaticAttemptDialQueued(id2)
        clock2.addAndGet(10_000L)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(10))
        ctrl2.onAutomaticAttemptDialSent(id2)
        clock2.addAndGet(59_000L)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(59))
        assertNotNull("must remain active 59s after dial", ctrl2.snapshot.value.activeAttempt)
        clock2.addAndGet(1_000L)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertNull("must expire 60s after dial", ctrl2.snapshot.value.activeAttempt)
    }

    @Test
    fun `preferred with fallback first driver keeps 30s limit and fallback starts at 30s`() {
        val clock = AtomicLong(50_000L)
        val (ctrl, started) = makeController(ConnectionMode.PREFERRED_WITH_FALLBACK, clock, "cr703_pfb")
        assertEquals(1, started.size)
        assertEquals(driverCp.id, started[0].first)
        val firstId = started[0].second
        ctrl.onAutomaticAttemptDialSent(firstId)

        clock.addAndGet(29_000L)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(29))
        assertEquals(driverCp.id, ctrl.snapshot.value.activeAttempt?.profileId)

        // At 30s, first driver times out and fallback driver starts!
        clock.addAndGet(1_000L)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertEquals(2, started.size)
        assertEquals(driverAa.id, started[1].first)
        assertEquals(AttemptTrigger.AUTO_FALLBACK, ctrl.snapshot.value.activeAttempt?.trigger)
    }

    @Test
    fun `DT 3s after manual call gives no second call before 15s and never two calls for one DT`() {
        val arriving = AtomicBoolean(false)
        val cb = KswCallBack(app, object : KswCallBack.Host {
            override fun busy() = false
            override fun live(): KswSession? = null
            override fun stopped() = true
            override fun stoppedByUser() = true
            override fun arriving() = arriving.get()
            override fun mayStartAndroidAuto() = false
            override fun onOtherPhone() = false
            override fun androidAutoUp() = true
            override fun onAndroidAutoDown() = false
        })
        try {
            val token = KswCallRetirementToken(attemptId = 42L)
            cb.callAddressWithResult("02:AA:00:00:00:01", iphone = false, retirement = token, automatic = false)
            // First manual call fires at t=50_000
            cb.lookForTest(50_000L)
            assertEquals(listOf("AT#CC02AA00000001"), writes)

            // DT arrives at t=53_000 (3s after first call)
            KswModule.notifyDisconnectForTest()
            for (t in 53_000L..64_000L step 1_000L) {
                cb.lookForTest(t)
            }
            assertEquals("no second manual call may go out before 15s gap", 1, writes.size)

            // At t=65_000 (15s after first call), the single DT redial goes out!
            cb.lookForTest(65_000L)
            assertEquals(listOf("AT#CC02AA00000001", "AT#CC02AA00000001"), writes)

            // Further ticks and another DT never send a third call!
            KswModule.notifyDisconnectForTest()
            for (t in 66_000L..90_000L step 1_000L) {
                cb.lookForTest(t)
            }
            assertEquals("must never send two calls for one DT or more than one early redial", 2, writes.size)
        } finally {
            cb.stop()
        }
    }

    @Test
    fun `retired token stops DT redial and early under-2s DT is ignored`() {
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
            val token = KswCallRetirementToken(attemptId = 43L)
            cb.callAddressWithResult("02:AA:00:00:00:01", iphone = false, retirement = token, automatic = false)
            cb.lookForTest(50_000L)
            assertEquals(1, writes.size)

            // Early DT (< 2s) at +500ms must NOT trigger redial
            KswModule.notifyDisconnectForTest()
            cb.lookForTest(50_500L)
            for (t in 51_000L..70_000L step 1_000L) cb.lookForTest(t)
            assertEquals("early <2s DT must not schedule a redial", 1, writes.size)

            // Retire token before a later >= 2s DT -> zero additional calls!
            cb.retireCall(token)
            KswModule.notifyDisconnectForTest()
            for (t in 71_000L..95_000L step 1_000L) cb.lookForTest(t)
            assertEquals("retired token must block all later calls", 1, writes.size)
        } finally {
            cb.stop()
        }
    }

    @Test
    fun `recovery after drop uses 30s per try, at most 3 tries and 120s total cap`() {
        val clock = AtomicLong(100_000L)
        val (ctrl, started) = makeController(ConnectionMode.MANUAL, clock, "cr703_recovery")
        // Establish a committed session first.
        ctrl.onUserTapProfile(driverCp.id)
        shadowOf(Looper.getMainLooper()).idle()
        val res = ctrl.tryReserveAdmission(
            transportToken = "cp-1",
            protocol = ProjectionProtocol.CARPLAY,
            verifiedAddress = driverCp.bluetoothAddress,
            carPlayPairingId = driverCp.carPlayPairingId,
        )
        assertNotNull(res.reservation)
        val sessionToken = ctrl.commitReservation(
            reservationId = res.reservation!!.reservationId,
            verifiedAddress = driverCp.bluetoothAddress,
            carPlayPairingId = driverCp.carPlayPairingId,
        )!!
        started.clear()

        // Unplanned drop -> schedules recovery try #1 (30s each, max 3 tries).
        ctrl.onSessionEnded(sessionToken, DisconnectReason.TRANSIENT_TRANSPORT_LOSS)
        shadowOf(Looper.getMainLooper()).idle()
        for (attemptIdx in 1..3) {
            // Advance 1s at a time until backoff finishes and the recovery attempt starts.
            var waited = 0
            while (ctrl.snapshot.value.activeAttempt == null && waited < 20) {
                clock.addAndGet(1_000L)
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
                waited++
            }
            assertEquals("recovery try #$attemptIdx must be active", AttemptTrigger.SAME_PEER_RECOVERY, ctrl.snapshot.value.activeAttempt?.trigger)
            // Still alive at 29s
            clock.addAndGet(29_000L)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(29))
            assertEquals("try #$attemptIdx must stay active at 29s", AttemptTrigger.SAME_PEER_RECOVERY, ctrl.snapshot.value.activeAttempt?.trigger)
            // Times out at 30s
            clock.addAndGet(1_000L)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        }
        assertEquals("must run at most 3 recovery tries", 3, started.size)
        clock.addAndGet(60_000L)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(60))
        assertNull("no 4th recovery try allowed", ctrl.snapshot.value.activeAttempt)
        assertEquals(3, started.size)
    }

    @Test
    fun `DT redial is cancelled if phone starts arriving during 15s gap`() {
        val arriving = AtomicBoolean(false)
        val cb = KswCallBack(app, object : KswCallBack.Host {
            override fun busy() = false
            override fun live(): KswSession? = null
            override fun stopped() = true
            override fun stoppedByUser() = true
            override fun arriving() = arriving.get()
            override fun mayStartAndroidAuto() = false
            override fun onOtherPhone() = false
            override fun androidAutoUp() = true
            override fun onAndroidAutoDown() = false
        })
        try {
            val token = KswCallRetirementToken(attemptId = 44L)
            cb.callAddressWithResult("02:AA:00:00:00:01", iphone = false, retirement = token, automatic = false)
            cb.lookForTest(50_000L)
            assertEquals(1, writes.size)

            // DT arrives at +3s -> queues DT redial waiting for 15s manual gap
            KswModule.notifyDisconnectForTest()
            cb.lookForTest(53_000L)
            assertEquals(1, writes.size)

            // Phone starts arriving during the 15s gap!
            arriving.set(true)
            cb.lookForTest(65_000L)
            arriving.set(false)
            cb.lookForTest(66_000L)
            assertEquals("DT redial must be dropped once phone started arriving", 1, writes.size)
        } finally {
            cb.stop()
        }
    }

    @Test
    fun `manual calls enforce 15s gap while automatic calls enforce 20s gap`() {
        AndroidSettings.System.putInt(app.contentResolver, KswCallBack.ON_PHONE, 0)
        KswSettingsCallCache.resetForTest()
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
            // First manual call at t=50_000
            cb.callAddressWithResult("02:AA:00:00:00:01", iphone = false, retirement = KswCallRetirementToken(50L), automatic = false)
            cb.lookForTest(50_000L)
            assertEquals(1, writes.size)

            // Second manual call to the same phone queued at t=51_000 -> must wait until 65_000 (15s per-phone gap, F4)
            cb.callAddressWithResult("02:AA:00:00:00:01", iphone = false, retirement = KswCallRetirementToken(51L), automatic = false)
            cb.lookForTest(64_000L)
            assertEquals("second manual call to same phone must wait 15s", 1, writes.size)
            cb.lookForTest(65_000L)
            assertEquals("second manual call to same phone fires at 15s", 2, writes.size)

            // Automatic call queued -> must wait 20s after previous call (until 85_000)
            cb.callAddressWithResult("02:AA:00:00:00:01", iphone = false, retirement = KswCallRetirementToken(52L), automatic = true)
            cb.lookForTest(84_000L)
            assertEquals("automatic call must still wait 20s", 2, writes.size)
            cb.lookForTest(85_000L)
            assertEquals("automatic call fires at 20s", 3, writes.size)
        } finally {
            cb.stop()
        }
    }

    @Test
    fun `recovery episode enforces 120s total cap when call deferrals stretch elapsed time`() {
        val clock = AtomicLong(100_000L)
        var callActive = false
        val settings = Settings(app).apply { executiveLauncherEnabled = true }
        val store = ExecutiveProfileStore(
            prefs = app.getSharedPreferences("cr703_recovery_cap", Context.MODE_PRIVATE).also { it.edit().clear().commit() }
        )
        store.save(
            ExecutiveConfig(
                mode = ConnectionMode.MANUAL,
                preferredProfileId = driverCp.id,
                profiles = listOf(driverAa, driverCp),
            )
        )
        val started = ArrayList<Pair<String, Long>>()
        val ctrl = ExecutiveLauncherController(
            context = app,
            settings = settings,
            store = store,
            clockMs = { clock.get() },
            bootCountProvider = { 700 },
            activeCallProvider = { callActive },
        )
        ctrl.attachBridge(object : ExecutiveLauncherController.TransportBridge {
            override fun startAndroidAutoForProfile(profile: DriverProfile, attemptId: Long) { started += profile.id to attemptId }
            override fun startCarPlayForProfile(profile: DriverProfile, attemptId: Long) { started += profile.id to attemptId }
            override fun disconnectAndroidAuto(operationId: Long, reason: DisconnectReason) { ctrl.onTeardownCompleted(operationId) }
            override fun disconnectCarPlay(operationId: Long, reason: DisconnectReason) { ctrl.onTeardownCompleted(operationId) }
            override fun cancelPendingBringUp(operationId: Long, protocol: ProjectionProtocol) { ctrl.onTeardownCompleted(operationId) }
            override fun releasePendingReservation(operationId: Long, transportToken: String, protocol: ProjectionProtocol) { ctrl.onTeardownCompleted(operationId) }
        })
        ctrl.onServiceReady()
        shadowOf(Looper.getMainLooper()).idle()

        ctrl.onUserTapProfile(driverCp.id)
        shadowOf(Looper.getMainLooper()).idle()
        val res = ctrl.tryReserveAdmission("cp-cap", ProjectionProtocol.CARPLAY, driverCp.bluetoothAddress, carPlayPairingId = driverCp.carPlayPairingId)
        val tok = ctrl.commitReservation(res.reservation!!.reservationId, driverCp.bluetoothAddress, carPlayPairingId = driverCp.carPlayPairingId)!!
        started.clear()

        // Drop happens at t=100_000 -> total cap is t=220_000.
        ctrl.onSessionEnded(tok, DisconnectReason.TRANSIENT_TRANSPORT_LOSS)
        shadowOf(Looper.getMainLooper()).idle()
        // Advance through try #1 and try #2, then jump clock past 120s cap before try #3 starts!
        for (i in 1..2) {
            var waited = 0
            while (ctrl.snapshot.value.activeAttempt == null && waited < 20) {
                clock.addAndGet(1_000L)
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
                waited++
            }
            assertEquals(i, started.size)
            clock.addAndGet(30_000L)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(30))
        }
        // Hold off with a brief call deferral that pushes elapsed beyond 120s total cap.
        callActive = true
        clock.addAndGet(50_000L)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(50))
        callActive = false
        clock.addAndGet(10_000L)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(10))
        assertEquals("120s total cap must prevent starting try #3 once 120s elapsed", 2, started.size)
        assertNull(ctrl.snapshot.value.activeAttempt)
    }

    @Test
    fun `O9 unit that never sends DT finishes manual and fallback attempts cleanly at limits with no endless wait`() {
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
            val token = KswCallRetirementToken(attemptId = 99L)
            cb.callAddressWithResult("02:AA:00:00:00:01", iphone = false, retirement = token, automatic = false)
            // Advance 65 s with ZERO DT events from the module: single initial AT#CC only, no crash, no storm
            for (t in 50_000L..115_000L step 1_000L) cb.lookForTest(t)
            assertEquals("without DT, single call goes out with no storm", 1, writes.size)
        } finally {
            cb.stop()
        }

        // Preferred+fallback without DT: first driver still times out cleanly at 30 s and starts fallback
        val clock = AtomicLong(200_000L)
        val (ctrl, started) = makeController(ConnectionMode.PREFERRED_WITH_FALLBACK, clock, "cr703_o9_no_dt")
        assertEquals(1, started.size)
        ctrl.onAutomaticAttemptDialSent(started[0].second)
        clock.addAndGet(30_000L)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(30))
        assertEquals("without DT, fallback still starts at 30 s", 2, started.size)
        assertEquals(driverAa.id, started[1].first)
    }
}
