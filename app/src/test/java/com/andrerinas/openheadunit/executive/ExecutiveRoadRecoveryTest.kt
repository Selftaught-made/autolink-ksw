// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.executive

import android.app.Application
import android.content.Context
import android.os.Looper
import com.andrerinas.openheadunit.aap.AapService
import com.andrerinas.openheadunit.connection.carplaynative.CarPlayNativeManager
import com.andrerinas.openheadunit.connection.carplaynative.wireless.CarPlayWirelessManager
import com.andrerinas.openheadunit.connection.wifi.modes.nativeaa.NativeAaHandshakeManager
import com.andrerinas.openheadunit.utils.Settings
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * RC10.7 verification suite covering WS-1 (early ZJ admission gate, refusal cooldown, live
 * Bluetooth-ready cue) and WS-4 (CarPlay disconnect classification, 3-attempt spaced road
 * recovery, 60 s stability reset, deliberate-stop hold, tri-state call guard, and controller
 * timer lifecycle).
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [29])
class ExecutiveRoadRecoveryTest {

    private val driverAa = DriverProfile(
        id = "driver-aa",
        driverName = "Alice",
        deviceLabel = "Pixel 9",
        protocol = ProjectionProtocol.ANDROID_AUTO,
        bluetoothAddress = "02:11:22:33:44:55",
        enrollmentState = EnrollmentState.ENROLLED,
        sortOrder = 0,
    )

    private val driverCp = DriverProfile(
        id = "driver-cp",
        driverName = "Bob",
        deviceLabel = "iPhone 16",
        protocol = ProjectionProtocol.CARPLAY,
        bluetoothAddress = "02:AA:BB:CC:DD:EE",
        carPlayPairingId = "cp-bob-1",
        enrollmentState = EnrollmentState.ENROLLED,
        sortOrder = 1,
    )

    private fun baseConfig(
        mode: ConnectionMode = ConnectionMode.LAST_CONNECTED,
        last: DriverProfile? = driverAa,
        profiles: List<DriverProfile> = listOf(driverAa, driverCp),
        holdState: PersistedHoldState = PersistedHoldState(),
    ) = ExecutiveConfig(
        mode = mode,
        preferredProfileId = driverAa.id,
        lastConnectedProfileId = last?.id,
        lastConnectedAnchorAddress = last?.bluetoothAddress,
        profiles = profiles,
        holdState = holdState,
    )

    // ------------------------------------------------------------------
    // WS-1: ZJ admission gate + refusal cooldown + Bluetooth-ready cue
    // ------------------------------------------------------------------

    @Test
    fun `WS-1 ZJ admission gate passes when Executive OFF and blocks before WPP when gate refuses`() {
        assertTrue(
            "null gate (Executive OFF) must always allow ZJ handshake",
            NativeAaHandshakeManager.shouldServeZjHandshake(driverAa.bluetoothAddress, null),
        )
        assertTrue(
            "null gate with null MAC must allow ZJ handshake",
            NativeAaHandshakeManager.shouldServeZjHandshake(null, null),
        )
        var capturedMac: String? = "unset"
        val refused = NativeAaHandshakeManager.shouldServeZjHandshake(driverAa.bluetoothAddress) { mac ->
            capturedMac = mac
            false
        }
        assertFalse("gate refusal must block ZJ handshake before WPP credentials", refused)
        assertEquals(driverAa.bluetoothAddress, capturedMac)

        var pendingPairingMac: String? = "unset"
        val pendingAllowed = NativeAaHandshakeManager.shouldServeZjHandshake(null) { mac ->
            pendingPairingMac = mac
            true
        }
        assertTrue("PENDING_PAIRING with null MAC passes when gate allows", pendingAllowed)
        assertEquals(null, pendingPairingMac)
    }

    @Test
    fun `WS-1 ZJ refusal cooldown waits full interval while refused and wakes early when allowed`() = runBlocking {
        var sleptFull = 0L
        NativeAaHandshakeManager.awaitZjExecutiveRefusalCooldown(
            cooldownMs = 2_500L,
            pollMs = 250L,
            isRunning = { true },
            stillRefused = { true },
            delayFn = { sleptFull += it },
        )
        assertEquals(2_500L, sleptFull)

        var sleptEarly = 0L
        var checks = 0
        NativeAaHandshakeManager.awaitZjExecutiveRefusalCooldown(
            cooldownMs = 2_500L,
            pollMs = 250L,
            isRunning = { true },
            stillRefused = { checks++ < 2 },
            delayFn = { sleptEarly += it },
        )
        assertTrue("cooldown must exit promptly when gate flips to allow (was ${sleptEarly}ms)", sleptEarly < 2_500L)
        assertEquals(500L, sleptEarly)
    }

    @Test
    fun `WS-1 Bluetooth ready cue shows only on matching protocol and enrolled MAC without clearing manualHold`() {
        val holdConfig = baseConfig(
            holdState = PersistedHoldState(manualHold = true, holdReason = "Paused by user", holdBootCount = 1, holdWakeGeneration = 0L),
        )
        val policy = ExecutiveLauncherPolicy(holdConfig, initialEpoch = LifecycleEpoch(1, 0L))
        assertTrue(policy.isManualHold())

        // Android phone connected on KSW BT -> AA tile shows Bluetooth ready; CP tile stays idle; manualHold stays true!
        val outAa = policy.onBluetoothReadyChanged(androidAddress = driverAa.bluetoothAddress, iphoneAddress = null)
        assertTrue("BT ready must never clear manualHold", outAa.snapshot.manualHold)
        assertTrue("BT ready must never launch a connect", outAa.effects.isEmpty())
        val aaTile = outAa.snapshot.tiles.first { it.profile.id == driverAa.id }
        val cpTile = outAa.snapshot.tiles.first { it.profile.id == driverCp.id }
        assertEquals(TileStatus.WAITING, aaTile.status)
        assertEquals(ExecutiveLauncherPolicy.bluetoothReadyLabelFor(driverAa.driverName), aaTile.statusLabel)
        assertEquals(TileStatus.IDLE, cpTile.status)

        // Wrong protocol MAC must not falsely light up the AA tile.
        val outWrongProto = policy.onBluetoothReadyChanged(androidAddress = driverCp.bluetoothAddress, iphoneAddress = driverCp.bluetoothAddress)
        assertEquals(TileStatus.IDLE, outWrongProto.snapshot.tiles.first { it.profile.id == driverAa.id }.status)
        assertEquals(ExecutiveLauncherPolicy.bluetoothReadyLabelFor(driverCp.driverName), outWrongProto.snapshot.tiles.first { it.profile.id == driverCp.id }.statusLabel)

        // Disconnect clears the cue cleanly.
        val outCleared = policy.onBluetoothReadyChanged(androidAddress = null, iphoneAddress = null)
        assertEquals(TileStatus.IDLE, outCleared.snapshot.tiles.first { it.profile.id == driverAa.id }.status)
        assertEquals(TileStatus.IDLE, outCleared.snapshot.tiles.first { it.profile.id == driverCp.id }.status)
    }

