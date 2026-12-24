package com.andrerinas.openheadunit.aap

import android.app.Application
import android.content.Context
import android.os.Build
import android.os.Looper
import android.provider.Settings as AndroidSettings
import com.andrerinas.openheadunit.App
import com.andrerinas.openheadunit.AppComponent
import com.andrerinas.openheadunit.connection.CommManager
import com.andrerinas.openheadunit.connection.carplaynative.ksw.KswBluetoothLine
import com.andrerinas.openheadunit.connection.carplaynative.ksw.KswCallBack
import com.andrerinas.openheadunit.connection.carplaynative.ksw.KswCallCover
import com.andrerinas.openheadunit.connection.carplaynative.ksw.KswCallRelease
import com.andrerinas.openheadunit.connection.carplaynative.ksw.KswCallRetirementToken
import com.andrerinas.openheadunit.connection.carplaynative.ksw.KswSession
import com.andrerinas.openheadunit.connection.carplaynative.ksw.KswStatus
import com.andrerinas.openheadunit.connection.carplaynative.wireless.CarPlayWirelessManager
import com.andrerinas.openheadunit.connection.wifi.WifiLauncherManager
import com.andrerinas.openheadunit.connection.wifi.WifiLauncherSharedServices
import com.andrerinas.openheadunit.connection.wifi.modes.WifiLauncherNative
import com.andrerinas.openheadunit.connection.wifi.modes.nativeaa.NativeAaHandshakeManager
import com.andrerinas.openheadunit.executive.ConnectionMode
import com.andrerinas.openheadunit.executive.DisconnectReason
import com.andrerinas.openheadunit.executive.DriverProfile
import com.andrerinas.openheadunit.executive.EnrollmentState
import com.andrerinas.openheadunit.executive.ExecutiveConfig
import com.andrerinas.openheadunit.executive.ExecutiveLauncherController
import com.andrerinas.openheadunit.executive.ExecutiveLauncherPolicy
import com.andrerinas.openheadunit.executive.ExecutiveProfileStore
import com.andrerinas.openheadunit.executive.ProjectionProtocol
import com.andrerinas.openheadunit.utils.Settings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.CALLS_REAL_METHODS
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Deterministic regression tests for Claude Round 3 adversarial audit findings (CR3-01..CR3-04).
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [Build.VERSION_CODES.Q])
class ClaudeR3AuditRemediationTest {

