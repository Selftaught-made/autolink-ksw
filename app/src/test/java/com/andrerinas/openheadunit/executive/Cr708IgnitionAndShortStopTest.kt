// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.executive

import android.app.Application
import android.content.Context
import android.os.Build
import android.os.Looper
import com.andrerinas.openheadunit.aap.AapService
import com.andrerinas.openheadunit.utils.Settings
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
 * CR7-08 tests: separate receiver for com.wits.ksw.ACC_OFF / ACC_ON (never in ACC_OFF_ACTIONS),
 * blinks 1.0 s / 4.3 s / 7.9 s, short stop 8.1 s / 59 s across all 5 modes (O4), car start 61 s,
 * deep sleep during 8 s, process restart while off, ACC_ON without ACC_OFF at boot,
 * SCREEN_ON + Cancel + delayed ACC_ON (one car start per off period), O9 ACC_OFF without ACC_ON,
 * Stop before short stop stays a Stop, and ready tile text "[Name]'s phone is ready - Tap to connect".
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [Build.VERSION_CODES.Q])
class Cr708IgnitionAndShortStopTest {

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
        app.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences("ksw_ignition_state", Context.MODE_PRIVATE).edit().clear().commit()
    }

    private fun makeController(
        mode: ConnectionMode,
        clock: AtomicLong,
        bootCount: AtomicInteger,
        prefsName: String,
        preferredId: String = driverB.id,
    ): Triple<ExecutiveLauncherController, MutableList<Pair<String, Long>>, AtomicInteger> {
        val settings = Settings(app).apply { executiveLauncherEnabled = true }
        val store = ExecutiveProfileStore(
            prefs = app.getSharedPreferences(prefsName, Context.MODE_PRIVATE).also { it.edit().clear().commit() }
        )
        store.save(
            ExecutiveConfig(
                mode = mode,
                preferredProfileId = preferredId,
                lastConnectedProfileId = driverB.id,
                lastConnectedAnchorAddress = driverB.bluetoothAddress,
                profiles = listOf(driverA, driverB),
            )
        )
        val started = ArrayList<Pair<String, Long>>()
        val networkTeardowns = AtomicInteger(0)
        val ctrl = ExecutiveLauncherController(
            context = app,
            settings = settings,
            store = store,
            clockMs = { clock.get() },
            bootCountProvider = { bootCount.get() },
            activeCallProvider = { false },
        )
        ctrl.onIgnitionOffNetworkTeardown = { networkTeardowns.incrementAndGet() }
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
        return Triple(ctrl, started, networkTeardowns)
    }

    private fun connectDriverA(ctrl: ExecutiveLauncherController): Long {
        ctrl.onUserTapProfile(driverA.id)
        shadowOf(Looper.getMainLooper()).idle()
        val res = ctrl.tryReserveAdmission("cp-a", ProjectionProtocol.CARPLAY, driverA.bluetoothAddress, carPlayPairingId = driverA.carPlayPairingId)
        return ctrl.commitReservation(res.reservation!!.reservationId, driverA.bluetoothAddress, carPlayPairingId = driverA.carPlayPairingId)!!
    }

    @Test
    fun `blinks of 1_0s, 4_3s, and 7_9s do nothing while live session stays up`() {
        for (blinkMs in listOf(1_000L, 4_300L, 7_900L)) {
            app.getSharedPreferences("ksw_ignition_state", Context.MODE_PRIVATE).edit().clear().commit()
            val clock = AtomicLong(100_000L)
            val boot = AtomicInteger(10)
            val (ctrl, _, netTd) = makeController(ConnectionMode.PREFERRED, clock, boot, "cr708_blink_$blinkMs")
            connectDriverA(ctrl)
            assertNotNull(ctrl.snapshot.value.committedSession)

            ctrl.onKswAccOff()
            clock.addAndGet(blinkMs)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(blinkMs))
            ctrl.onKswAccOn()
            shadowOf(Looper.getMainLooper()).idle()

            assertNotNull("blink of ${blinkMs}ms must NOT end session", ctrl.snapshot.value.committedSession)
            assertEquals("blink of ${blinkMs}ms must NOT tear down network", 0, netTd.get())
        }
    }

    @Test
    fun `short stops of 8_1s and 59s end at 8s and reconnect remembered driver in all non-Manual modes (O4)`() {
        for (mode in ConnectionMode.values()) {
            for (stopMs in listOf(8_100L, 59_000L)) {
                app.getSharedPreferences("ksw_ignition_state", Context.MODE_PRIVATE).edit().clear().commit()
                val clock = AtomicLong(100_000L)
                val boot = AtomicInteger(20)
                // Preferred is driverB, but driverA is the one currently connected!
                val (ctrl, started, netTd) = makeController(mode, clock, boot, "cr708_ss_${mode.name}_$stopMs", preferredId = driverB.id)
                connectDriverA(ctrl)
                started.clear()

                ctrl.onKswAccOff()
                clock.addAndGet(8_000L)
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(8))
                assertNull("session must end at 8 s", ctrl.snapshot.value.committedSession)
                assertEquals("network must be removed at 8 s", 1, netTd.get())

                clock.addAndGet(stopMs - 8_000L)
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(stopMs - 8_000L))
                ctrl.onKswAccOn()
                shadowOf(Looper.getMainLooper()).idle()

                if (mode == ConnectionMode.MANUAL) {
                    assertTrue("MANUAL mode must never auto-reconnect on short stop", started.isEmpty())
                } else {
                    assertEquals("mode=$mode (${stopMs}ms) must reconnect remembered driverA (even though driverB is preferred)", 1, started.size)
                    assertEquals(driverA.id, started[0].first)
                }
            }
        }
    }

    @Test
    fun `61s off is a car start that clears Stop hold, while Stop before a short stop stays a Stop`() {
        // Case 1: Stop before 20 s short stop -> Stop STAYS a Stop (no reconnect!)
        run {
            app.getSharedPreferences("ksw_ignition_state", Context.MODE_PRIVATE).edit().clear().commit()
            val clock = AtomicLong(100_000L)
            val boot = AtomicInteger(30)
            val (ctrl, started, netTd) = makeController(ConnectionMode.PREFERRED, clock, boot, "cr708_stop_ss")
            val tok = connectDriverA(ctrl)
            ctrl.onSessionEnded(tok, DisconnectReason.USER_DISCONNECT)
            shadowOf(Looper.getMainLooper()).idle()
            started.clear()

            ctrl.onKswAccOff()
            clock.addAndGet(20_000L)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(20))
            assertEquals("even after Stop, 8 s off still tears down kept network", 1, netTd.get())
            ctrl.onKswAccOn()
            shadowOf(Looper.getMainLooper()).idle()

            assertTrue("Stop before short stop must stay a Stop", ctrl.snapshot.value.manualHold)
            assertTrue("Stop before short stop must NOT reconnect", started.isEmpty())
        }

        // Case 2: Stop before 61 s off -> car start clears Stop hold and follows connection mode (preferred driverB)!
        run {
            app.getSharedPreferences("ksw_ignition_state", Context.MODE_PRIVATE).edit().clear().commit()
            val clock = AtomicLong(100_000L)
            val boot = AtomicInteger(31)
            val (ctrl, started, _) = makeController(ConnectionMode.PREFERRED, clock, boot, "cr708_stop_61s")
            val tok = connectDriverA(ctrl)
            ctrl.onSessionEnded(tok, DisconnectReason.USER_DISCONNECT)
            shadowOf(Looper.getMainLooper()).idle()
            started.clear()

            ctrl.onKswAccOff()
            clock.addAndGet(61_000L)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(61))
            ctrl.onKswAccOn()
            shadowOf(Looper.getMainLooper()).idle()

            assertFalse("61 s off car start must clear Stop hold", ctrl.snapshot.value.manualHold)
            assertEquals("car start follows PREFERRED mode (driverB)", listOf(driverB.id), started.map { it.first })
        }
    }

    @Test
    fun `deep sleep during 8s, process restart while off, ACC_ON without ACC_OFF, SCREEN_ON+Cancel+ACC_ON, and O9 ACC_OFF-only`() {
        // 1. Deep sleep during 8 s (clock jumps 25 s WITHOUT Handler firing!) -> ACC_ON ends & reconnects driverA
        run {
            app.getSharedPreferences("ksw_ignition_state", Context.MODE_PRIVATE).edit().clear().commit()
            val clock = AtomicLong(100_000L)
            val boot = AtomicInteger(40)
            val (ctrl, started, netTd) = makeController(ConnectionMode.LAST_CONNECTED, clock, boot, "cr708_sleep8s")
            connectDriverA(ctrl)
            started.clear()

            ctrl.onKswAccOff()
            // Deep sleep: advance ONLY elapsedRealtime clock (no Handler idleFor)!
            clock.addAndGet(25_000L)
            ctrl.onKswAccOn()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(1, netTd.get())
            assertEquals(listOf(driverA.id), started.map { it.first })
        }

        // 2. Process restart while off (same bootCount): new controller recovers persisted off time and fires car start at 65 s
        run {
            app.getSharedPreferences("ksw_ignition_state", Context.MODE_PRIVATE).edit().clear().commit()
            val clock = AtomicLong(100_000L)
            val boot = AtomicInteger(41)
            val (ctrl1, _, _) = makeController(ConnectionMode.PREFERRED, clock, boot, "cr708_restart")
            val tok = connectDriverA(ctrl1)
            ctrl1.onSessionEnded(tok, DisconnectReason.USER_DISCONNECT)
            shadowOf(Looper.getMainLooper()).idle()
            ctrl1.onKswAccOff()

            // Process dies and restarts 65 s later on same boot
            clock.addAndGet(65_000L)
            val (ctrl2, started2, _) = makeController(ConnectionMode.PREFERRED, clock, boot, "cr708_restart_2")
            ctrl2.onUserCancel() // simulate persisted Stop hold on ctrl2
            shadowOf(Looper.getMainLooper()).idle()
            started2.clear()
            ctrl2.onKswAccOn()
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse("persisted off time across restart must trigger car start at 65 s", ctrl2.snapshot.value.manualHold)
            assertEquals(listOf(driverB.id), started2.map { it.first })
        }

        // 3. ACC_ON without ACC_OFF at boot -> ignored cleanly (does not clear Stop hold)
        run {
            app.getSharedPreferences("ksw_ignition_state", Context.MODE_PRIVATE).edit().clear().commit()
            val clock = AtomicLong(100_000L)
            val boot = AtomicInteger(42)
            val (ctrl, started, _) = makeController(ConnectionMode.PREFERRED, clock, boot, "cr708_bare_accon")
            ctrl.onUserCancel()
            shadowOf(Looper.getMainLooper()).idle()
            started.clear()
            ctrl.onKswAccOn()
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue("bare ACC_ON without ACC_OFF must not clear hold", ctrl.snapshot.value.manualHold)
            assertTrue(started.isEmpty())
        }

        // 4. SCREEN_ON + Cancel + delayed ACC_ON -> ONE car start per off period (delayed ACC_ON must NOT clear Cancel!)
        //    Also proves O9 (ACC_OFF without ACC_ON is consumed by SCREEN_ON > 60 s).
        run {
            app.getSharedPreferences("ksw_ignition_state", Context.MODE_PRIVATE).edit().clear().commit()
            val clock = AtomicLong(100_000L)
            val boot = AtomicInteger(43)
            val (ctrl, started, _) = makeController(ConnectionMode.PREFERRED, clock, boot, "cr708_one_start")
            ctrl.onUserCancel()
            shadowOf(Looper.getMainLooper()).idle()
            started.clear()

            val offAt = clock.get()
            ctrl.onKswAccOff()
            clock.addAndGet(70_000L)
            // SCREEN_ON fires car start #1 and consumes the off period
            assertTrue(ctrl.onScreenOnAfterSleep(offAt, 70_000L))
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(1, started.size)

            // User presses Cancel between SCREEN_ON and delayed ACC_ON
            ctrl.onUserCancel()
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(ctrl.snapshot.value.manualHold)
            started.clear()

            // Delayed ACC_ON arrives 2 s later -> MUST NOT fire a second car start or clear Cancel!
            clock.addAndGet(2_000L)
            ctrl.onKswAccOn()
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue("delayed ACC_ON must NOT clear Cancel pressed after SCREEN_ON", ctrl.snapshot.value.manualHold)
            assertTrue("at most ONE car start per off period", started.isEmpty())
        }
    }

    @Test
    fun `phone connected after Stop shows Name's phone is ready - Tap to connect and starts nothing`() {
        val policy = ExecutiveLauncherPolicy(
            initialConfig = ExecutiveConfig(mode = ConnectionMode.LAST_CONNECTED, profiles = listOf(driverA, driverB)),
            initialEpoch = LifecycleEpoch(1, 0L),
        )
        policy.onUserTapProfile(driverA.id, nowMs = 1_000L)
        val res = policy.tryReserveAdmission("cp-1", ProjectionProtocol.CARPLAY, driverA.bluetoothAddress, carPlayPairingId = driverA.carPlayPairingId, nowMs = 1_500L)
        val tok = policy.commitReservation(res.reservation!!.reservationId, driverA.bluetoothAddress, carPlayPairingId = driverA.carPlayPairingId, nowMs = 2_000L).snapshot.committedSession!!.sessionToken
        policy.onSessionEnded(tok, DisconnectReason.USER_DISCONNECT, nowMs = 5_000L)

        val ready = policy.onBluetoothReadyChanged(androidAddress = null, iphoneAddress = driverA.bluetoothAddress)
        assertEquals(
            "Alex's phone is ready - Tap to connect",
            ready.snapshot.tiles.first { it.profile.id == driverA.id }.statusLabel,
        )
        assertEquals(0, ready.effects.size)
    }

    @Test
    fun `deep sleep short-stop reconnects remembered driver after async teardown completes`() {
        val policy = ExecutiveLauncherPolicy(
            initialConfig = ExecutiveConfig(
                mode = ConnectionMode.PREFERRED,
                preferredProfileId = driverB.id,
                profiles = listOf(driverA, driverB),
            ),
            initialEpoch = LifecycleEpoch(1, 0L),
        )
        // Connect driverA (NOT preferred driverB)
        policy.onUserTapProfile(driverA.id, nowMs = 1_000L)
        val res = policy.tryReserveAdmission(
            "cp-async-1",
            ProjectionProtocol.CARPLAY,
            driverA.bluetoothAddress,
            carPlayPairingId = driverA.carPlayPairingId,
            nowMs = 1_500L,
        )
        policy.commitReservation(
            res.reservation!!.reservationId,
            driverA.bluetoothAddress,
            carPlayPairingId = driverA.carPlayPairingId,
            nowMs = 2_000L,
        )

        // Deep sleep skips the 8 s timer -> onIgnitionOffConfirmed starts async teardown (retiringOperation != null)
        val off = policy.onIgnitionOffConfirmed(nowMs = 27_000L)
        assertEquals(driverA.id, off.endedDriverProfileId)
        val opId = off.output.snapshot.retiringOperation!!.operationId

        // Immediately (before async teardown finishes!), ACC_ON triggers onIgnitionShortStopReturn
        val ret = policy.onIgnitionShortStopReturn(driverA.id, nowMs = 27_001L, activeCallOnUnit = false)
        assertTrue("must not start before async teardown finishes", ret.effects.none { it is ExecutiveLauncherPolicy.Effect.StartConnect })
        assertEquals(driverA.id, ret.snapshot.retiringOperation?.pendingStartProfileId)

        // Now async IO teardown completes -> MUST immediately start remembered driverA (NOT driverB)!
        val done = policy.onTeardownCompleted(opId, nowMs = 27_200L, activeCallOnUnit = false)
        val start = done.effects.filterIsInstance<ExecutiveLauncherPolicy.Effect.StartConnect>().single()
        assertEquals("short-stop async teardown must reconnect remembered driverA", driverA.id, start.profile.id)
    }

    @Test
    fun `O9 unit without ACC_OFF and ACC_ON uses wake rule alone, and ACC_OFF-only unit clears stale off state on tap`() {
        // 1. Unit without com.wits.ksw.ACC_OFF / ACC_ON at all: today's SCREEN_ON > 60 s wake rule works unchanged
        run {
            app.getSharedPreferences("ksw_ignition_state", Context.MODE_PRIVATE).edit().clear().commit()
            val clock = AtomicLong(100_000L)
            val boot = AtomicInteger(50)
            val (ctrl, started, _) = makeController(ConnectionMode.PREFERRED, clock, boot, "cr708_o9_no_acc")
            ctrl.onUserCancel()
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(ctrl.snapshot.value.manualHold)
            started.clear()

            val offAt = clock.get()
            clock.addAndGet(65_000L)
            assertTrue("today's wake rule (> 60 s) must fire car start when ACC_OFF/ON never exist", ctrl.onScreenOnAfterSleep(offAt, 65_000L))
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse("wake car start clears Stop hold", ctrl.snapshot.value.manualHold)
            assertEquals(listOf(driverB.id), started.map { it.first })
        }

        // 2. Unit that sends ACC_OFF but NEVER ACC_ON: manual tap before 60 s works AND clears stale off state
        //    so the NEXT ACC_OFF still triggers cleanly at 8 s!
        run {
            app.getSharedPreferences("ksw_ignition_state", Context.MODE_PRIVATE).edit().clear().commit()
            val clock = AtomicLong(100_000L)
            val boot = AtomicInteger(51)
            val (ctrl, _, netTd) = makeController(ConnectionMode.MANUAL, clock, boot, "cr708_o9_accoff_only")
            connectDriverA(ctrl)

            // First ACC_OFF -> ends session at 8 s; unit NEVER sends ACC_ON
            ctrl.onKswAccOff()
            clock.addAndGet(10_000L)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(10))
            assertNull(ctrl.snapshot.value.committedSession)
            assertEquals(1, netTd.get())

            // Driver returns 20 s later (screen off < 60 s) and taps tile -> connects cleanly without stuck hold
            clock.addAndGet(20_000L)
            connectDriverA(ctrl)
            assertNotNull("manual tap on ACC_OFF-only unit must never be blocked", ctrl.snapshot.value.committedSession)

            // Second ACC_OFF later in the drive -> MUST still arm and end session at 8 s!
            ctrl.onKswAccOff()
            clock.addAndGet(8_000L)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(8))
            assertNull("second ACC_OFF on ACC_OFF-only unit must still end session at 8 s", ctrl.snapshot.value.committedSession)
            assertEquals("second ACC_OFF must still remove network at 8 s", 2, netTd.get())
        }
    }

    @Test
    fun `com_wits_ksw_ACC_OFF is NOT in ACC_OFF_ACTIONS`() {
        val field = AapService::class.java.getDeclaredField("ACC_OFF_ACTIONS").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val actions = field.get(null) as Set<String>
        assertFalse("com.wits.ksw.ACC_OFF must NOT be in ACC_OFF_ACTIONS", "com.wits.ksw.ACC_OFF" in actions)
        assertFalse("com.wits.ksw.ACC_ON must NOT be in ACC_OFF_ACTIONS", "com.wits.ksw.ACC_ON" in actions)
    }
}