    // ------------------------------------------------------------------
    // WS-4: CarPlay disconnect classification & policy recovery rules
    // ------------------------------------------------------------------

    @Test
    fun `WS-4 classifyCarPlayDisconnectReason distinguishes user exit internal stop shutdown and transport loss`() {
        assertEquals(
            DisconnectReason.USER_DISCONNECT,
            AapService.classifyCarPlayDisconnectReason(CarPlayNativeManager.USER_EXIT, stoppedByUser = false),
        )
        assertEquals(
            DisconnectReason.USER_DISCONNECT,
            AapService.classifyCarPlayDisconnectReason("socket reset", stoppedByUser = true),
        )
        assertEquals(
            DisconnectReason.SUPERSEDED,
            AapService.classifyCarPlayDisconnectReason(CarPlayWirelessManager.EXECUTIVE_INTERNAL_STOP, stoppedByUser = false),
        )
        assertEquals(
            DisconnectReason.POWER_OR_SETTINGS_RESTART,
            AapService.classifyCarPlayDisconnectReason("wireless manager stopped", stoppedByUser = false),
        )
        assertEquals(
            DisconnectReason.TRANSIENT_TRANSPORT_LOSS,
            AapService.classifyCarPlayDisconnectReason("control connection failed (EOFException)", stoppedByUser = false),
        )
    }

    @Test
    fun `WS-4 failed recovery attempts retire then step through 2s 8s 15s backoff before manual hold`() {
        val policy = ExecutiveLauncherPolicy(baseConfig(last = driverCp), initialEpoch = LifecycleEpoch(3, 1L))
        val res = policy.tryReserveAdmission("cp:1", ProjectionProtocol.CARPLAY, driverCp.bluetoothAddress, carPlayPairingId = driverCp.carPlayPairingId, nowMs = 1_000L).reservation!!
        val tok = policy.commitReservation(res.reservationId, driverCp.bluetoothAddress, carPlayPairingId = driverCp.carPlayPairingId, nowMs = 1_100L).snapshot.committedSession!!.sessionToken

        // Drop -> schedules retry #1 (2 s).
        val drop = policy.onSessionEnded(tok, DisconnectReason.TRANSIENT_TRANSPORT_LOSS, nowMs = 10_000L)
        val s1 = drop.effects.filterIsInstance<ExecutiveLauncherPolicy.Effect.ScheduleRecovery>().single()
        assertEquals(0L, s1.delayMs)
        assertEquals(1, s1.attemptNumber)

        // Fire #1 -> fails -> retires -> schedules #2 (8 s).
        val a1 = policy.onScheduledRecoveryDue(s1.generation, 12_000L, activeCallOnUnit = false)
            .effects.filterIsInstance<ExecutiveLauncherPolicy.Effect.StartConnect>().single().attempt
        val f1 = policy.onAttemptFailed(a1.attemptId, "Timeout", 42_000L, activeCallOnUnit = false)
        assertFalse("must not give up after recovery attempt #1 fails", f1.snapshot.manualHold)
        val td1 = f1.effects.filterIsInstance<ExecutiveLauncherPolicy.Effect.TearDownAttempt>().single()
        val s2 = policy.onTeardownCompleted(td1.operationId, 42_500L, activeCallOnUnit = false)
            .effects.filterIsInstance<ExecutiveLauncherPolicy.Effect.ScheduleRecovery>().single()
        assertEquals(8_000L, s2.delayMs)
        assertEquals(2, s2.attemptNumber)

        // Fire #2 -> fails -> retires -> schedules #3 (15 s).
        val a2 = policy.onScheduledRecoveryDue(s2.generation, 50_500L, activeCallOnUnit = false)
            .effects.filterIsInstance<ExecutiveLauncherPolicy.Effect.StartConnect>().single().attempt
        val f2 = policy.onAttemptFailed(a2.attemptId, "Timeout", 80_500L, activeCallOnUnit = false)
        val td2 = f2.effects.filterIsInstance<ExecutiveLauncherPolicy.Effect.TearDownAttempt>().single()
        val s3 = policy.onTeardownCompleted(td2.operationId, 81_000L, activeCallOnUnit = false)
            .effects.filterIsInstance<ExecutiveLauncherPolicy.Effect.ScheduleRecovery>().single()
        assertEquals(15_000L, s3.delayMs)
        assertEquals(3, s3.attemptNumber)

        // Fire #3 -> fails -> exhausted -> durable manualHold!
        val a3 = policy.onScheduledRecoveryDue(s3.generation, 96_000L, activeCallOnUnit = false)
            .effects.filterIsInstance<ExecutiveLauncherPolicy.Effect.StartConnect>().single().attempt
        val f3 = policy.onAttemptFailed(a3.attemptId, "Timeout", 126_000L, activeCallOnUnit = false)
        assertTrue("exhausted 3-attempt budget must set manualHold", f3.snapshot.manualHold)
        assertTrue(f3.effects.filterIsInstance<ExecutiveLauncherPolicy.Effect.PersistConfig>().single().config.holdState.transientRecoveryUsedInEpisode)
    }

    @Test
    fun `WS-4 stability reset after 60s restores full recovery budget`() {
        val policy = ExecutiveLauncherPolicy(baseConfig(), initialEpoch = LifecycleEpoch(2, 0L))
        var res = policy.tryReserveAdmission("aa:1", ProjectionProtocol.ANDROID_AUTO, driverAa.bluetoothAddress, nowMs = 1_000L).reservation!!
        var tok = policy.commitReservation(res.reservationId, driverAa.bluetoothAddress, nowMs = 1_100L).snapshot.committedSession!!.sessionToken

        // Consume 2 recoveries quickly.
        repeat(2) { i ->
            val s = policy.onSessionEnded(tok, DisconnectReason.TRANSIENT_TRANSPORT_LOSS, nowMs = 5_000L + i * 10_000L)
                .effects.filterIsInstance<ExecutiveLauncherPolicy.Effect.ScheduleRecovery>().single()
            policy.onScheduledRecoveryDue(s.generation, nowMs = 5_000L + i * 10_000L + s.delayMs, activeCallOnUnit = false)
            res = policy.tryReserveAdmission("aa:${i + 2}", ProjectionProtocol.ANDROID_AUTO, driverAa.bluetoothAddress, nowMs = 10_000L + i * 10_000L).reservation!!
            tok = policy.commitReservation(res.reservationId, driverAa.bluetoothAddress, nowMs = 10_100L + i * 10_000L).snapshot.committedSession!!.sessionToken
        }
        assertEquals(2, policy.transientRecoveryCount())

        // Stay continuously live for >= 60 s -> counter resets to 0.
        val stable = policy.onSessionStabilityCheck(tok, nowMs = 20_100L + ExecutiveLauncherPolicy.RECOVERY_STABILITY_RESET_MS)
        assertEquals(0, policy.transientRecoveryCount())
        assertFalse(stable.effects.filterIsInstance<ExecutiveLauncherPolicy.Effect.PersistConfig>().single().config.holdState.transientRecoveryUsedInEpisode)

        // Next drop starts fresh at attempt #1 (2 s delay).
        val drop = policy.onSessionEnded(tok, DisconnectReason.TRANSIENT_TRANSPORT_LOSS, nowMs = 90_000L)
        val sched = drop.effects.filterIsInstance<ExecutiveLauncherPolicy.Effect.ScheduleRecovery>().single()
        assertEquals(1, sched.attemptNumber)
        assertEquals(0L, sched.delayMs)
    }