    private val app: Application = RuntimeEnvironment.getApplication()
    private lateinit var savedWriter: (String, ByteArray) -> Boolean
    private lateinit var savedStartingCheck: () -> Boolean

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
        savedWriter = KswBluetoothLine.writer
        savedStartingCheck = KswBluetoothLine.startingCheck
        KswStatus.resetCallStatusForTest()
        KswStatus.isKswBuildOverrideForTest = true
        app.getSharedPreferences("carplay_ksw", Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences("executive_launcher_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @After
    fun tearDown() {
        KswBluetoothLine.writer = savedWriter
        KswBluetoothLine.startingCheck = savedStartingCheck
        KswStatus.resetCallStatusForTest()
    }

    private fun makeHost(
        arriving: AtomicBoolean = AtomicBoolean(false),
        busy: AtomicBoolean = AtomicBoolean(false),
    ): KswCallBack.Host = object : KswCallBack.Host {
        override fun busy(): Boolean = busy.get()
        override fun isBusyReadOnly(): Boolean = busy.get()
        override fun live(): KswSession? = null
        override fun sessionPhone(): String? = null
        override fun stopped(): Boolean = true
        override fun stoppedByUser(): Boolean = true
        override fun arriving(): Boolean = arriving.get()
        override fun mayStartAndroidAuto(): Boolean = false
        override fun onOtherPhone(): Boolean = false
        override fun androidAutoUp(): Boolean = true
        override fun onAndroidAutoDown(): Boolean = false
    }

    private fun awaitCondition(timeoutMs: Long = 2_000L, predicate: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            if (predicate()) return true
            Thread.sleep(5)
        }
        shadowOf(Looper.getMainLooper()).idle()
        return predicate()
    }

    private data class LoggedBoot(
        val name: String,
        val attemptStartMs: Long,
        val socketMadeMs: Long,
        val restartTimesMs: List<Long>,
    )

    // --- CR3-01: All four logged cold boots + linked-then-restart + stuck-link + not-sent ---

    @Test
    fun `cr3_01 all four logged boots dial target phone first with at least 20s window in LAST_CONNECTED and PREFERRED_WITH_FALLBACK`() {
        AndroidSettings.System.putInt(app.contentResolver, KswCallCover.CALLING, 0)
        AndroidSettings.System.putInt(app.contentResolver, KswCallRelease.ON_PHONE, 0)
        KswStatus.setCallStatusOverrideForTest(KswStatus.VendorCallState.CLEAR)
        KswBluetoothLine.startingCheck = { false }

        val boots = listOf(
            LoggedBoot("post-deploy", 25_400L, 7_800L, listOf(46_100L, 47_100L)),
            LoggedBoot("bt_fight", 23_700L, 10_500L, listOf(42_500L)),
            LoggedBoot("cold_boot", 23_800L, 8_700L, listOf(42_000L, 43_000L)),
            LoggedBoot("cold_boot2", 21_600L, 8_700L, listOf(42_000L)),
        )

        val settings = Settings(app)
        settings.executiveLauncherEnabled = true
        var bootCounter = 200

        for (boot in boots) {
            for (mode in listOf(ConnectionMode.LAST_CONNECTED, ConnectionMode.PREFERRED_WITH_FALLBACK)) {
                val expectedDriver = if (mode == ConnectionMode.LAST_CONNECTED) driverAa else driverCp
                val expectedCmd = if (expectedDriver.id == driverAa.id) "AT#CC02AA00000001" else "AT#CC02BB00000002"

                val store = ExecutiveProfileStore(
                    prefs = app.getSharedPreferences("cr3_01_${boot.name}_${mode.name}", Context.MODE_PRIVATE)
                        .also { it.edit().clear().commit() },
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

                val now = AtomicLong(boot.attemptStartMs)
                val socketMtime = AtomicLong(boot.socketMadeMs)
                val dials = CopyOnWriteArrayList<Pair<Long, String>>()
                KswBluetoothLine.writer = { _, bytes ->
                    dials += now.get() to String(bytes).trim()
                    true
                }

                val cb = KswCallBack(app, makeHost())
                cb.socketMadeAtProviderForTest = { socketMtime.get() }
                cb.wallClockMsForTest = { now.get() }
                cb.lookForTest(now.get())

                val controller = ExecutiveLauncherController(
                    context = app,
                    settings = settings,
                    store = store,
                    clockMs = { now.get() },
                    bootCountProvider = { ++bootCounter },
                    activeCallProvider = { false },
                )

                val tokens = HashMap<Long, KswCallRetirementToken>()
                controller.attachBridge(object : ExecutiveLauncherController.TransportBridge {
                    override fun startAndroidAutoForProfile(profile: DriverProfile, attemptId: Long) {
                        val tok = KswCallRetirementToken(attemptId)
                        tokens[attemptId] = tok
                        val queued = cb.callAddress(
                            rawAddress = profile.bluetoothAddress!!,
                            iphone = false,
                            retirement = tok,
                            automatic = true,
                            onRestartRetryQueued = { controller.onAutomaticAttemptDialQueued(attemptId) },
                            done = { _ -> controller.onAutomaticAttemptDialSent(attemptId) },
                        )
                        if (queued) controller.onAutomaticAttemptDialQueued(attemptId)
                    }
                    override fun startCarPlayForProfile(profile: DriverProfile, attemptId: Long) {
                        val tok = KswCallRetirementToken(attemptId)
                        tokens[attemptId] = tok
                        val queued = cb.callAddress(
                            rawAddress = profile.bluetoothAddress!!,
                            iphone = true,
                            retirement = tok,
                            automatic = true,
                            onRestartRetryQueued = { controller.onAutomaticAttemptDialQueued(attemptId) },
                            done = { _ -> controller.onAutomaticAttemptDialSent(attemptId) },
                        )
                        if (queued) controller.onAutomaticAttemptDialQueued(attemptId)
                    }
                    override fun disconnectAndroidAuto(operationId: Long, reason: DisconnectReason) {}
                    override fun disconnectCarPlay(operationId: Long, reason: DisconnectReason) {}
                    override fun cancelPendingBringUp(operationId: Long, protocol: ProjectionProtocol) {
                        tokens.values.forEach { cb.retireCall(it) }
                        controller.onTeardownCompleted(operationId)
                    }
                    override fun releasePendingReservation(operationId: Long, transportToken: String, protocol: ProjectionProtocol) {
                        controller.onTeardownCompleted(operationId)
                    }
                })
                controller.onServiceReady()
                shadowOf(Looper.getMainLooper()).idle()

                val firstAttemptId = controller.snapshot.value.activeAttempt?.attemptId
                assertNotNull("${boot.name}/$mode must start initial attempt", firstAttemptId)
                assertEquals(expectedDriver.id, controller.snapshot.value.activeAttempt?.profileId)

                var firstDialAtMs: Long? = null
                var lastTargetDialAtMs: Long? = null
                var attemptEndedAtMs: Long? = null
                var appliedRestarts = 0

                // Step clock and call look() once per second through cap + margin
                val endMs = boot.attemptStartMs + 130_000L
                while (now.get() < endMs) {
                    now.addAndGet(1_000L)
                    while (appliedRestarts < boot.restartTimesMs.size && now.get() >= boot.restartTimesMs[appliedRestarts]) {
                        socketMtime.set(boot.restartTimesMs[appliedRestarts])
                        appliedRestarts++
                    }
                    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1_000L))
                    cb.lookForTest(now.get())

                    val curAttempt = controller.snapshot.value.activeAttempt
                    if (firstDialAtMs == null && dials.isNotEmpty()) {
                        firstDialAtMs = dials[0].first
                        assertEquals(
                            "${boot.name}/$mode must dial the attempt's own phone first",
                            expectedCmd,
                            dials[0].second,
                        )
                    }
                    val targetDials = dials.filter { it.second == expectedCmd }
                    if (targetDials.isNotEmpty() && curAttempt?.attemptId == firstAttemptId) {
                        lastTargetDialAtMs = targetDials.last().first
                    }
                    if (attemptEndedAtMs == null && curAttempt?.attemptId != firstAttemptId) {
                        attemptEndedAtMs = now.get()
                        break
                    }
                }

                assertNotNull(
                    "${boot.name}/$mode expired without ever dialling ${expectedDriver.driverName}!",
                    firstDialAtMs,
                )
                assertNotNull("${boot.name}/$mode must have recorded target dial while attempt active", lastTargetDialAtMs)
                assertNotNull("${boot.name}/$mode attempt must eventually expire", attemptEndedAtMs)
                val windowAfterDialMs = attemptEndedAtMs!! - lastTargetDialAtMs!!
                assertTrue(
                    "${boot.name}/$mode left only ${windowAfterDialMs}ms after dial at ${lastTargetDialAtMs}ms (need >= 20000ms)",
                    windowAfterDialMs >= 20_000L,
                )
                cb.stop()
            }
        }
    }

