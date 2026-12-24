// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.executive

import android.app.Application
import android.content.Context
import android.os.Build
import android.os.Looper
import android.provider.Settings as AndroidSettings
import com.andrerinas.openheadunit.aap.AapService
import com.andrerinas.openheadunit.connection.carplaynative.ksw.KswBluetoothLine
import com.andrerinas.openheadunit.connection.carplaynative.ksw.KswCallBack
import com.andrerinas.openheadunit.connection.carplaynative.ksw.KswCallCover
import com.andrerinas.openheadunit.connection.carplaynative.ksw.KswCallRetirementToken
import com.andrerinas.openheadunit.connection.carplaynative.ksw.KswSession
import com.andrerinas.openheadunit.connection.carplaynative.ksw.KswSettingsCallCache
import com.andrerinas.openheadunit.connection.carplaynative.ksw.KswStatus
import com.andrerinas.openheadunit.utils.Settings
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
import java.util.concurrent.atomic.AtomicLong

/**
 * CR7-07 tests: unplanned drop starts recovery at once (first back-off 0 ms), admits return
 * within 1 s, delays BT call 5 s while phone is listed on Wi-Fi (or client list stale/unavailable)
 * vs immediate call when phone left Wi-Fi, bounds to 3 tries, and never treats Stop / Switch /
 * ignition off as a drop.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [Build.VERSION_CODES.Q])
class Cr707UnplannedDropRecoveryTest {

    private lateinit var app: Application

    private val driverCp = DriverProfile(
        id = "driver-cp",
        driverName = "Alex",
        deviceLabel = "iPhone",
        protocol = ProjectionProtocol.CARPLAY,
        bluetoothAddress = "02:AA:00:00:00:01",
        carPlayPairingId = "cp-alex",
        enrollmentState = EnrollmentState.ENROLLED,
    )

    private val driverAa = DriverProfile(
        id = "driver-aa",
        driverName = "Sam",
        deviceLabel = "Pixel",
        protocol = ProjectionProtocol.ANDROID_AUTO,
        bluetoothAddress = "02:BB:00:00:00:02",
        wppDeviceId = "aa-sam",
        enrollmentState = EnrollmentState.ENROLLED,
    )

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test
    fun `drops of 20_50 and 20_51 replay with 0ms first backoff and immediate rejoin within 1s`() {
        val policy = ExecutiveLauncherPolicy(
            initialConfig = ExecutiveConfig(
                mode = ConnectionMode.MANUAL,
                profiles = listOf(driverCp, driverAa),
            ),
            initialEpoch = LifecycleEpoch(1, 0L),
        )
        // Connect Alex (CarPlay)
        policy.onUserTapProfile(driverCp.id, nowMs = 10_000L)
        val res1 = policy.tryReserveAdmission("cp-1", ProjectionProtocol.CARPLAY, driverCp.bluetoothAddress, carPlayPairingId = driverCp.carPlayPairingId, nowMs = 11_000L)
        val tok1 = policy.commitReservation(res1.reservation!!.reservationId, driverCp.bluetoothAddress, carPlayPairingId = driverCp.carPlayPairingId, nowMs = 11_500L).snapshot.committedSession!!.sessionToken

        // Drop #1 (20:50): unplanned drop -> first backoff MUST be 0 ms!
        val drop1 = policy.onSessionEnded(tok1, DisconnectReason.TRANSIENT_TRANSPORT_LOSS, nowMs = 100_000L)
        val sched1 = drop1.effects.filterIsInstance<ExecutiveLauncherPolicy.Effect.ScheduleRecovery>().single()
        assertEquals("first recovery backoff must be 0 ms", 0L, sched1.delayMs)

        // Phone returns within 500 ms (before even Looper fires ScheduleRecovery) -> MUST BE ADMITTED!
        val rejoin1 = policy.tryReserveAdmission(
            transportToken = "cp-rejoin-1",
            protocol = ProjectionProtocol.CARPLAY,
            verifiedAddress = driverCp.bluetoothAddress,
            carPlayPairingId = driverCp.carPlayPairingId,
            nowMs = 100_500L,
        )
        assertEquals("return within 1s must be admitted immediately", ExecutiveLauncherPolicy.AdmissionDecision.ALLOW, rejoin1.decision)
        val tok2 = policy.commitReservation(rejoin1.reservation!!.reservationId, driverCp.bluetoothAddress, carPlayPairingId = driverCp.carPlayPairingId, nowMs = 100_600L).snapshot.committedSession!!.sessionToken

        // Drop #2 (20:51): second drop after 60s stability reset -> first backoff is 0 ms again and rejoin < 1s admitted!
        policy.onSessionStabilityCheck(tok2, nowMs = 165_000L)
        val drop2 = policy.onSessionEnded(tok2, DisconnectReason.TRANSIENT_TRANSPORT_LOSS, nowMs = 170_000L)
        val sched2 = drop2.effects.filterIsInstance<ExecutiveLauncherPolicy.Effect.ScheduleRecovery>().single()
        assertEquals("post-stability drop first backoff must be 0 ms", 0L, sched2.delayMs)
        val rejoin2 = policy.tryReserveAdmission(
            transportToken = "cp-rejoin-2",
            protocol = ProjectionProtocol.CARPLAY,
            verifiedAddress = driverCp.bluetoothAddress,
            carPlayPairingId = driverCp.carPlayPairingId,
            nowMs = 170_400L,
        )
        assertEquals("second drop return within 1s must be admitted", ExecutiveLauncherPolicy.AdmissionDecision.ALLOW, rejoin2.decision)
    }

    @Test
    fun `Stop, Switch driver, and ignition off are never treated as an unplanned drop, and active call defers`() {
        for (reason in listOf(
            DisconnectReason.USER_DISCONNECT,
            DisconnectReason.USER_CANCEL,
            DisconnectReason.SUPERSEDED,
            DisconnectReason.POWER_OR_SETTINGS_RESTART,
        )) {
            val policy = ExecutiveLauncherPolicy(
                initialConfig = ExecutiveConfig(mode = ConnectionMode.MANUAL, profiles = listOf(driverCp, driverAa)),
                initialEpoch = LifecycleEpoch(1, 0L),
            )
            policy.onUserTapProfile(driverCp.id, nowMs = 10_000L)
            val res = policy.tryReserveAdmission("cp-$reason", ProjectionProtocol.CARPLAY, driverCp.bluetoothAddress, carPlayPairingId = driverCp.carPlayPairingId, nowMs = 11_000L)
            val tok = policy.commitReservation(res.reservation!!.reservationId, driverCp.bluetoothAddress, carPlayPairingId = driverCp.carPlayPairingId, nowMs = 11_500L).snapshot.committedSession!!.sessionToken
            val out = policy.onSessionEnded(tok, reason, nowMs = 20_000L)
            assertTrue(
                "$reason must never schedule transient recovery",
                out.effects.none { it is ExecutiveLauncherPolicy.Effect.ScheduleRecovery },
            )
        }

        // Active call during unplanned drop -> defers via bounded 5s wait (never immediate StartConnect!)
        val policy = ExecutiveLauncherPolicy(
            initialConfig = ExecutiveConfig(mode = ConnectionMode.MANUAL, profiles = listOf(driverCp, driverAa)),
            initialEpoch = LifecycleEpoch(1, 0L),
        )
        policy.onUserTapProfile(driverCp.id, nowMs = 10_000L)
        val res = policy.tryReserveAdmission("cp-call", ProjectionProtocol.CARPLAY, driverCp.bluetoothAddress, carPlayPairingId = driverCp.carPlayPairingId, nowMs = 11_000L)
        val tok = policy.commitReservation(res.reservation!!.reservationId, driverCp.bluetoothAddress, carPlayPairingId = driverCp.carPlayPairingId, nowMs = 11_500L).snapshot.committedSession!!.sessionToken
        val out = policy.onSessionEnded(tok, DisconnectReason.TRANSIENT_TRANSPORT_LOSS, nowMs = 20_000L, activeCallOnUnit = true)
        val sched = out.effects.filterIsInstance<ExecutiveLauncherPolicy.Effect.ScheduleRecovery>().single()
        assertEquals(ExecutiveLauncherPolicy.ACTIVE_CALL_DEFER_MS, sched.delayMs)
    }

    @Test
    fun `at most 3 recovery tries run across 0s, 8s, 15s backoffs`() {
        assertEquals(0L, ExecutiveLauncherPolicy.TRANSIENT_RECOVERY_BACKOFF_MS[0])
        assertEquals(8_000L, ExecutiveLauncherPolicy.TRANSIENT_RECOVERY_BACKOFF_MS[1])
        assertEquals(15_000L, ExecutiveLauncherPolicy.TRANSIENT_RECOVERY_BACKOFF_MS[2])
        assertEquals(3, ExecutiveLauncherPolicy.MAX_TRANSIENT_RECOVERIES)
    }

    @Test
    fun `no Bluetooth call before 5s while phone listed or unknown on Wi-Fi, immediate call when phone left Wi-Fi`() {
        assertEquals(0L, AapService.recoveryCallDelayMs(phoneListedOnWifi = false))
        assertEquals(5_000L, AapService.recoveryCallDelayMs(phoneListedOnWifi = true))
        assertEquals(5_000L, AapService.recoveryCallDelayMs(phoneListedOnWifi = null))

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
                // Case 1: Phone still listed on Wi-Fi (or unknown) -> 5 s delay, zero calls before 5 s!
                val tok1 = KswCallRetirementToken(1L)
                cb.callAddressWithResult(
                    rawAddress = driverCp.bluetoothAddress!!,
                    iphone = true,
                    retirement = tok1,
                    automatic = false,
                    initialDelayMs = AapService.recoveryCallDelayMs(true),
                )
                cb.callForButton(100_000L)
                cb.callForButton(104_999L)
                assertTrue("must NOT call before 5 s while phone is listed on Wi-Fi", writes.isEmpty())
                cb.callForButton(105_000L)
                assertEquals(listOf("AT#CC02AA00000001"), writes)

                // Case 2: Phone left Wi-Fi -> immediate call (0 ms delay, respecting 15s manual gap)!
                writes.clear()
                val tok2 = KswCallRetirementToken(2L)
                cb.callAddressWithResult(
                    rawAddress = driverCp.bluetoothAddress!!,
                    iphone = true,
                    retirement = tok2,
                    automatic = false,
                    initialDelayMs = AapService.recoveryCallDelayMs(false),
                )
                cb.callForButton(125_000L)
                assertEquals(listOf("AT#CC02AA00000001"), writes)

                // Case 3 (O9): Unit lacks P2P client list (null) -> safe 5 s grace then calls cleanly!
                writes.clear()
                val tok3 = KswCallRetirementToken(3L)
                cb.callAddressWithResult(
                    rawAddress = driverCp.bluetoothAddress!!,
                    iphone = true,
                    retirement = tok3,
                    automatic = false,
                    initialDelayMs = AapService.recoveryCallDelayMs(null),
                )
                cb.callForButton(145_000L)
                cb.callForButton(149_999L)
                assertTrue("O9 unavailable P2P client list must wait 5 s grace before calling", writes.isEmpty())
                cb.callForButton(150_000L)
                assertEquals(listOf("AT#CC02AA00000001"), writes)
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