    @Test
    fun `WS-4 deliberate stop and active or unknown call block recovery`() {
        val policy = ExecutiveLauncherPolicy(baseConfig(), initialEpoch = LifecycleEpoch(4, 0L))
        val res = policy.tryReserveAdmission("aa:1", ProjectionProtocol.ANDROID_AUTO, driverAa.bluetoothAddress, nowMs = 1_000L).reservation!!
        val tok = policy.commitReservation(res.reservationId, driverAa.bluetoothAddress, nowMs = 1_100L).snapshot.committedSession!!.sessionToken

        val drop = policy.onSessionEnded(tok, DisconnectReason.TRANSIENT_TRANSPORT_LOSS, nowMs = 5_000L)
        val sched = drop.effects.filterIsInstance<ExecutiveLauncherPolicy.Effect.ScheduleRecovery>().single()

        // CR1-07: Tri-state call active (null = unknown) defers within bounded 3x5s window (zero StartConnect)
        // and enters durable manualHold once all 3 deferrals exhaust.
        var curSched = sched
        var tNow = 7_000L
        repeat(ExecutiveLauncherPolicy.MAX_ACTIVE_CALL_DEFERRALS) {
            val deferred = policy.onScheduledRecoveryDue(curSched.generation, nowMs = tNow, activeCallOnUnit = null)
            assertTrue(deferred.effects.none { it is ExecutiveLauncherPolicy.Effect.StartConnect })
            assertFalse(deferred.snapshot.manualHold)
            curSched = deferred.effects.filterIsInstance<ExecutiveLauncherPolicy.Effect.ScheduleRecovery>().single()
            assertEquals(ExecutiveLauncherPolicy.ACTIVE_CALL_DEFER_MS, curSched.delayMs)
            tNow += ExecutiveLauncherPolicy.ACTIVE_CALL_DEFER_MS
        }
        val blockedByCall = policy.onScheduledRecoveryDue(curSched.generation, nowMs = tNow, activeCallOnUnit = null)
        assertTrue(blockedByCall.effects.none { it is ExecutiveLauncherPolicy.Effect.StartConnect })
        assertTrue(blockedByCall.snapshot.manualHold)
        assertEquals(
            ExecutiveLauncherPolicy.AdmissionDecision.REJECT_MANUAL_HOLD,
            policy.tryReserveAdmission("aa:2-blocked", ProjectionProtocol.ANDROID_AUTO, driverAa.bluetoothAddress, nowMs = tNow + 1_000L).decision,
        )

        // Explicit manual tap clears hold and lets deliberate user disconnect test run cleanly.
        policy.onUserTapProfile(driverAa.id, nowMs = 9_500L, activeCallOnUnit = false)
        val res2 = policy.tryReserveAdmission("aa:2", ProjectionProtocol.ANDROID_AUTO, driverAa.bluetoothAddress, nowMs = 10_000L).reservation!!
        val tok2 = policy.commitReservation(res2.reservationId, driverAa.bluetoothAddress, nowMs = 10_100L).snapshot.committedSession!!.sessionToken
        val userStop = policy.onSessionEnded(tok2, DisconnectReason.USER_DISCONNECT, nowMs = 15_000L)
        assertTrue(userStop.snapshot.manualHold)
        assertTrue(userStop.effects.none { it is ExecutiveLauncherPolicy.Effect.ScheduleRecovery })
        assertTrue(userStop.effects.none { it is ExecutiveLauncherPolicy.Effect.StartConnect })
    }

    // ------------------------------------------------------------------
    // WS-1 + WS-4 Controller lifecycle (mainHandler timers & BT polling)
    // ------------------------------------------------------------------