    @Test
    fun `cr3_01 phone linked 40-46s then restart and stuck linked phone on cold boot each get 1 dial inside cap`() {
        AndroidSettings.System.putInt(app.contentResolver, KswCallCover.CALLING, 0)
        KswStatus.setCallStatusOverrideForTest(KswStatus.VendorCallState.CLEAR)
        KswBluetoothLine.startingCheck = { false }
        val settings = Settings(app)
        settings.executiveLauncherEnabled = true

        fun runColdBootLinkedScenario(name: String, hfpLinkedFn: (Long) -> Boolean, restartAtMs: Long?): List<Pair<Long, String>> {
            val store = ExecutiveProfileStore(
                prefs = app.getSharedPreferences("cr3_01_$name", Context.MODE_PRIVATE).also { it.edit().clear().commit() },
            )
            store.save(
                ExecutiveConfig(
                    mode = ConnectionMode.LAST_CONNECTED,
                    lastConnectedProfileId = driverAa.id,
                    lastConnectedAnchorAddress = driverAa.bluetoothAddress,
                    profiles = listOf(driverAa),
                )
            )
            val now = AtomicLong(25_400L)
            val socketMtime = AtomicLong(7_800L)
            val dials = CopyOnWriteArrayList<Pair<Long, String>>()
            KswBluetoothLine.writer = { _, bytes ->
                dials += now.get() to String(bytes).trim()
                true
            }
            val cb = KswCallBack(app, makeHost())
            cb.socketMadeAtProviderForTest = { socketMtime.get() }
            cb.wallClockMsForTest = { now.get() }
            cb.lookForTest(now.get())
            val ctrl = ExecutiveLauncherController(
                context = app, settings = settings, store = store,
                clockMs = { now.get() }, bootCountProvider = { name.hashCode() and 0x7FFF }, activeCallProvider = { false },
            )
            var token: KswCallRetirementToken? = null
            ctrl.attachBridge(object : ExecutiveLauncherController.TransportBridge {
                override fun startAndroidAutoForProfile(profile: DriverProfile, attemptId: Long) {
                    token = KswCallRetirementToken(attemptId)
                    val q = cb.callAddress(
                        rawAddress = profile.bluetoothAddress!!,
                        iphone = false,
                        retirement = token,
                        automatic = true,
                        onRestartRetryQueued = { ctrl.onAutomaticAttemptDialQueued(attemptId) },
                        done = { _ -> ctrl.onAutomaticAttemptDialSent(attemptId) },
                    )
                    if (q) ctrl.onAutomaticAttemptDialQueued(attemptId)
                }
                override fun startCarPlayForProfile(profile: DriverProfile, attemptId: Long) {}
                override fun disconnectAndroidAuto(operationId: Long, reason: DisconnectReason) {}
                override fun disconnectCarPlay(operationId: Long, reason: DisconnectReason) {}
                override fun cancelPendingBringUp(operationId: Long, protocol: ProjectionProtocol) {
                    token?.let { cb.retireCall(it) }
                    ctrl.onTeardownCompleted(operationId)
                }
                override fun releasePendingReservation(operationId: Long, transportToken: String, protocol: ProjectionProtocol) {}
            })
            ctrl.onServiceReady()
            shadowOf(Looper.getMainLooper()).idle()
            var restarted = false
            while (now.get() < 120_000L && ctrl.snapshot.value.activeAttempt != null) {
                now.addAndGet(1_000L)
                AndroidSettings.System.putInt(app.contentResolver, KswCallRelease.ON_PHONE, if (hfpLinkedFn(now.get())) 1 else 0)
                if (restartAtMs != null && !restarted && now.get() >= restartAtMs) {
                    socketMtime.set(restartAtMs)
                    restarted = true
                }
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1_000L))
                cb.lookForTest(now.get())
            }
            cb.stop()
            return dials.toList()
        }

        // Case A: Phone linked 40..46s, then dropped by restart at 46.1s -> 1 dial after quiet window (~82s)
        val linkedThenRestart = runColdBootLinkedScenario(
            name = "linked_then_restart",
            hfpLinkedFn = { t -> t in 40_000L..46_000L },
            restartAtMs = 46_100L,
        )
        assertEquals("Phone linked 40-46s then dropped by restart must get 1 dial", 1, linkedThenRestart.size)
        assertEquals("AT#CC02AA00000001", linkedThenRestart[0].second)

        // Case B: Phone linked throughout cold boot (stuck) -> 1 stuck-link dial inside 90s cap (~83s)
        val stuckLinked = runColdBootLinkedScenario(
            name = "stuck_linked",
            hfpLinkedFn = { true },
            restartAtMs = null,
        )
        assertEquals("Stuck linked phone on cold boot must get 1 recovery dial inside cap", 1, stuckLinked.size)
        assertEquals("AT#CC02AA00000001", stuckLinked[0].second)
    }

    // --- CR3-02: Call or brief unknown at dial time defers within cap; cap expiry preserves auto retry ---

    @Test
    fun `cr3_02 call or brief unknown at dial time defers and dials when clear, cap expiry retries after call, manual tap still dropped`() {
        AndroidSettings.System.putInt(app.contentResolver, KswCallCover.CALLING, 0)
        AndroidSettings.System.putInt(app.contentResolver, KswCallRelease.ON_PHONE, 0)
        KswBluetoothLine.startingCheck = { false }
        val settings = Settings(app)
        settings.executiveLauncherEnabled = true

        // A. One-check unknown at 43s -> 0 bytes while unknown, 1 dial at 44s!
        // B. Active call 40..60s -> 0 bytes during call, 1 dial at 61s!
        for ((label, blockedRange, expectedDialMinMs, isUnknown) in listOf(
            Quad("brief_unknown_43s", 43_000L..43_000L, 44_000L, true),
            Quad("call_40_to_60s", 40_000L..60_000L, 61_000L, false),
        )) {
            val store = ExecutiveProfileStore(
                prefs = app.getSharedPreferences("cr3_02_$label", Context.MODE_PRIVATE).also { it.edit().clear().commit() },
            )
            store.save(
                ExecutiveConfig(
                    mode = ConnectionMode.LAST_CONNECTED,
                    lastConnectedProfileId = driverAa.id,
                    lastConnectedAnchorAddress = driverAa.bluetoothAddress,
                    profiles = listOf(driverAa),
                )
            )
            val now = AtomicLong(25_000L)
            val dials = CopyOnWriteArrayList<Pair<Long, String>>()
            KswBluetoothLine.writer = { _, bytes ->
                dials += now.get() to String(bytes).trim()
                true
            }
            val cb = KswCallBack(app, makeHost())
            cb.socketMadeAtProviderForTest = { 7_800L } // quietUntil = 42.8s
            cb.wallClockMsForTest = { now.get() }
            cb.lookForTest(now.get())
            val ctrl = ExecutiveLauncherController(
                context = app, settings = settings, store = store,
                clockMs = { now.get() }, bootCountProvider = { label.hashCode() and 0x7FFF }, activeCallProvider = { false },
            )
            var tok: KswCallRetirementToken? = null
            ctrl.attachBridge(object : ExecutiveLauncherController.TransportBridge {
                override fun startAndroidAutoForProfile(profile: DriverProfile, attemptId: Long) {
                    tok = KswCallRetirementToken(attemptId)
                    val q = cb.callAddress(
                        rawAddress = profile.bluetoothAddress!!,
                        iphone = false,
                        retirement = tok,
                        automatic = true,
                        onRestartRetryQueued = { ctrl.onAutomaticAttemptDialQueued(attemptId) },
                        done = { _ -> ctrl.onAutomaticAttemptDialSent(attemptId) },
                    )
                    if (q) ctrl.onAutomaticAttemptDialQueued(attemptId)
                }
                override fun startCarPlayForProfile(profile: DriverProfile, attemptId: Long) {}
                override fun disconnectAndroidAuto(operationId: Long, reason: DisconnectReason) {}
                override fun disconnectCarPlay(operationId: Long, reason: DisconnectReason) {}
                override fun cancelPendingBringUp(operationId: Long, protocol: ProjectionProtocol) {
                    tok?.let { cb.retireCall(it) }
                    ctrl.onTeardownCompleted(operationId)
                }
                override fun releasePendingReservation(operationId: Long, transportToken: String, protocol: ProjectionProtocol) {}
            })
            ctrl.onServiceReady()
            shadowOf(Looper.getMainLooper()).idle()

            while (now.get() < 75_000L) {
                now.addAndGet(1_000L)
                val blocked = now.get() in blockedRange
                if (blocked) {
                    KswStatus.setCallStatusOverrideForTest(
                        if (isUnknown) KswStatus.VendorCallState.UNKNOWN_OR_STALE else KswStatus.VendorCallState.ACTIVE
                    )
                } else {
                    KswStatus.setCallStatusOverrideForTest(KswStatus.VendorCallState.CLEAR)
                }
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1_000L))
                cb.lookForTest(now.get())
                if (blocked) {
                    assertEquals("$label must write 0 bytes while blocked at ${now.get()}ms", 0, dials.size)
                }
            }
            assertEquals("$label must dial once after call/unknown clears", 1, dials.size)
            assertTrue("$label dialed too early (${dials[0].first}ms)", dials[0].first >= expectedDialMinMs)
            cb.stop()
        }

        // C. Call active or unknown past the 90s cap -> 0 bytes, torn down, needsAutoEvaluation=true,
        // fallback NOT exhausted, and 1 new attempt starts on 2s poll once call clears!
        for (blockedCallVal in listOf<Boolean?>(true, null)) {
            val store = ExecutiveProfileStore(
                prefs = app.getSharedPreferences("cr3_02_cap_$blockedCallVal", Context.MODE_PRIVATE)
                    .also { it.edit().clear().commit() },
            )
            store.save(
                ExecutiveConfig(
                    mode = ConnectionMode.PREFERRED_WITH_FALLBACK,
                    preferredProfileId = driverCp.id,
                    profiles = listOf(driverAa, driverCp),
                )
            )
            val now = AtomicLong(25_000L)
            val callState = AtomicReference<Boolean?>(false)
            val dials = CopyOnWriteArrayList<String>()
            KswBluetoothLine.writer = { _, bytes ->
                dials += String(bytes).trim()
                true
            }
            val cb = KswCallBack(app, makeHost())
            cb.socketMadeAtProviderForTest = { 7_800L }
            cb.wallClockMsForTest = { now.get() }
            cb.lookForTest(now.get())

            val ctrl = ExecutiveLauncherController(
                context = app, settings = settings, store = store,
                clockMs = { now.get() },
                bootCountProvider = { if (blockedCallVal == true) 301 else 302 },
                activeCallProvider = { callState.get() },
            )
            val starts = CopyOnWriteArrayList<String>()
            val teardowns = AtomicInteger(0)
            var tok: KswCallRetirementToken? = null
            ctrl.attachBridge(object : ExecutiveLauncherController.TransportBridge {
                override fun startAndroidAutoForProfile(profile: DriverProfile, attemptId: Long) {
                    starts += profile.id
                }
                override fun startCarPlayForProfile(profile: DriverProfile, attemptId: Long) {
                    starts += profile.id
                    tok = KswCallRetirementToken(attemptId)
                    val q = cb.callAddress(
                        rawAddress = profile.bluetoothAddress!!,
                        iphone = true,
                        retirement = tok,
                        automatic = true,
                        onRestartRetryQueued = { ctrl.onAutomaticAttemptDialQueued(attemptId) },
                        done = { _ -> ctrl.onAutomaticAttemptDialSent(attemptId) },
                    )
                    if (q) ctrl.onAutomaticAttemptDialQueued(attemptId)
                }
                override fun disconnectAndroidAuto(operationId: Long, reason: DisconnectReason) {}
                override fun disconnectCarPlay(operationId: Long, reason: DisconnectReason) {}
                override fun cancelPendingBringUp(operationId: Long, protocol: ProjectionProtocol) {
                    teardowns.incrementAndGet()
                    tok?.let { cb.retireCall(it) }
                    ctrl.onTeardownCompleted(operationId)
                }
                override fun releasePendingReservation(operationId: Long, transportToken: String, protocol: ProjectionProtocol) {}
            })
            ctrl.onServiceReady()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(listOf(driverCp.id), starts.toList())

            // Call becomes active/unknown before dial and outlasts the entire 120s cap (CR7-03)!
            callState.set(blockedCallVal)
            KswStatus.setCallStatusOverrideForTest(
                if (blockedCallVal == true) KswStatus.VendorCallState.ACTIVE else KswStatus.VendorCallState.UNKNOWN_OR_STALE
            )
            while (now.get() < 150_000L) {
                now.addAndGet(1_000L)
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1_000L))
                cb.lookForTest(now.get())
            }
            assertEquals("Zero UART bytes while call=$blockedCallVal outlasts cap", 0, dials.size)
            assertEquals("Attempt must have been torn down at cap", 1, teardowns.get())
            assertNull("Attempt must be cleared after cap teardown", ctrl.snapshot.value.activeAttempt)
            assertTrue("needsAutoEvaluation must be true after call-blocked cap expiry", ctrl.policy.needsAutoEvaluation())
            assertFalse(
                "Fallback must NOT be marked exhausted when cap expired during call=$blockedCallVal",
                ctrl.policy.currentConfig().holdState.fallbackExhaustedInEpoch,
            )

            // Call clears -> 2s poll starts ONE new preferred attempt!
            callState.set(false)
            KswStatus.setCallStatusOverrideForTest(KswStatus.VendorCallState.CLEAR)
            now.addAndGet(ExecutiveLauncherController.BLUETOOTH_READY_POLL_MS)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ExecutiveLauncherController.BLUETOOTH_READY_POLL_MS))
            assertEquals("Poll must start 1 new attempt for Preferred after call clears", listOf(driverCp.id, driverCp.id), starts.toList())
            cb.stop()
        }

        // D. Manual tap blocked by active call -> dropped and answered false ONCE (0 bytes, NOT requeued)
        KswStatus.setCallStatusOverrideForTest(KswStatus.VendorCallState.ACTIVE)
        val manualWritten = CopyOnWriteArrayList<String>()
        KswBluetoothLine.writer = { _, bytes ->
            manualWritten += String(bytes)
            true
        }
        val cbManual = KswCallBack(app, makeHost())
        val manualAnswers = CopyOnWriteArrayList<Boolean>()
        val manualTok = KswCallRetirementToken(999L)
        assertTrue(
            cbManual.callAddress(driverAa.bluetoothAddress!!, iphone = false, retirement = manualTok, automatic = false) { went ->
                manualAnswers += went
            }
        )
        cbManual.callForButton(50_000L)
        assertEquals("Manual tap blocked by active call must be answered false once", listOf(false), manualAnswers.toList())
        assertEquals(0, manualWritten.size)
        // Call clears -> manual tap was NOT requeued so still 0 writes!
        KswStatus.setCallStatusOverrideForTest(KswStatus.VendorCallState.CLEAR)
        cbManual.callForButton(55_000L)
        assertEquals("Dropped manual tap must stay dropped after call clears", 0, manualWritten.size)
        cbManual.stop()
    }

    // --- CR3-04: Real AapService queued/sent reports (AA + CarPlay), warm-start single retry, alternating recovery ---

    @Test
    fun `cr3_04a real AapService bridge reports queued and sent for AA and CarPlay`() {
        AndroidSettings.System.putInt(app.contentResolver, KswCallCover.CALLING, 0)
        AndroidSettings.System.putInt(app.contentResolver, KswCallRelease.ON_PHONE, 0)
        KswStatus.setCallStatusOverrideForTest(KswStatus.VendorCallState.CLEAR)
        KswBluetoothLine.startingCheck = { false }
        val settings = Settings(app)
        settings.executiveLauncherEnabled = true

        val scope = CoroutineScope(Dispatchers.Unconfined + SupervisorJob())
        try {
            for (driver in listOf(driverAa, driverCp)) {
                val store = ExecutiveProfileStore(
                    prefs = app.getSharedPreferences("cr3_04_bridge_${driver.protocol}", Context.MODE_PRIVATE)
                        .also { it.edit().clear().commit() },
                )
                store.save(
                    ExecutiveConfig(
                        mode = ConnectionMode.LAST_CONNECTED,
                        lastConnectedProfileId = driver.id,
                        lastConnectedAnchorAddress = driver.bluetoothAddress,
                        profiles = listOf(driver),
                    )
                )
                val now = AtomicLong(25_000L)
                val controller = ExecutiveLauncherController(
                    context = app, settings = settings, store = store,
                    clockMs = { now.get() }, bootCountProvider = { 400 + driver.protocol.ordinal }, activeCallProvider = { false },
                )

                val dials = CopyOnWriteArrayList<String>()
                KswBluetoothLine.writer = { _, bytes ->
                    dials += String(bytes).trim()
                    true
                }
                val cb = KswCallBack(app, makeHost())
                cb.socketMadeAtProviderForTest = { 24_000L } // quietUntil = 59.0s (wait = 34s > 30s default watchdog!)
                cb.wallClockMsForTest = { now.get() }
                cb.lookForTest(now.get())

                val comm = mock<CommManager>()
                whenever(comm.isBusy).thenReturn(false)
                whenever(comm.isConnected).thenReturn(false)
                val cpMgr = mock<CarPlayWirelessManager>()
                whenever(cpMgr.isLive).thenReturn(false)
                val hs = mock<NativeAaHandshakeManager>()
                whenever(hs.isStarted()).thenReturn(true)
                whenever(hs.isActive()).thenReturn(true)
                val nativeLauncher = mock<WifiLauncherNative>()
                whenever(nativeLauncher.handshakeManager).thenReturn(hs)
                val wlm = mock<WifiLauncherManager>()
                whenever(wlm.active).thenReturn(nativeLauncher)
                whenever(wlm.activeIsStarted).thenReturn(true)
                whenever(wlm.sharedServices).thenReturn(mock<WifiLauncherSharedServices>())

                val component = mock<AppComponent>()
                whenever(component.executiveLauncher).thenReturn(controller)
                whenever(component.commManager).thenReturn(comm)
                val mockApp = mock<App>()
                App::class.java.getDeclaredField("component\$delegate")
                    .apply { isAccessible = true }.set(mockApp, lazyOf(component))

                val service = mock<AapService>(defaultAnswer = CALLS_REAL_METHODS)
                doReturn(mockApp).whenever(service).applicationContext
                doReturn(cpMgr).whenever(service).carPlayWirelessManagerIfMade
                AapService::class.java.getDeclaredField("serviceScope").apply { isAccessible = true }.set(service, scope)
                AapService::class.java.getDeclaredField("kswCallBack").apply { isAccessible = true }.set(service, cb)
                AapService::class.java.getDeclaredField("isDestroying").apply { isAccessible = true }.set(service, false)
                AapService::class.java.getDeclaredField("executiveAaCallLock").apply { isAccessible = true }.set(service, Any())
                AapService::class.java.getDeclaredField("executiveCarPlayStartLock").apply { isAccessible = true }.set(service, Any())
                AapService::class.java.getDeclaredField("wifiLauncherManager").apply { isAccessible = true }.set(service, wlm)
                AapService::class.java.getDeclaredField("carPlayWirelessWantedCheck").apply { isAccessible = true }.set(service, { true })
                AapService::class.java.getDeclaredField("executiveCarPlayConnectOverride").apply { isAccessible = true }
                    .set(service, { _: DriverProfile, onGen: (Int) -> Unit -> onGen(1); true })

                val bridgeField = AapService::class.java.getDeclaredField("executiveTransportBridge").apply { isAccessible = true }
                val realService = Robolectric.buildService(AapService::class.java).get()
                val bridgeClass = bridgeField.get(realService).javaClass
                val boundBridge = bridgeClass.getDeclaredConstructor(AapService::class.java)
                    .apply { isAccessible = true }.newInstance(service) as ExecutiveLauncherController.TransportBridge

                val afterCpEnqueue = java.util.concurrent.CountDownLatch(1)
                if (driver.protocol == ProjectionProtocol.CARPLAY) {
                    AapService::class.java.getDeclaredField("onAfterExecutiveCarPlayCallbackEnqueueForTest")
                        .apply { isAccessible = true }
                        .set(service, { afterCpEnqueue.countDown() })
                }

                controller.attachBridge(boundBridge)
                controller.onServiceReady()
                // Wait deterministically for CarPlay IO enqueue (or AA immediate enqueue) to complete (CR4-01).
                if (driver.protocol == ProjectionProtocol.CARPLAY) {
                    assertTrue(
                        "CarPlay enqueue must complete",
                        afterCpEnqueue.await(2, java.util.concurrent.TimeUnit.SECONDS),
                    )
                }
                shadowOf(Looper.getMainLooper()).idle()
                run {
                    val bcField = KswCallBack::class.java.getDeclaredField("buttonCalls").apply { isAccessible = true }
                    val bc = bcField.get(cb)
                    val isWaitingMethod = bc.javaClass.getDeclaredMethod("isWaiting").apply { isAccessible = true }
                    assertEquals(
                        "Real bridge must enqueue automatic dial on KswCallBack (${driver.protocol})",
                        true,
                        isWaitingMethod.invoke(bc),
                    )
                }
                // Proof of "queued": advance 34s (> 30s default watchdog, < 90s cap). Without onAutomaticAttemptDialQueued,
                // the attempt expires at 55s (30s after 25s)!
                now.set(59_000L)
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(34_000L))
                assertNotNull(
                    "Real AapService bridge must report queued so attempt survives past 30s (${driver.protocol})",
                    controller.snapshot.value.activeAttempt,
                )

                // Now quietUntil (59s) has passed -> look() sends the dial, firing AapService's done callback!
                cb.lookForTest(59_000L)
                assertEquals("Dial must go out at 59s (${driver.protocol})", 1, dials.size)

                // Proof of "sent": advance 60.5s after dial (to 119.5s < 145s cap, CR7-03). Without onAutomaticAttemptDialSent,
                // the 120s cap watchdog would NOT fire until 145s!
                now.set(119_500L)
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(60_500L))
                assertNull(
                    "Real AapService bridge must report sent so 60s post-dial window fires at 119.5s (${driver.protocol})",
                    controller.snapshot.value.activeAttempt,
                )
                cb.stop()

                // Also verify CR3-01(b): when the automatic dial is answered as NOT sent (writer returns false),
                // AapService still arms the 30s connection window (does not hold until 90s cap) and stays a no-op if inactive!
                val storeNotSent = ExecutiveProfileStore(
                    prefs = app.getSharedPreferences("cr3_01_notsent_${driver.protocol}", Context.MODE_PRIVATE)
                        .also { it.edit().clear().commit() },
                )
                storeNotSent.save(
                    ExecutiveConfig(
                        mode = ConnectionMode.LAST_CONNECTED,
                        lastConnectedProfileId = driver.id,
                        lastConnectedAnchorAddress = driver.bluetoothAddress,
                        profiles = listOf(driver),
                    )
                )
                val nowNs = AtomicLong(25_000L)
                val ctrlNs = ExecutiveLauncherController(
                    context = app, settings = settings, store = storeNotSent,
                    clockMs = { nowNs.get() }, bootCountProvider = { 410 + driver.protocol.ordinal }, activeCallProvider = { false },
                )
                whenever(component.executiveLauncher).thenReturn(ctrlNs)
                KswBluetoothLine.writer = { _, _ -> false } // UART port fails to open -> done(false)!
                val cbNs = KswCallBack(app, makeHost())
                cbNs.socketMadeAtProviderForTest = { 24_000L } // quietUntil = 59s
                cbNs.wallClockMsForTest = { nowNs.get() }
                cbNs.lookForTest(nowNs.get())
                val afterCpNsEnqueue = java.util.concurrent.CountDownLatch(1)
                if (driver.protocol == ProjectionProtocol.CARPLAY) {
                    AapService::class.java.getDeclaredField("onAfterExecutiveCarPlayCallbackEnqueueForTest")
                        .apply { isAccessible = true }
                        .set(service, { afterCpNsEnqueue.countDown() })
                }
                AapService::class.java.getDeclaredField("kswCallBack").apply { isAccessible = true }.set(service, cbNs)
                ctrlNs.attachBridge(boundBridge)
                ctrlNs.onServiceReady()
                if (driver.protocol == ProjectionProtocol.CARPLAY) {
                    assertTrue(
                        "CarPlay not-sent enqueue must complete",
                        afterCpNsEnqueue.await(2, java.util.concurrent.TimeUnit.SECONDS),
                    )
                }
                shadowOf(Looper.getMainLooper()).idle()
                run {
                    val bcField = KswCallBack::class.java.getDeclaredField("buttonCalls").apply { isAccessible = true }
                    val bc = bcField.get(cbNs)
                    assertEquals(true, bc.javaClass.getDeclaredMethod("isWaiting").apply { isAccessible = true }.invoke(bc))
                }
                nowNs.set(59_000L)
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(34_000L))
                assertNotNull(ctrlNs.snapshot.value.activeAttempt)
                cbNs.lookForTest(59_000L) // writer returns false -> done(false) -> arms 60s window (CR7-03)!
                nowNs.set(119_500L)
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(60_500L))
                assertNull(
                    "Not-sent automatic dial must still arm 60s window instead of holding to 120s cap (${driver.protocol})",
                    ctrlNs.snapshot.value.activeAttempt,
                )
                // Calling onAutomaticAttemptDialSent for an inactive attempt is a clean no-op
                ctrlNs.onAutomaticAttemptDialSent(999_999L)
                assertNull(ctrlNs.snapshot.value.activeAttempt)
                cbNs.stop()
            }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `cr3_04b warm-start allows at most one restart retry across two Bluetooth restarts`() {
        AndroidSettings.System.putInt(app.contentResolver, KswCallCover.CALLING, 0)
        AndroidSettings.System.putInt(app.contentResolver, KswCallRelease.ON_PHONE, 0)
        KswStatus.setCallStatusOverrideForTest(KswStatus.VendorCallState.CLEAR)
        KswBluetoothLine.startingCheck = { false }

        // 2. Warm-start single restart retry: attempt at 200s, restarts at 204.1s and 242.1s -> exactly 2 dials by 290s
        run {
            val now = AtomicLong(200_000L)
            val socketMtime = AtomicLong(10_000L)
            val dials = CopyOnWriteArrayList<Pair<Long, String>>()
            KswBluetoothLine.writer = { _, bytes ->
                dials += now.get() to String(bytes).trim()
                true
            }
            val cb = KswCallBack(app, makeHost())
            cb.socketMadeAtProviderForTest = { socketMtime.get() }
            cb.wallClockMsForTest = { now.get() }
            cb.lookForTest(now.get()) // initial baseline socket mtime = 10s (age 190s >> QUIET_MS)

            val tok = KswCallRetirementToken(777L)
            assertTrue(cb.callAddress(driverAa.bluetoothAddress!!, iphone = false, retirement = tok, automatic = true))
            cb.lookForTest(200_000L)
            assertEquals("Warm start must dial immediately at 200s", 1, dials.size)

            var r1 = false
            var r2 = false
            while (now.get() < 290_000L) {
                now.addAndGet(1_000L)
                if (!r1 && now.get() >= 204_100L) {
                    socketMtime.set(204_100L)
                    r1 = true
                }
                if (!r2 && now.get() >= 242_100L) {
                    socketMtime.set(242_100L)
                    r2 = true
                }
                cb.lookForTest(now.get())
            }
            // Quiet window from 242.1s ended at 277.1s (13s before 290s) -> unlimited retries would have fired dial #3!
            assertEquals("Two warm-start restarts must allow at most 1 retry (2 dials total by 290s)", 2, dials.size)
            cb.stop()
        }
    }

    @Test
    fun `cr3_04c recovery deferrals alternating clear at timer and unknown at start enter manualHold`() {
        val settings = Settings(app)
        settings.executiveLauncherEnabled = true

        // 3. Recovery deferrals alternating clear at timer with unknown at start -> must enter manualHold after 3 deferrals!
        run {
            val store = ExecutiveProfileStore(
                prefs = app.getSharedPreferences("cr3_04_alternating_recovery", Context.MODE_PRIVATE)
                    .also { it.edit().clear().commit() },
            )
            store.save(
                ExecutiveConfig(
                    mode = ConnectionMode.LAST_CONNECTED,
                    lastConnectedProfileId = driverAa.id,
                    lastConnectedAnchorAddress = driverAa.bluetoothAddress,
                    profiles = listOf(driverAa),
                )
            )
            val now = AtomicLong(10_000L)
            val callState = AtomicReference<Boolean?>(false)
            val ctrl = ExecutiveLauncherController(
                context = app, settings = settings, store = store,
                clockMs = { now.get() }, bootCountProvider = { 450 }, activeCallProvider = { callState.get() },
            )
            val startCount = AtomicInteger(0)
            ctrl.attachBridge(object : ExecutiveLauncherController.TransportBridge {
                override fun startAndroidAutoForProfile(profile: DriverProfile, attemptId: Long) {
                    startCount.incrementAndGet()
                    // Call flips unknown right at start!
                    callState.set(null)
                    ctrl.onStartRefusedForCallState(attemptId, null)
                }
                override fun startCarPlayForProfile(profile: DriverProfile, attemptId: Long) {}
                override fun disconnectAndroidAuto(operationId: Long, reason: DisconnectReason) {}
                override fun disconnectCarPlay(operationId: Long, reason: DisconnectReason) {}
                override fun cancelPendingBringUp(operationId: Long, protocol: ProjectionProtocol) {}
                override fun releasePendingReservation(operationId: Long, transportToken: String, protocol: ProjectionProtocol) {}
            })
            val res = ctrl.tryReserveAdmission("aa:alt", ProjectionProtocol.ANDROID_AUTO, driverAa.bluetoothAddress, wppDeviceId = driverAa.wppDeviceId).reservation!!
            val tok = ctrl.commitReservation(res.reservationId, driverAa.bluetoothAddress, wppDeviceId = driverAa.wppDeviceId)!!
            now.addAndGet(5_000L)
            ctrl.onSessionEnded(tok, DisconnectReason.TRANSIENT_TRANSPORT_LOSS)

            // 1st timer (2s) with clear -> start #1 refused as unknown -> deferral 1/3
            callState.set(false)
            now.addAndGet(2_000L)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(2_000L))
            assertFalse("After 1st alternating refusal must still defer", ctrl.snapshot.value.manualHold)

            // 2nd timer (5s) with clear -> start #2 refused as unknown -> deferral 2/3
            callState.set(false)
            now.addAndGet(ExecutiveLauncherPolicy.ACTIVE_CALL_DEFER_MS)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ExecutiveLauncherPolicy.ACTIVE_CALL_DEFER_MS))
            assertFalse("After 2nd alternating refusal must still defer", ctrl.snapshot.value.manualHold)

            // 3rd timer (5s) with clear -> start #3 refused as unknown -> deferral 3/3
            callState.set(false)
            now.addAndGet(ExecutiveLauncherPolicy.ACTIVE_CALL_DEFER_MS)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ExecutiveLauncherPolicy.ACTIVE_CALL_DEFER_MS))
            assertFalse("After 3rd alternating refusal must still defer", ctrl.snapshot.value.manualHold)

            // 4th timer (5s) with clear -> start #4 refused as unknown -> deferral budget exhausted -> manualHold!
            callState.set(false)
            now.addAndGet(ExecutiveLauncherPolicy.ACTIVE_CALL_DEFER_MS)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ExecutiveLauncherPolicy.ACTIVE_CALL_DEFER_MS))
            assertEquals("Must stop after 4 alternating starts (3 deferrals + hold)", 4, startCount.get())
            assertTrue("Alternating clear/unknown recovery must enter manualHold", ctrl.snapshot.value.manualHold)
            assertNull("Pending recovery must be cleared once held", ctrl.policy.pendingRecoveryGeneration())
        }
    }

    private data class Quad<A, B, C, D>(val a: A, val b: B, val c: C, val d: D)
}