    @Test
    fun `WS-1 WS-4 controller schedules cancels and fires recovery timers and refreshes BT ready cue`() {
        val app = RuntimeEnvironment.getApplication()
        val settings = Settings(app)
        settings.executiveLauncherEnabled = true
        val prefs = app.getSharedPreferences("exec_road_recovery_${System.nanoTime()}", Context.MODE_PRIVATE)
        val store = ExecutiveProfileStore(prefs = prefs)
        store.save(baseConfig(mode = ConnectionMode.MANUAL))

        val clock = AtomicLong(1_000L)
        val callState = AtomicReference<Boolean?>(false)
        val btState = AtomicReference<Pair<String?, String?>>(null to null)
        val aaStarts = AtomicInteger(0)

        val controller = ExecutiveLauncherController(
            context = app,
            settings = settings,
            store = store,
            clockMs = { clock.get() },
            wallClockMs = { clock.get() },
            bootCountProvider = { 5 },
            activeCallProvider = { callState.get() },
            bluetoothReadyProvider = { btState.get() },
        )
        val bridge = object : ExecutiveLauncherController.TransportBridge {
            override fun startAndroidAutoForProfile(profile: DriverProfile, attemptId: Long) {
                aaStarts.incrementAndGet()
            }
            override fun startCarPlayForProfile(profile: DriverProfile, attemptId: Long) = Unit
            override fun disconnectAndroidAuto(operationId: Long, reason: DisconnectReason) = Unit
            override fun disconnectCarPlay(operationId: Long, reason: DisconnectReason) = Unit
            override fun cancelPendingBringUp(operationId: Long, protocol: ProjectionProtocol) {
                controller.onTeardownCompleted(operationId)
            }
            override fun releasePendingReservation(operationId: Long, transportToken: String, protocol: ProjectionProtocol) {
                controller.onTeardownCompleted(operationId)
            }
        }
        controller.attachBridge(bridge)
        controller.onServiceReady()

        // BT ready poll surfaces the live cue without clearing manualHold or launching.
        btState.set(driverAa.bluetoothAddress to null)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ExecutiveLauncherController.BLUETOOTH_READY_POLL_MS + 100L))
        assertEquals(
            ExecutiveLauncherPolicy.bluetoothReadyLabelFor(driverAa.driverName),
            controller.snapshot.value.tiles.first { it.profile.id == driverAa.id }.statusLabel,
        )
        assertEquals(0, aaStarts.get())

        // Manual tap -> reserve -> commit -> transient drop -> mainHandler schedules retry at 2 s.
        controller.onUserTapProfile(driverAa.id)
        assertEquals(1, aaStarts.get())
        val res = controller.tryReserveAdmission("aa:1", ProjectionProtocol.ANDROID_AUTO, driverAa.bluetoothAddress).reservation
        assertNotNull(res)
        val tok = controller.commitReservation(res!!.reservationId, driverAa.bluetoothAddress)
        assertNotNull(tok)

        clock.addAndGet(5_000L)
        controller.onSessionEnded(tok, DisconnectReason.TRANSIENT_TRANSPORT_LOSS)
        assertEquals("retry must wait for 2 s backoff", 1, aaStarts.get())

        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(2_100L))
        assertEquals("2 s backoff timer must launch SAME_PEER_RECOVERY", 2, aaStarts.get())

        // Cancel during a subsequent backoff cancels the timer cleanly (no delayed launch).
        val res2 = controller.tryReserveAdmission("aa:2", ProjectionProtocol.ANDROID_AUTO, driverAa.bluetoothAddress).reservation!!
        val tok2 = controller.commitReservation(res2.reservationId, driverAa.bluetoothAddress)!!
        clock.addAndGet(5_000L)
        controller.onSessionEnded(tok2, DisconnectReason.TRANSIENT_TRANSPORT_LOSS)
        controller.onUserCancel()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(20_000L))
        assertEquals("cancelled recovery timer must never fire", 2, aaStarts.get())
        assertTrue(controller.snapshot.value.manualHold)

        controller.beginServiceRetirement(bridge)
        prefs.edit().clear().commit()
    }

    // ------------------------------------------------------------------
    // H-05: transientRecoveriesUsed JSON round-trip across fresh store + policy
    // ------------------------------------------------------------------

    @Test
    fun `H-05 transientRecoveriesUsed persists and restores values 1 and 2 across fresh store and policy in same epoch`() {
        val epoch = LifecycleEpoch(bootCount = 7, wakeGeneration = 3L)
        for (used in listOf(1, 2)) {
            val backing = mutableMapOf<String, String>()
            val writerStore = ExecutiveProfileStore(
                readRaw = { backing[it] },
                writeRawDurable = { k, v -> backing[k] = v; true },
            )
            writerStore.save(
                baseConfig(
                    holdState = PersistedHoldState(
                        manualHold = false,
                        holdBootCount = epoch.bootCount,
                        holdWakeGeneration = epoch.wakeGeneration,
                        transientRecoveryUsedInEpisode = false,
                        transientRecoveriesUsed = used,
                    )
                )
            )
            val rawJson = backing[ExecutiveProfileStore.KEY_CONFIG_V1]!!
            assertTrue("serialized JSON must contain transientRecoveriesUsed", rawJson.contains("\"transientRecoveriesUsed\":$used"))

            // Fresh store + fresh policy in same epoch must restore exact count (not reset to 0).
            val readerStore = ExecutiveProfileStore(
                readRaw = { backing[it] },
                writeRawDurable = { k, v -> backing[k] = v; true },
            )
            val loaded = readerStore.load()
            assertEquals(used, loaded.holdState.transientRecoveriesUsed)
            assertFalse(loaded.holdState.transientRecoveryUsedInEpisode)

            val freshPolicy = ExecutiveLauncherPolicy(loaded, initialEpoch = epoch)
            assertEquals(used, freshPolicy.transientRecoveryCount())

            // Next transient drop must continue at attempt (used + 1)/3 instead of resetting to 1/3.
            val res = freshPolicy.tryReserveAdmission("aa:1", ProjectionProtocol.ANDROID_AUTO, driverAa.bluetoothAddress, nowMs = 1_000L).reservation!!
            val tok = freshPolicy.commitReservation(res.reservationId, driverAa.bluetoothAddress, nowMs = 1_100L).snapshot.committedSession!!.sessionToken
            val drop = freshPolicy.onSessionEnded(tok, DisconnectReason.TRANSIENT_TRANSPORT_LOSS, nowMs = 5_000L)
            val sched = drop.effects.filterIsInstance<ExecutiveLauncherPolicy.Effect.ScheduleRecovery>().single()
            assertEquals(used + 1, sched.attemptNumber)
            assertEquals(ExecutiveLauncherPolicy.TRANSIENT_RECOVERY_BACKOFF_MS[used], sched.delayMs)
        }

        // Legacy JSON with only transientRecoveryUsedInEpisode=true remains fully exhausted.
        val legacyJson = """
            {"schemaVersion":1,"mode":"last_connected","holdState":{"manualHold":false,"holdBootCount":7,"holdWakeGeneration":3,"transientRecoveryUsedInEpisode":true},"profiles":[]}
        """.trimIndent()
        val legacyStore = ExecutiveProfileStore({ legacyJson }, { _, _ -> true })
        val legacyPolicy = ExecutiveLauncherPolicy(legacyStore.load(), initialEpoch = epoch)
        assertEquals(ExecutiveLauncherPolicy.MAX_TRANSIENT_RECOVERIES, legacyPolicy.transientRecoveryCount())

        // Out-of-range persisted value is clamped safely to 0..MAX_TRANSIENT_RECOVERIES.
        val clampedHighJson = """
            {"schemaVersion":1,"mode":"last_connected","holdState":{"manualHold":false,"holdBootCount":7,"holdWakeGeneration":3,"transientRecoveriesUsed":99},"profiles":[]}
        """.trimIndent()
        val clampedHigh = ExecutiveProfileStore({ clampedHighJson }, { _, _ -> true }).load()
        assertEquals(ExecutiveLauncherPolicy.MAX_TRANSIENT_RECOVERIES, clampedHigh.holdState.transientRecoveriesUsed)
    }

    // ------------------------------------------------------------------
    // H-09: early stability timer re-arm + bounded active-call deferral
    // ------------------------------------------------------------------

    @Test
    fun `H-09 early stability timer at 59_999ms re-arms and resets transientRecoveriesUsed once 60s elapses`() {
        val app = RuntimeEnvironment.getApplication()
        val settings = Settings(app)
        settings.executiveLauncherEnabled = true
        val prefs = app.getSharedPreferences("exec_stability_rearm_${System.nanoTime()}", Context.MODE_PRIVATE)
        val store = ExecutiveProfileStore(prefs = prefs)
        store.save(baseConfig(mode = ConnectionMode.MANUAL))

        val clock = AtomicLong(1_000L)
        val controller = ExecutiveLauncherController(
            context = app,
            settings = settings,
            store = store,
            clockMs = { clock.get() },
            wallClockMs = { clock.get() },
            bootCountProvider = { 9 },
            activeCallProvider = { false },
            bluetoothReadyProvider = { null to null },
        )
        val bridge = object : ExecutiveLauncherController.TransportBridge {
            override fun startAndroidAutoForProfile(profile: DriverProfile, attemptId: Long) = Unit
            override fun startCarPlayForProfile(profile: DriverProfile, attemptId: Long) = Unit
            override fun disconnectAndroidAuto(operationId: Long, reason: DisconnectReason) = Unit
            override fun disconnectCarPlay(operationId: Long, reason: DisconnectReason) = Unit
            override fun cancelPendingBringUp(operationId: Long, protocol: ProjectionProtocol) {
                controller.onTeardownCompleted(operationId)
            }
            override fun releasePendingReservation(operationId: Long, transportToken: String, protocol: ProjectionProtocol) {
                controller.onTeardownCompleted(operationId)
            }
        }
        controller.attachBridge(bridge)
        controller.onServiceReady()

        // Connect -> transient drop -> consume 1 recovery -> reconnect.
        controller.onUserTapProfile(driverAa.id)
        val r1 = controller.tryReserveAdmission("aa:1", ProjectionProtocol.ANDROID_AUTO, driverAa.bluetoothAddress).reservation!!
        val t1 = controller.commitReservation(r1.reservationId, driverAa.bluetoothAddress)!!
        clock.addAndGet(5_000L)
        controller.onSessionEnded(t1, DisconnectReason.TRANSIENT_TRANSPORT_LOSS)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(2_100L))
        val connectedAt = 8_000L
        clock.set(connectedAt)
        val r2 = controller.tryReserveAdmission("aa:2", ProjectionProtocol.ANDROID_AUTO, driverAa.bluetoothAddress).reservation!!
        assertNotNull(controller.commitReservation(r2.reservationId, driverAa.bluetoothAddress))
        assertEquals(1, controller.policy.transientRecoveryCount())

        // Simulate clock quantization: timer fires at 59_999 ms elapsed (1 ms early!).
        clock.set(connectedAt + ExecutiveLauncherPolicy.RECOVERY_STABILITY_RESET_MS - 1L)
        shadowOf(Looper.getMainLooper()).idleFor(
            Duration.ofMillis(ExecutiveLauncherPolicy.RECOVERY_STABILITY_RESET_MS + ExecutiveLauncherController.STABILITY_TIMER_MARGIN_MS)
        )
        assertEquals("at 59_999 ms counter must not reset yet", 1, controller.policy.transientRecoveryCount())

        // Advance clock past 60 s and let the re-armed timer fire -> counter resets to 0 and persists!
        clock.set(connectedAt + ExecutiveLauncherPolicy.RECOVERY_STABILITY_RESET_MS + 49L)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(60L))
        assertEquals("re-armed timer must reset transientRecoveriesUsed to 0", 0, controller.policy.transientRecoveryCount())
        assertEquals(0, store.load().holdState.transientRecoveriesUsed)

        controller.beginServiceRetirement(bridge)
        prefs.edit().clear().commit()
    }

    @Test
    fun `H-09 active call defers recovery up to 3x5s before manualHold and resumes if call ends early`() {
        // Case 1: call persists through all 3 deferrals -> enters manualHold.
        val policyExhaust = ExecutiveLauncherPolicy(baseConfig(), initialEpoch = LifecycleEpoch(6, 0L))
        val r1 = policyExhaust.tryReserveAdmission("aa:1", ProjectionProtocol.ANDROID_AUTO, driverAa.bluetoothAddress, nowMs = 1_000L).reservation!!
        val t1 = policyExhaust.commitReservation(r1.reservationId, driverAa.bluetoothAddress, nowMs = 1_100L).snapshot.committedSession!!.sessionToken
        var sched = policyExhaust.onSessionEnded(t1, DisconnectReason.TRANSIENT_TRANSPORT_LOSS, nowMs = 5_000L)
            .effects.filterIsInstance<ExecutiveLauncherPolicy.Effect.ScheduleRecovery>().single()
        var now = 7_000L
        repeat(ExecutiveLauncherPolicy.MAX_ACTIVE_CALL_DEFERRALS) { i ->
            val deferred = policyExhaust.onScheduledRecoveryDue(sched.generation, nowMs = now, activeCallOnUnit = true)
            assertFalse("must defer rather than hold on active call #${i + 1}", deferred.snapshot.manualHold)
            assertTrue(deferred.effects.none { it is ExecutiveLauncherPolicy.Effect.StartConnect })
            sched = deferred.effects.filterIsInstance<ExecutiveLauncherPolicy.Effect.ScheduleRecovery>().single()
            assertEquals(ExecutiveLauncherPolicy.ACTIVE_CALL_DEFER_MS, sched.delayMs)
            assertEquals("deferral must not consume extra recovery attempts", 1, policyExhaust.transientRecoveryCount())
            now += ExecutiveLauncherPolicy.ACTIVE_CALL_DEFER_MS
        }
        val exhausted = policyExhaust.onScheduledRecoveryDue(sched.generation, nowMs = now, activeCallOnUnit = true)
        assertTrue("exceeding 3x5s deferral window must enter manualHold", exhausted.snapshot.manualHold)
        assertTrue(exhausted.effects.none { it is ExecutiveLauncherPolicy.Effect.StartConnect })
        assertTrue(exhausted.effects.none { it is ExecutiveLauncherPolicy.Effect.ScheduleRecovery })

        // Case 2: call ends during deferral -> recovery resumes cleanly without entering manualHold.
        val policyResume = ExecutiveLauncherPolicy(baseConfig(), initialEpoch = LifecycleEpoch(6, 1L))
        val r2 = policyResume.tryReserveAdmission("aa:2", ProjectionProtocol.ANDROID_AUTO, driverAa.bluetoothAddress, nowMs = 1_000L).reservation!!
        val t2 = policyResume.commitReservation(r2.reservationId, driverAa.bluetoothAddress, nowMs = 1_100L).snapshot.committedSession!!.sessionToken
        val sInit = policyResume.onSessionEnded(t2, DisconnectReason.TRANSIENT_TRANSPORT_LOSS, nowMs = 5_000L)
            .effects.filterIsInstance<ExecutiveLauncherPolicy.Effect.ScheduleRecovery>().single()
        val sDefer = policyResume.onScheduledRecoveryDue(sInit.generation, nowMs = 7_000L, activeCallOnUnit = true)
            .effects.filterIsInstance<ExecutiveLauncherPolicy.Effect.ScheduleRecovery>().single()
        val resumed = policyResume.onScheduledRecoveryDue(sDefer.generation, nowMs = 12_000L, activeCallOnUnit = false)
        val connect = resumed.effects.filterIsInstance<ExecutiveLauncherPolicy.Effect.StartConnect>().single()
        assertEquals(AttemptTrigger.SAME_PEER_RECOVERY, connect.attempt.trigger)
        assertFalse(resumed.snapshot.manualHold)
    }

    // ------------------------------------------------------------------
    // R3-01: Opaque ZJ arrival admission (CarPlay OFF, drained IS00, idle churn)
    // ------------------------------------------------------------------

    @Test
    fun `R3-01 allowsOpaqueZjArrival unblocks enrolled AA attempts with null MAC while preserving wrong-MAC and idle-hold guards`() {
        val app = RuntimeEnvironment.getApplication()
        val settings = Settings(app)
        settings.executiveLauncherEnabled = true
        val prefs = app.getSharedPreferences("exec_opaque_zj_${System.nanoTime()}", Context.MODE_PRIVATE)
        val store = ExecutiveProfileStore(prefs = prefs)
        store.save(
            baseConfig(
                mode = ConnectionMode.MANUAL,
                holdState = PersistedHoldState(manualHold = true, holdReason = "Paused", holdBootCount = 3, holdWakeGeneration = 0L),
            )
        )

        val callState = AtomicReference<Boolean?>(false)
        val controller = ExecutiveLauncherController(
            context = app,
            settings = settings,
            store = store,
            clockMs = { 1_000L },
            wallClockMs = { 1_000L },
            bootCountProvider = { 3 },
            activeCallProvider = { callState.get() },
            bluetoothReadyProvider = { null to null },
        )
        val bridge = object : ExecutiveLauncherController.TransportBridge {
            override fun startAndroidAutoForProfile(profile: DriverProfile, attemptId: Long) = Unit
            override fun startCarPlayForProfile(profile: DriverProfile, attemptId: Long) = Unit
            override fun disconnectAndroidAuto(operationId: Long, reason: DisconnectReason) = Unit
            override fun disconnectCarPlay(operationId: Long, reason: DisconnectReason) = Unit
            override fun cancelPendingBringUp(operationId: Long, protocol: ProjectionProtocol) {
                controller.onTeardownCompleted(operationId)
            }
            override fun releasePendingReservation(operationId: Long, transportToken: String, protocol: ProjectionProtocol) {
                controller.onTeardownCompleted(operationId)
            }
        }
        controller.attachBridge(bridge)
        controller.onServiceReady()

        try {
            // 1. Idle Manual Hold with null MAC -> false regardless of shared control line (zero socket churn).
            assertFalse(controller.allowsOpaqueZjArrival(observedModuleMac = null, hasSharedControlLine = false))
            assertFalse(controller.allowsOpaqueZjArrival(observedModuleMac = null, hasSharedControlLine = true))

            // 2. Enrolled AA driver tapped -> null MAC must pass for BOTH CarPlay OFF and shared control line (drained IS00 / AA_FALLBACK_MS).
            controller.onUserTapProfile(driverAa.id)
            assertTrue(
                "Enrolled AA attempt must admit opaque ZJ when CarPlay is OFF (hasSharedControlLine=false)",
                controller.allowsOpaqueZjArrival(observedModuleMac = null, hasSharedControlLine = false),
            )
            assertTrue(
                "Enrolled AA attempt must admit opaque ZJ when IS00 was drained (hasSharedControlLine=true)",
                controller.allowsOpaqueZjArrival(observedModuleMac = null, hasSharedControlLine = true),
            )
            // 3. Wrong observed MAC during AA attempt is STILL strictly refused before WPP!
            assertFalse(
                "Wrong phone MAC must remain refused even during active AA attempt",
                controller.allowsOpaqueZjArrival(observedModuleMac = "02:99:88:77:66:55", hasSharedControlLine = true),
            )
            assertTrue(
                "Matching phone MAC during AA attempt is allowed",
                controller.allowsOpaqueZjArrival(observedModuleMac = driverAa.bluetoothAddress, hasSharedControlLine = true),
            )

            // 4. Active call vetoes opaque ZJ arrival.
            callState.set(true)
            assertFalse(controller.allowsOpaqueZjArrival(observedModuleMac = null, hasSharedControlLine = false))
            callState.set(false)

            // 5. Switching to CarPlay attempt blocks opaque ZJ arrival.
            controller.onUserTapProfile(driverCp.id)
            assertFalse(controller.allowsOpaqueZjArrival(observedModuleMac = null, hasSharedControlLine = false))
            assertFalse(controller.allowsOpaqueZjArrival(observedModuleMac = null, hasSharedControlLine = true))

            // 6. Idle auto-mode behavior: FIRST_AVAILABLE allows direct ZJ (CarPlay OFF) but holds off shared control line until IS00.
            controller.onUserCancel()
            controller.saveConnectionSettings(ConnectionMode.FIRST_AVAILABLE, null)
            // Advance lifecycle epoch to clear manualHold without starting an active attempt (FIRST_AVAILABLE has no auto target).
            controller.onVerifiedWakeOrBoot(isWakeEvent = true)
            assertFalse(
                "Idle shared control line with no IS00 must not churn speculative leases",
                controller.allowsOpaqueZjArrival(observedModuleMac = null, hasSharedControlLine = true),
            )
            assertTrue(
                "Idle direct ZJ (CarPlay OFF) in FIRST_AVAILABLE must allow enrolled AA arrival",
                controller.allowsOpaqueZjArrival(observedModuleMac = null, hasSharedControlLine = false),
            )
            // Executive OFF always passes.
            settings.executiveLauncherEnabled = false
            assertTrue(controller.allowsOpaqueZjArrival(observedModuleMac = null, hasSharedControlLine = true))
        } finally {
            settings.executiveLauncherEnabled = true
            controller.beginServiceRetirement(bridge)
            prefs.edit().clear().commit()
        }
    }

    // ------------------------------------------------------------------
    // R4-06: Pending-recovery admission fence across 2/8/15s backoffs +
    //        call-state transitions during recovery retirement
    // ------------------------------------------------------------------

    @Test
    fun `R4-06 pending recovery blocks same-peer and other-enrolled-peer final reservations across 2s 8s 15s backoffs in FIRST_AVAILABLE and PREFERRED`() {
        for (mode in listOf(ConnectionMode.FIRST_AVAILABLE, ConnectionMode.PREFERRED)) {
            val preferredId = if (mode == ConnectionMode.PREFERRED) driverCp.id else null
            val policy = ExecutiveLauncherPolicy(
                ExecutiveConfig(
                    mode = mode,
                    preferredProfileId = preferredId,
                    lastConnectedProfileId = driverCp.id,
                    lastConnectedAnchorAddress = driverCp.bluetoothAddress,
                    profiles = listOf(driverAa, driverCp),
                ),
                initialEpoch = LifecycleEpoch(10, mode.ordinal.toLong()),
            )

            // Establish initial committed CarPlay session for Bob (driverCp).
            val initRes = policy.tryReserveAdmission(
                transportToken = "cp:init",
                protocol = ProjectionProtocol.CARPLAY,
                verifiedAddress = driverCp.bluetoothAddress,
                carPlayPairingId = driverCp.carPlayPairingId,
                nowMs = 1_000L,
            ).reservation!!
            val initTok = policy.commitReservation(
                reservationId = initRes.reservationId,
                verifiedAddress = driverCp.bluetoothAddress,
                carPlayPairingId = driverCp.carPlayPairingId,
                nowMs = 1_100L,
            ).snapshot.committedSession!!.sessionToken

            // Step through all three backoff windows (2s, 8s, 15s):
            var now = 5_000L
            var sched = policy.onSessionEnded(initTok, DisconnectReason.TRANSIENT_TRANSPORT_LOSS, nowMs = now)
                .effects.filterIsInstance<ExecutiveLauncherPolicy.Effect.ScheduleRecovery>().single()

            val expectedDelays = longArrayOf(0L, 8_000L, 15_000L)
            for ((idx, expectedDelay) in expectedDelays.withIndex()) {
                assertEquals("backoff #${idx + 1} delay in $mode", expectedDelay, sched.delayMs)
                assertEquals(idx + 1, sched.attemptNumber)

                // BEFORE timer fires: when backoff > 0 ms, same iPhone must NOT bypass backoff (CR7-07 allows immediate rejoin on 0 ms try #1).
                if (expectedDelay > 0L) {
                    val earlySame = policy.tryReserveAdmission(
                        transportToken = "cp:early-$idx",
                        protocol = ProjectionProtocol.CARPLAY,
                        verifiedAddress = driverCp.bluetoothAddress,
                        carPlayPairingId = driverCp.carPlayPairingId,
                        nowMs = now + expectedDelay / 2,
                    )
                    assertEquals(
                        "same peer must NOT bypass ${expectedDelay}ms backoff in $mode",
                        ExecutiveLauncherPolicy.AdmissionDecision.REJECT_RECOVERY_PENDING,
                        earlySame.decision,
                    )
                }

                // BEFORE timer fires: other enrolled peer (AA over TCP 5288) MUST also be rejected!
                val earlyOther = policy.tryReserveAdmission(
                    transportToken = "aa-sock:early-$idx",
                    protocol = ProjectionProtocol.ANDROID_AUTO,
                    verifiedAddress = driverAa.bluetoothAddress,
                    nowMs = now + expectedDelay / 2 + 100L,
                )
                assertEquals(
                    "other enrolled peer must NOT steal projection during ${expectedDelay}ms backoff in $mode",
                    ExecutiveLauncherPolicy.AdmissionDecision.REJECT_RECOVERY_PENDING,
                    earlyOther.decision,
                )

                // Fire scheduled recovery timer -> creates SAME_PEER_RECOVERY attempt for driverCp only.
                now += expectedDelay
                val due = policy.onScheduledRecoveryDue(sched.generation, nowMs = now, activeCallOnUnit = false)
                val attempt = due.effects.filterIsInstance<ExecutiveLauncherPolicy.Effect.StartConnect>().single().attempt
                assertEquals(driverCp.id, attempt.profileId)
                assertEquals(AttemptTrigger.SAME_PEER_RECOVERY, attempt.trigger)

                // Once attempt is active: other enrolled peer STILL rejected (WRONG_TARGET).
                val otherDuringAttempt = policy.tryReserveAdmission(
                    transportToken = "aa-sock:during-$idx",
                    protocol = ProjectionProtocol.ANDROID_AUTO,
                    verifiedAddress = driverAa.bluetoothAddress,
                    nowMs = now + 50L,
                )
                assertEquals(
                    ExecutiveLauncherPolicy.AdmissionDecision.REJECT_WRONG_TARGET,
                    otherDuringAttempt.decision,
                )

                if (idx < expectedDelays.lastIndex) {
                    // Fail attempts #1 and #2 -> retire -> next backoff (8s, then 15s).
                    val failed = policy.onAttemptFailed(attempt.attemptId, "Timeout", nowMs = now + 5_000L, activeCallOnUnit = false)
                    val td = failed.effects.filterIsInstance<ExecutiveLauncherPolicy.Effect.TearDownAttempt>().single()
                    now += 5_500L
                    sched = policy.onTeardownCompleted(td.operationId, nowMs = now, activeCallOnUnit = false)
                        .effects.filterIsInstance<ExecutiveLauncherPolicy.Effect.ScheduleRecovery>().single()
                } else {
                    // On attempt #3 after timer fires: ONLY the recovery target succeeds!
                    val targetAllowed = policy.tryReserveAdmission(
                        transportToken = "cp:recovered",
                        protocol = ProjectionProtocol.CARPLAY,
                        verifiedAddress = driverCp.bluetoothAddress,
                        carPlayPairingId = driverCp.carPlayPairingId,
                        nowMs = now + 100L,
                    )
                    assertEquals(
                        "recovery target must succeed after scheduled timer fires in $mode",
                        ExecutiveLauncherPolicy.AdmissionDecision.ALLOW,
                        targetAllowed.decision,
                    )
                    assertNotNull(targetAllowed.reservation)
                    val committed = policy.commitReservation(
                        reservationId = targetAllowed.reservation!!.reservationId,
                        verifiedAddress = driverCp.bluetoothAddress,
                        carPlayPairingId = driverCp.carPlayPairingId,
                        nowMs = now + 200L,
                    )
                    assertEquals(driverCp.id, committed.snapshot.committedSession?.profileId)
                }
            }
        }
    }

    @Test
    fun `R4-06 call becoming active during recovery retirement retains recovery fence applies 3x5s deferral and resumes or holds`() {
        // Case A: call starts during recovery retirement, then ends -> recovery resumes cleanly without abandoning retries.
        val policyResume = ExecutiveLauncherPolicy(
            baseConfig(mode = ConnectionMode.FIRST_AVAILABLE, last = driverAa),
            initialEpoch = LifecycleEpoch(11, 0L),
        )
        val r1 = policyResume.tryReserveAdmission("aa-sock:1", ProjectionProtocol.ANDROID_AUTO, driverAa.bluetoothAddress, nowMs = 1_000L).reservation!!
        val t1 = policyResume.commitReservation(r1.reservationId, driverAa.bluetoothAddress, nowMs = 1_100L).snapshot.committedSession!!.sessionToken
        val s1 = policyResume.onSessionEnded(t1, DisconnectReason.TRANSIENT_TRANSPORT_LOSS, nowMs = 5_000L)
            .effects.filterIsInstance<ExecutiveLauncherPolicy.Effect.ScheduleRecovery>().single()
        val a1 = policyResume.onScheduledRecoveryDue(s1.generation, nowMs = 7_000L, activeCallOnUnit = false)
            .effects.filterIsInstance<ExecutiveLauncherPolicy.Effect.StartConnect>().single().attempt
        // Recovery attempt #1 fails while call is clear -> queues SAME_PEER_RECOVERY behind retirement.
        val f1 = policyResume.onAttemptFailed(a1.attemptId, "Timeout", nowMs = 37_000L, activeCallOnUnit = false)
        val td1 = f1.effects.filterIsInstance<ExecutiveLauncherPolicy.Effect.TearDownAttempt>().single()

        // Active call starts BEFORE onTeardownCompleted!
        val afterTdCallActive = policyResume.onTeardownCompleted(td1.operationId, nowMs = 37_500L, activeCallOnUnit = true)
        assertFalse("active call during recovery retirement must defer, not immediately hold", afterTdCallActive.snapshot.manualHold)
        val defer1 = afterTdCallActive.effects.filterIsInstance<ExecutiveLauncherPolicy.Effect.ScheduleRecovery>().single()
        assertEquals(ExecutiveLauncherPolicy.ACTIVE_CALL_DEFER_MS, defer1.delayMs)
        assertEquals(2, defer1.attemptNumber)
        assertTrue("deferral must persist updated recovery state", afterTdCallActive.effects.any { it is ExecutiveLauncherPolicy.Effect.PersistConfig })

        // Pending-recovery fence MUST remain active while deferred (blocks both peers even if call briefly clears before timer!).
        assertEquals(
            ExecutiveLauncherPolicy.AdmissionDecision.REJECT_RECOVERY_PENDING,
            policyResume.tryReserveAdmission("cp:steal", ProjectionProtocol.CARPLAY, driverCp.bluetoothAddress, carPlayPairingId = driverCp.carPlayPairingId, nowMs = 38_000L, activeCallOnUnit = false).decision,
        )

        // Call ends before deferral timer fires -> recovery attempt #2 starts cleanly!
        val resumed = policyResume.onScheduledRecoveryDue(defer1.generation, nowMs = 42_500L, activeCallOnUnit = false)
        val a2 = resumed.effects.filterIsInstance<ExecutiveLauncherPolicy.Effect.StartConnect>().single().attempt
        assertEquals(driverAa.id, a2.profileId)
        assertEquals(AttemptTrigger.SAME_PEER_RECOVERY, a2.trigger)

        // Case B: call starts during recovery retirement and persists through all 3x5s deferrals -> durable manualHold!
        val policyExhaust = ExecutiveLauncherPolicy(
            baseConfig(mode = ConnectionMode.FIRST_AVAILABLE, last = driverAa),
            initialEpoch = LifecycleEpoch(11, 1L),
        )
        val r2 = policyExhaust.tryReserveAdmission("aa-sock:10", ProjectionProtocol.ANDROID_AUTO, driverAa.bluetoothAddress, nowMs = 1_000L).reservation!!
        val t2 = policyExhaust.commitReservation(r2.reservationId, driverAa.bluetoothAddress, nowMs = 1_100L).snapshot.committedSession!!.sessionToken
        val s2 = policyExhaust.onSessionEnded(t2, DisconnectReason.TRANSIENT_TRANSPORT_LOSS, nowMs = 5_000L)
            .effects.filterIsInstance<ExecutiveLauncherPolicy.Effect.ScheduleRecovery>().single()
        val att1 = policyExhaust.onScheduledRecoveryDue(s2.generation, nowMs = 7_000L, activeCallOnUnit = false)
            .effects.filterIsInstance<ExecutiveLauncherPolicy.Effect.StartConnect>().single().attempt
        val fail1 = policyExhaust.onAttemptFailed(att1.attemptId, "Timeout", nowMs = 37_000L, activeCallOnUnit = false)
        val tdExhaust = fail1.effects.filterIsInstance<ExecutiveLauncherPolicy.Effect.TearDownAttempt>().single()

        var deferSched = policyExhaust.onTeardownCompleted(tdExhaust.operationId, nowMs = 37_500L, activeCallOnUnit = true)
            .effects.filterIsInstance<ExecutiveLauncherPolicy.Effect.ScheduleRecovery>().single()
        var now = 42_500L
        // 2 more deferrals (total 3 x 5s) before exhausting.
        repeat(ExecutiveLauncherPolicy.MAX_ACTIVE_CALL_DEFERRALS - 1) {
            val next = policyExhaust.onScheduledRecoveryDue(deferSched.generation, nowMs = now, activeCallOnUnit = true)
            assertFalse(next.snapshot.manualHold)
            deferSched = next.effects.filterIsInstance<ExecutiveLauncherPolicy.Effect.ScheduleRecovery>().single()
            assertEquals(ExecutiveLauncherPolicy.ACTIVE_CALL_DEFER_MS, deferSched.delayMs)
            now += ExecutiveLauncherPolicy.ACTIVE_CALL_DEFER_MS
        }
        val held = policyExhaust.onScheduledRecoveryDue(deferSched.generation, nowMs = now, activeCallOnUnit = true)
        assertTrue("exhausted 3x5s active-call deferral must enter durable manualHold", held.snapshot.manualHold)
        assertTrue(held.effects.any { it is ExecutiveLauncherPolicy.Effect.PersistConfig && it.config.holdState.manualHold })
    }

    @Test
    fun `R4-06 call becoming unknown during recovery retirement enters durable manualHold instead of abandoning retries`() {
        val policy = ExecutiveLauncherPolicy(
            baseConfig(mode = ConnectionMode.FIRST_AVAILABLE, last = driverAa),
            initialEpoch = LifecycleEpoch(12, 0L),
        )
        val r1 = policy.tryReserveAdmission("aa-sock:1", ProjectionProtocol.ANDROID_AUTO, driverAa.bluetoothAddress, nowMs = 1_000L).reservation!!
        val t1 = policy.commitReservation(r1.reservationId, driverAa.bluetoothAddress, nowMs = 1_100L).snapshot.committedSession!!.sessionToken
        val s1 = policy.onSessionEnded(t1, DisconnectReason.TRANSIENT_TRANSPORT_LOSS, nowMs = 5_000L)
            .effects.filterIsInstance<ExecutiveLauncherPolicy.Effect.ScheduleRecovery>().single()
        val a1 = policy.onScheduledRecoveryDue(s1.generation, nowMs = 7_000L, activeCallOnUnit = false)
            .effects.filterIsInstance<ExecutiveLauncherPolicy.Effect.StartConnect>().single().attempt
        val f1 = policy.onAttemptFailed(a1.attemptId, "Timeout", nowMs = 37_000L, activeCallOnUnit = false)
        val td1 = f1.effects.filterIsInstance<ExecutiveLauncherPolicy.Effect.TearDownAttempt>().single()

        // CR1-07: Call status becomes unknown (null) before onTeardownCompleted -> defers 3x5s (zero StartConnect),
        // then enters durable manualHold once exhausted!
        val d1 = policy.onTeardownCompleted(td1.operationId, nowMs = 37_500L, activeCallOnUnit = null)
        assertFalse("1st unknown deferral must not arm manualHold yet", d1.snapshot.manualHold)
        assertTrue(d1.effects.none { it is ExecutiveLauncherPolicy.Effect.StartConnect })
        var deferSched = d1.effects.filterIsInstance<ExecutiveLauncherPolicy.Effect.ScheduleRecovery>().single()
        assertEquals(ExecutiveLauncherPolicy.ACTIVE_CALL_DEFER_MS, deferSched.delayMs)
        var t = 42_500L
        repeat(ExecutiveLauncherPolicy.MAX_ACTIVE_CALL_DEFERRALS - 1) {
            val next = policy.onScheduledRecoveryDue(deferSched.generation, nowMs = t, activeCallOnUnit = null)
            assertFalse(next.snapshot.manualHold)
            assertTrue(next.effects.none { it is ExecutiveLauncherPolicy.Effect.StartConnect })
            deferSched = next.effects.filterIsInstance<ExecutiveLauncherPolicy.Effect.ScheduleRecovery>().single()
            assertEquals(ExecutiveLauncherPolicy.ACTIVE_CALL_DEFER_MS, deferSched.delayMs)
            t += ExecutiveLauncherPolicy.ACTIVE_CALL_DEFER_MS
        }
        val afterTdUnknown = policy.onScheduledRecoveryDue(deferSched.generation, nowMs = t, activeCallOnUnit = null)
        assertTrue("exhausted unknown-call deferral MUST arm manualHold", afterTdUnknown.snapshot.manualHold)
        assertEquals("Call status unavailable", afterTdUnknown.snapshot.holdReason)
        val persisted = afterTdUnknown.effects.filterIsInstance<ExecutiveLauncherPolicy.Effect.PersistConfig>().single().config
        assertTrue("manualHold must be durably persisted", persisted.holdState.manualHold)
        assertEquals(
            "manualHold must block unsolicited reservations after unknown-call recovery retirement",
            ExecutiveLauncherPolicy.AdmissionDecision.REJECT_MANUAL_HOLD,
            policy.tryReserveAdmission("cp:late", ProjectionProtocol.CARPLAY, driverCp.bluetoothAddress, carPlayPairingId = driverCp.carPlayPairingId, nowMs = t + 500L, activeCallOnUnit = false).decision,
        )
    }
}
