package com.andrerinas.openheadunit.aap

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Looper
import android.os.UserManager
import com.andrerinas.openheadunit.App
import com.andrerinas.openheadunit.AppComponent
import com.andrerinas.openheadunit.app.BootCompleteReceiver
import com.andrerinas.openheadunit.app.BootRaiseGate
import com.andrerinas.openheadunit.app.ProjectionRaiseGate
import com.andrerinas.openheadunit.connection.self.SelfModeCallRaisePolicy
import com.andrerinas.openheadunit.connection.CommManager
import com.andrerinas.openheadunit.connection.carplaynative.CarPlayNativeActivity
import com.andrerinas.openheadunit.connection.carplaynative.CarPlayNativeManager
import com.andrerinas.openheadunit.connection.carplaynative.ksw.KswCallBack
import com.andrerinas.openheadunit.connection.carplaynative.ksw.KswCallRetirementToken
import com.andrerinas.openheadunit.connection.carplaynative.ksw.KswModule
import com.andrerinas.openheadunit.connection.carplaynative.ksw.ZjControlPort
import com.andrerinas.openheadunit.connection.carplaynative.ksw.ZjModuleRouter
import com.andrerinas.openheadunit.connection.carplaynative.wireless.CarPlayWirelessManager
import com.andrerinas.openheadunit.connection.wifi.WifiLauncherManager
import com.andrerinas.openheadunit.connection.wifi.WifiLauncherSharedServices
import com.andrerinas.openheadunit.connection.wifi.direct.WifiDirectManager
import com.andrerinas.openheadunit.device.ReverseCameraHold
import com.andrerinas.openheadunit.executive.ConnectionMode
import com.andrerinas.openheadunit.executive.DriverProfile
import com.andrerinas.openheadunit.executive.EnrollmentState
import com.andrerinas.openheadunit.executive.ExecutiveConfig
import com.andrerinas.openheadunit.executive.ExecutiveLauncherController
import com.andrerinas.openheadunit.executive.ExecutiveLauncherPolicy
import com.andrerinas.openheadunit.executive.LifecycleEpoch
import com.andrerinas.openheadunit.executive.ProjectionProtocol
import com.andrerinas.openheadunit.main.MainActivity
import com.andrerinas.openheadunit.utils.BluetoothAddressSeedPolicy
import com.andrerinas.openheadunit.utils.Settings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.CALLS_REAL_METHODS
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doNothing
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Targeted regression tests for all 7 live-log and startup defects remediated after AVIN V2 trials.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, sdk = [29])
class LiveLogBugRemediationTest {

    private fun setAapServiceInstance(service: AapService?) {
        AapService::class.java.getDeclaredField("instance").apply { isAccessible = true }.set(null, service)
    }

    @Before
    @After
    fun resetGlobalState() {
        MainActivity.isForeground = false
        ProjectionRaiseGate.noteOurScreenInFront()
        ReverseCameraHold.process.disarm()
        BootCompleteReceiver.clearDeferredUnlockWatcher(RuntimeEnvironment.getApplication())
        setAapServiceInstance(null)
    }

    // --- Bug #1: KswCallBack must not tear down active Executive CarPlay/AA attempts ---

    @Test
    fun `bug1 executive suppresses background auto callback during active CarPlay and AA attempts`() {
        val driverA = DriverProfile(
            id = "p-aa",
            driverName = "Driver A",
            deviceLabel = "Android Phone",
            protocol = ProjectionProtocol.ANDROID_AUTO,
            bluetoothAddress = "02:AA:00:00:00:01",
            enrollmentState = EnrollmentState.ENROLLED,
        )
        val driverB = DriverProfile(
            id = "p-cp",
            driverName = "Driver B",
            deviceLabel = "iPhone",
            protocol = ProjectionProtocol.CARPLAY,
            bluetoothAddress = "02:DD:00:00:00:03",
            enrollmentState = EnrollmentState.ENROLLED,
        )
        var featureEnabled = true
        val policy = ExecutiveLauncherPolicy(
            initialConfig = ExecutiveConfig(
                mode = ConnectionMode.PREFERRED_WITH_FALLBACK,
                preferredProfileId = driverB.id,
                profiles = listOf(driverA, driverB),
            ),
            initialEpoch = LifecycleEpoch(bootCount = 1, wakeGeneration = 0L),
            featureEnabledProvider = { featureEnabled },
        )

        // Start explicit CarPlay attempt
        policy.onUserTapProfile(driverB.id, nowMs = 1_000L)
        assertNotNull(policy.currentAttempt())
        assertTrue(
            "Background KswCallBack must be suppressed while an Executive CarPlay attempt is active",
            policy.shouldSuppressBackgroundAutoCallback(),
        )

        // Executive OFF must never suppress legacy KswCallBack behavior
        featureEnabled = false
        assertFalse(
            "Executive OFF must preserve legacy KswCallBack behavior",
            policy.shouldSuppressBackgroundAutoCallback(),
        )
        featureEnabled = true

        // Switch to AA attempt (retiring -> started)
        policy.onUserTapProfile(driverA.id, nowMs = 2_000L)
        val op = policy.currentRetiring()
        if (op != null) {
            policy.onTeardownCompleted(op.operationId, nowMs = 2_100L)
        }
        assertEquals(ProjectionProtocol.ANDROID_AUTO, policy.currentAttempt()?.protocol)
        assertTrue(
            "Background KswCallBack must also be suppressed while an Executive AA attempt owns dialing",
            policy.shouldSuppressBackgroundAutoCallback(),
        )
    }

    // --- Bug #2: Stale phone MAC protection + Option 1 / Option 2 bt-address resolution ---

    @Test
    fun `bug2 resolveForUnit strips stale phone MAC and defaults blank when calls on phone and audio sink off`() {
        val knownPhones = setOf("02BB00000002", "02:AA:00:00:00:01", "02:DD:00:00:00:03")
        // Stale iPhone MAC from carplay_ksw.xml -> cleared to "" (Option 1)
        assertEquals(
            "",
            BluetoothAddressSeedPolicy.resolveForUnit(
                stored = "02:BB:00:00:00:02",
                detected = "02:CC:00:00:00:10",
                knownPhoneAddresses = knownPhones,
                keepCallsOnPhone = true,
                enableAudioSink = false,
            ),
        )
        // Blank field with Keep Calls on Phone + Audio Sink OFF -> stays blank (Option 1)
        assertEquals(
            "",
            BluetoothAddressSeedPolicy.resolveForUnit(
                stored = "",
                detected = "02:CC:00:00:00:10",
                knownPhoneAddresses = knownPhones,
                keepCallsOnPhone = true,
                enableAudioSink = false,
            ),
        )
        // Manually entered BMW OEM BT MAC -> preserved (Option 2)
        assertEquals(
            "00:1A:7D:DA:71:13",
            BluetoothAddressSeedPolicy.resolveForUnit(
                stored = "00:1A:7D:DA:71:13",
                detected = "02:CC:00:00:00:10",
                knownPhoneAddresses = knownPhones,
                keepCallsOnPhone = true,
                enableAudioSink = false,
            ),
        )
        // Normal mode (Audio Sink ON or Keep Calls on Phone OFF) -> auto-seeds unit MAC
        assertEquals(
            "02:CC:00:00:00:10",
            BluetoothAddressSeedPolicy.resolveForUnit(
                stored = "02:BB:00:00:00:02",
                detected = "02:CC:00:00:00:10",
                knownPhoneAddresses = knownPhones,
                keepCallsOnPhone = false,
                enableAudioSink = true,
            ),
        )
        // Detected address that is itself a known phone MAC -> never seeded!
        assertEquals(
            "",
            BluetoothAddressSeedPolicy.resolveForUnit(
                stored = "",
                detected = "02:BB:00:00:00:02",
                knownPhoneAddresses = knownPhones,
                keepCallsOnPhone = false,
                enableAudioSink = true,
            ),
        )
        // Legacy default stripped
        assertEquals(
            "",
            BluetoothAddressSeedPolicy.resolveForUnit(
                stored = BluetoothAddressSeedPolicy.LEGACY_DEFAULT,
                detected = "02:CC:00:00:00:10",
                knownPhoneAddresses = knownPhones,
                keepCallsOnPhone = true,
                enableAudioSink = false,
            ),
        )
        // Known phone matching across bare/colon & case
        assertTrue(BluetoothAddressSeedPolicy.isKnownPhoneAddress("02:bb:00:00:00:02", knownPhones))
        assertFalse(BluetoothAddressSeedPolicy.isKnownPhoneAddress("02:CC:00:00:00:10", knownPhones))
    }

    // --- Bug #3: BootCompleteReceiver defers locked boot and dispatches immediately on unlock ---

    @Test
    fun `bug3 BootCompleteReceiver defers LOCKED_BOOT_COMPLETED and starts service immediately on user unlock`() {
        val app = RuntimeEnvironment.getApplication()
        val um = app.getSystemService(Context.USER_SERVICE) as UserManager
        val shadowUm = shadowOf(um)
        Settings.syncAutoStartOnBootToDeviceStorage(app, true)

        // Simulate Direct Boot locked state
        shadowUm.setUserUnlocked(false)
        val receiver = BootCompleteReceiver()
        receiver.onReceive(app, Intent(Intent.ACTION_LOCKED_BOOT_COMPLETED))

        assertTrue("Locked boot must record pending boot action", BootCompleteReceiver.hasPendingLockedBootForTest())
        assertEquals("Must not start AapService while locked", null, shadowOf(app).nextStartedService)

        // Transition to unlocked and invoke onUserUnlocked
        shadowUm.setUserUnlocked(true)
        BootCompleteReceiver.onUserUnlocked(app)

        assertFalse("Pending locked boot action must be consumed on unlock", BootCompleteReceiver.hasPendingLockedBootForTest())
        val started = shadowOf(app).nextStartedService
        assertNotNull("Unlocked transition must start AapService immediately", started)
        assertEquals(AapService::class.java.name, started?.component?.className)
        assertTrue(started?.getBooleanExtra(BootCompleteReceiver.EXTRA_BOOT_START, false) == true)

        // Second onUserUnlocked must be a no-op (idempotent)
        BootCompleteReceiver.onUserUnlocked(app)
        assertEquals(null, shadowOf(app).nextStartedService)
    }

    // --- Bug #4: ZjModuleRouter DT notification + bounded call-safe single re-dial ---

    @Test
    fun `bug4 ZjModuleRouter invokes onDisconnected when DT indication arrives`() {
        val disconnectCount = AtomicInteger(0)
        var readCalls = 0
        val fakeControl = object : ZjControlPort {
            override fun read(timeoutMs: Int): ByteArray? = when (readCalls++) {
                0 -> ByteArray(0) // initial control drain completes cleanly
                1 -> "DT\r\n".toByteArray()
                else -> ByteArray(0)
            }
            override fun write(bytes: ByteArray): Boolean = true
            override fun close() = Unit
        }
        val router = ZjModuleRouter(
            openControl = { fakeControl },
            openData = { null },
            mayArm = { false },
            carPlayWanted = { false },
            onAndroidAuto = {},
            onCarPlay = { _, _ -> },
            log = {},
            onDisconnected = { disconnectCount.incrementAndGet() },
        )
        router.step(1_000L)
        router.step(2_000L)
        assertEquals(1, disconnectCount.get())
        router.close()
    }

    @Test
    fun `bug4 bounded single redial triggers once on Page Timeout DT and respects call safety and retirement`() {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            fun makeHarness(
                callActive: Boolean? = false,
                attemptActive: Boolean = true,
            ): Triple<AapService, KswCallBack, CountDownLatch> {
                val redialLatch = CountDownLatch(1)
                val callBack = mock<KswCallBack>()
                whenever(callBack.callAddress(any(), any(), anyOrNull(), any(), any())).thenAnswer {
                    redialLatch.countDown()
                    true
                }
                val exec = mock<ExecutiveLauncherController>()
                whenever(exec.isAttemptActive(any())).thenReturn(attemptActive)
                whenever(exec.isUnitCallActive()).thenReturn(callActive)
                val comm = mock<CommManager>()
                whenever(comm.isBusy).thenReturn(false)
                val component = mock<AppComponent>()
                whenever(component.executiveLauncher).thenReturn(exec)
                whenever(component.commManager).thenReturn(comm)
                val app = mock<App>()
                App::class.java.getDeclaredField("component\$delegate")
                    .apply { isAccessible = true }.set(app, lazyOf(component))
                val service = mock<AapService>(defaultAnswer = CALLS_REAL_METHODS)
                doReturn(app).whenever(service).applicationContext
                doReturn(null).whenever(service).carPlayWirelessManagerIfMade
                AapService::class.java.getDeclaredField("serviceScope").apply { isAccessible = true }.set(service, scope)
                AapService::class.java.getDeclaredField("kswCallBack").apply { isAccessible = true }.set(service, callBack)
                AapService::class.java.getDeclaredField("isDestroying").apply { isAccessible = true }.set(service, false)
                return Triple(service, callBack, redialLatch)
            }

            // Case A: no phone before dial -> DT triggers exactly 1 redial
            run {
                val (service, callBack, latch) = makeHarness(callActive = false)
                val token = KswCallRetirementToken(attemptId = 10L)
                val clock = AtomicLong(10_000L)
                service.scheduleSingleRedialOnModuleDisconnect(
                    targetAddress = "02:AA:00:00:00:01",
                    iphone = false,
                    attemptId = 10L,
                    callToken = token,
                    minPageTimeoutMs = 2_000L,
                    watchTimeoutMs = 5_000L,
                    settleDelayMs = 10L,
                    clockMs = { clock.get() },
                )
                clock.set(15_200L)
                KswModule.notifyDisconnectForTest()
                assertTrue("Expected single re-dial after Page Timeout DT", latch.await(2, TimeUnit.SECONDS))
                // A second DT must not trigger a second re-dial
                KswModule.notifyDisconnectForTest()
                verify(callBack, times(1)).callAddress(eq("02:AA:00:00:00:01"), eq(false), eq(token), eq(false), any())
            }

            // Case B: early DT (<2s, e.g. 51ms hangup) ignored, later DT (>=2s) triggers redial
            run {
                val (service, callBack, latch) = makeHarness(callActive = false)
                val token = KswCallRetirementToken(attemptId = 11L)
                val clock = AtomicLong(20_000L)
                service.scheduleSingleRedialOnModuleDisconnect(
                    targetAddress = "02:AA:00:00:00:01",
                    iphone = false,
                    attemptId = 11L,
                    callToken = token,
                    minPageTimeoutMs = 2_000L,
                    watchTimeoutMs = 5_000L,
                    settleDelayMs = 10L,
                    clockMs = { clock.get() },
                )
                clock.set(20_051L) // Immediate 51ms hangup DT
                KswModule.notifyDisconnectForTest()
                assertFalse("Early <2s hangup DT must not trigger re-dial", latch.await(80, TimeUnit.MILLISECONDS))
                clock.set(25_200L) // Real 5.2s Page Timeout
                KswModule.notifyDisconnectForTest()
                assertTrue("Genuine >=2s Page Timeout DT must trigger re-dial", latch.await(2, TimeUnit.SECONDS))
                verify(callBack, times(1)).callAddress(eq("02:AA:00:00:00:01"), eq(false), eq(token), eq(false), any())
            }

            // Case C: fail-closed when call status is null (unknown/stale) with clock past 2s -> zero redials!
            run {
                val (service, callBack, latch) = makeHarness(callActive = null)
                val token = KswCallRetirementToken(attemptId = 12L)
                val clock = AtomicLong(30_000L)
                service.scheduleSingleRedialOnModuleDisconnect(
                    targetAddress = "02:AA:00:00:00:01",
                    iphone = false,
                    attemptId = 12L,
                    callToken = token,
                    minPageTimeoutMs = 2_000L,
                    watchTimeoutMs = 5_000L,
                    settleDelayMs = 10L,
                    clockMs = { clock.get() },
                )
                clock.set(35_200L) // Past 2s Page Timeout threshold so call-state guard is genuinely exercised!
                KswModule.notifyDisconnectForTest()
                assertFalse("Fail-closed: unknown call state must block re-dial", latch.await(100, TimeUnit.MILLISECONDS))
                verify(callBack, never()).callAddress(any(), any(), anyOrNull(), any(), any())
            }

            // Case D: retired token with clock past 2s -> zero redials!
            run {
                val (service, callBack, latch) = makeHarness(callActive = false)
                val token = KswCallRetirementToken(attemptId = 13L)
                val clock = AtomicLong(40_000L)
                service.scheduleSingleRedialOnModuleDisconnect(
                    targetAddress = "02:AA:00:00:00:01",
                    iphone = false,
                    attemptId = 13L,
                    callToken = token,
                    minPageTimeoutMs = 2_000L,
                    watchTimeoutMs = 5_000L,
                    settleDelayMs = 50L,
                    clockMs = { clock.get() },
                )
                token.retire()
                clock.set(45_200L) // Past 2s threshold so retirement guard is genuinely exercised!
                KswModule.notifyDisconnectForTest()
                assertFalse("Retired token must block re-dial", latch.await(150, TimeUnit.MILLISECONDS))
                verify(callBack, never()).callAddress(any(), any(), anyOrNull(), any(), any())
            }
        } finally {
            scope.cancel()
        }
    }

    // --- Bug #5: replayAfterReverse commits BootRaiseGate & MainActivity.isForeground skips duplicate raise ---

    @Test
    @Config(sdk = [28])
    fun `bug5 replayAfterReverse commits BootRaiseGate and foreground MainActivity skips duplicate boot raise`() {
        val connection = mock<CommManager>()
        whenever(connection.isConnected).thenReturn(false)
        val component = mock<AppComponent>()
        whenever(component.commManager).thenReturn(connection)
        val app = mock<App>()
        App::class.java.getDeclaredField("component\$delegate")
            .apply { isAccessible = true }.set(app, lazyOf(component))
        val service = mock<AapService>(defaultAnswer = CALLS_REAL_METHODS)
        doReturn(app).whenever(service).applicationContext
        doReturn("com.andrerinas.headunitrevived").whenever(service).packageName
        doNothing().whenever(service).startActivity(any())
        val gate = BootRaiseGate()
        AapService::class.java.getDeclaredField("bootRaiseGate").apply { isAccessible = true }.set(service, gate)
        AapService::class.java.getDeclaredField("carPlayRaise").apply { isAccessible = true }.set(
            service,
            com.andrerinas.openheadunit.app.CarPlayScreenRaise({ false }, {}, { null }, {}),
        )

        // Replay Owed.HOME -> requests boot raise (not yet confirmed resumed), then confirm on MainActivity resume!
        AapService::class.java.getDeclaredMethod(
            "replayAfterReverse",
            ReverseCameraHold.Owed::class.java,
            String::class.java,
        ).apply { isAccessible = true }.invoke(service, ReverseCameraHold.Owed.HOME, "reverse_ended")

        verify(service, times(1)).startActivity(any())
        assertFalse(
            "CR1-09: before MainActivity resumes, unconfirmed boot raise allows 1 retry on BOOT_COMPLETED",
            gate.isDuplicateBootRaise(null),
        )
        service.onMainActivityResumed()
        assertTrue(
            "Once MainActivity actually resumes, subsequent BOOT_COMPLETED deduplicates",
            gate.isDuplicateBootRaise(null),
        )

        // When MainActivity is already foreground, BOOT trigger returns true without relaunching
        MainActivity.isForeground = true
        val launched = AapService::class.java.getDeclaredMethod(
            "launchMainActivityOnBoot",
            SelfModeCallRaisePolicy.Trigger::class.java,
            String::class.java,
        ).apply { isAccessible = true }.invoke(
            service,
            SelfModeCallRaisePolicy.Trigger.BOOT,
            "Boot auto-start",
        ) as Boolean
        assertTrue(launched)
        verify(service, times(1)).startActivity(any()) // Still only 1 from earlier replay!
    }

    // --- Bug #7: CarPlayNativeActivity off-Main stopSessionAsync and guarded finishSafely ---

    @Test
    fun `bug7 CarPlayNativeActivity stopSessionAsync runs off Main thread and finishSafely avoids duplicate finish`() {
        val ranOffMain = AtomicBoolean(false)
        val stopLatch = CountDownLatch(1)
        val wireless = mock<CarPlayWirelessManager>()
        whenever(wireless.stopSession(any())).thenAnswer {
            ranOffMain.set(Looper.myLooper() != Looper.getMainLooper())
            stopLatch.countDown()
        }
        val service = mock<AapService>()
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        try {
            whenever(service.serviceScope).thenReturn(scope)
            whenever(service.carPlayWirelessManagerIfMade).thenReturn(wireless)
            setAapServiceInstance(service)

            val activity = mock<CarPlayNativeActivity>(defaultAnswer = CALLS_REAL_METHODS)
            CarPlayNativeActivity::class.java.getDeclaredField("usingWireless")
                .apply { isAccessible = true }.set(activity, true)
            val stopMethod = CarPlayNativeActivity::class.java.getDeclaredMethod("stopSessionAsync", String::class.java)
                .apply { isAccessible = true }
            stopMethod.invoke(activity, CarPlayNativeManager.USER_EXIT)

            assertTrue("stopSessionAsync must invoke wirelessManager.stopSession", stopLatch.await(2, TimeUnit.SECONDS))
            assertTrue("stopSessionAsync must run off the Main thread", ranOffMain.get())
            val leavingField = CarPlayNativeActivity::class.java.getDeclaredField("leavingOnPurpose")
                .apply { isAccessible = true }
            assertTrue("stopSessionAsync must set leavingOnPurpose=true", leavingField.getBoolean(activity))

            // Verify finishSafely does not call finish() when already finishing
            val finishCount = AtomicInteger(0)
            doReturn(false).whenever(activity).isFinishing
            doReturn(false).whenever(activity).isDestroyed
            org.mockito.kotlin.doAnswer {
                finishCount.incrementAndGet()
                doReturn(true).whenever(activity).isFinishing
                Unit
            }.whenever(activity).finish()

            val finishSafely = CarPlayNativeActivity::class.java.getDeclaredMethod("finishSafely")
                .apply { isAccessible = true }
            finishSafely.invoke(activity)
            finishSafely.invoke(activity)
            finishSafely.invoke(activity)
            assertEquals("finishSafely must issue finish() at most once", 1, finishCount.get())
        } finally {
            scope.cancel()
        }
    }

    // --- Bug #6: System broadcasts registered with RECEIVER_EXPORTED (verifies actual flag!) ---

    @Test
    @Config(sdk = [33])
    fun `bug6 system broadcast receivers use RECEIVER_EXPORTED`() {
        val capturedFlags = java.util.concurrent.CopyOnWriteArrayList<Pair<String, Int>>()
        val baseApp = RuntimeEnvironment.getApplication()
        val um = baseApp.getSystemService(Context.USER_SERVICE) as UserManager
        shadowOf(um).setUserUnlocked(false)
        val spyContext = object : android.content.ContextWrapper(baseApp) {
            override fun getApplicationContext(): Context = this
            override fun registerReceiver(
                receiver: android.content.BroadcastReceiver?,
                filter: android.content.IntentFilter?,
                flags: Int,
            ): Intent? {
                val actions = (0 until (filter?.countActions() ?: 0)).joinToString(",") { filter!!.getAction(it) }
                capturedFlags += actions to flags
                return super.registerReceiver(receiver, filter, flags)
            }
            override fun registerReceiver(
                receiver: android.content.BroadcastReceiver?,
                filter: android.content.IntentFilter?,
                broadcastPermission: String?,
                scheduler: android.os.Handler?,
                flags: Int,
            ): Intent? {
                val actions = (0 until (filter?.countActions() ?: 0)).joinToString(",") { filter!!.getAction(it) }
                capturedFlags += actions to flags
                return super.registerReceiver(receiver, filter, broadcastPermission, scheduler, flags)
            }
        }
        // BootCompleteReceiver dynamic ACTION_USER_UNLOCKED registration MUST pass RECEIVER_EXPORTED
        BootCompleteReceiver.deferUntilUserUnlocked(spyContext, Intent.ACTION_LOCKED_BOOT_COMPLETED)
        val unlockReg = capturedFlags.firstOrNull { Intent.ACTION_USER_UNLOCKED in it.first }
        assertNotNull("BootCompleteReceiver must dynamically register ACTION_USER_UNLOCKED", unlockReg)
        assertTrue(
            "ACTION_USER_UNLOCKED must be registered with RECEIVER_EXPORTED (flags=${unlockReg!!.second})",
            (unlockReg.second and Context.RECEIVER_EXPORTED) != 0,
        )
        BootCompleteReceiver.clearDeferredUnlockWatcher(spyContext)

        // WifiDirectManager.registerReceiverIfNeeded MUST pass RECEIVER_EXPORTED for WIFI_P2P/WIFI_STATE/STATE_CHANGE
        val wdm = WifiDirectManager(spyContext)
        WifiDirectManager::class.java.getDeclaredMethod("registerReceiverIfNeeded")
            .apply { isAccessible = true }.invoke(wdm)
        val p2pReg = capturedFlags.firstOrNull { android.net.wifi.p2p.WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION in it.first }
        assertNotNull("WifiDirectManager must register WIFI_P2P receiver", p2pReg)
        assertTrue(
            "WifiDirectManager must register system Wi-Fi/P2P broadcasts with RECEIVER_EXPORTED (flags=${p2pReg!!.second})",
            (p2pReg.second and Context.RECEIVER_EXPORTED) != 0,
        )
    }

    // --- Round 1 Audit Fixes (R1-01 through R1-04) ---

    @Test
    fun `r1_01 redial is suppressed when phone is already arriving over real WifiDirectManager phoneInGroup`() {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            val redialLatch = CountDownLatch(1)
            val callBack = mock<KswCallBack>()
            whenever(callBack.callAddress(any(), any(), anyOrNull(), any(), any())).thenAnswer {
                redialLatch.countDown()
                true
            }
            val exec = mock<ExecutiveLauncherController>()
            whenever(exec.isAttemptActive(any())).thenReturn(true)
            whenever(exec.isUnitCallActive()).thenReturn(false)
            val comm = mock<CommManager>()
            whenever(comm.isBusy).thenReturn(false)
            val component = mock<AppComponent>()
            whenever(component.executiveLauncher).thenReturn(exec)
            whenever(component.commManager).thenReturn(comm)
            val app = mock<App>()
            App::class.java.getDeclaredField("component\$delegate")
                .apply { isAccessible = true }.set(app, lazyOf(component))

            // Exercise REAL production arrival path through wifiLauncherManager.sharedServices.wifiDirectManager.phoneInGroup!
            val p2p = mock<WifiDirectManager>()
            whenever(p2p.phoneInGroup).thenReturn(true)
            val shared = mock<WifiLauncherSharedServices>()
            whenever(shared.wifiDirectManager).thenReturn(p2p)
            val wlm = mock<WifiLauncherManager>()
            whenever(wlm.sharedServices).thenReturn(shared)
            whenever(wlm.active).thenReturn(null)

            val service = mock<AapService>(defaultAnswer = CALLS_REAL_METHODS)
            doReturn(app).whenever(service).applicationContext
            doReturn(null).whenever(service).carPlayWirelessManagerIfMade
            AapService::class.java.getDeclaredField("serviceScope").apply { isAccessible = true }.set(service, scope)
            AapService::class.java.getDeclaredField("kswCallBack").apply { isAccessible = true }.set(service, callBack)
            AapService::class.java.getDeclaredField("isDestroying").apply { isAccessible = true }.set(service, false)
            AapService::class.java.getDeclaredField("wifiLauncherManager").apply { isAccessible = true }.set(service, wlm)

            val token = KswCallRetirementToken(attemptId = 99L)
            val clock = AtomicLong(50_000L)
            service.scheduleSingleRedialOnModuleDisconnect(
                targetAddress = "02:AA:00:00:00:01",
                iphone = false,
                attemptId = 99L,
                callToken = token,
                minPageTimeoutMs = 2_000L,
                watchTimeoutMs = 5_000L,
                settleDelayMs = 10L,
                clockMs = { clock.get() },
            )
            clock.set(55_300L) // Advance past 2s Page Timeout threshold so real phoneInGroup guard is exercised!
            KswModule.notifyDisconnectForTest()
            assertFalse("Arriving phone must suppress AT#CC re-dial", redialLatch.await(120, TimeUnit.MILLISECONDS))
            verify(callBack, never()).callAddress(any(), any(), anyOrNull(), any(), any())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `r1_04 kswHost onOtherPhone is blocked when Executive Launcher is enabled and allowed when OFF`() {
        val exec = mock<ExecutiveLauncherController>()
        val component = mock<AppComponent>()
        whenever(component.executiveLauncher).thenReturn(exec)
        val app = mock<App>()
        App::class.java.getDeclaredField("component\$delegate")
            .apply { isAccessible = true }.set(app, lazyOf(component))
        val service = mock<AapService>(defaultAnswer = CALLS_REAL_METHODS)
        doReturn(app).whenever(service).applicationContext
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            AapService::class.java.getDeclaredField("serviceScope").apply { isAccessible = true }.set(service, scope)
            AapService::class.java.getDeclaredField("isDestroying").apply { isAccessible = true }.set(service, false)

            // Construct real kswHost via reflection from a fresh AapService or inspect its real behavior
            val hostField = AapService::class.java.getDeclaredField("kswHost").apply { isAccessible = true }
            // Initialize kswHost by calling constructor-equivalent or testing on a Robolectric-created service
            val roboService = Robolectric.buildService(AapService::class.java).get()
            val roboHost = hostField.get(roboService) as KswCallBack.Host
            val roboApp = mock<App>()
            App::class.java.getDeclaredField("component\$delegate")
                .apply { isAccessible = true }.set(roboApp, lazyOf(component))
            val ctxField = android.content.ContextWrapper::class.java.getDeclaredField("mBase").apply { isAccessible = true }
            val origBase = ctxField.get(roboService)
            try {
                // Verify Executive ON -> onOtherPhone returns false immediately
                whenever(exec.isEnabled).thenReturn(true)
                val spied = org.mockito.Mockito.spy(roboService)
                doReturn(roboApp).whenever(spied).applicationContext
                // Call kswHost.onOtherPhone on a real instance wired to mock app
                val testHostCtor = roboHost.javaClass.getDeclaredConstructor(AapService::class.java).apply { isAccessible = true }
                val boundHost = testHostCtor.newInstance(spied) as KswCallBack.Host
                assertFalse(
                    "OtherPhonePolicy must not auto-start AA while Executive Launcher is enabled",
                    boundHost.onOtherPhone(),
                )
                // Verify Executive OFF -> onOtherPhone remains enabled (preserves legacy behavior)
                whenever(exec.isEnabled).thenReturn(false)
                assertTrue(
                    "Executive OFF must preserve legacy OtherPhonePolicy behavior",
                    boundHost.onOtherPhone(),
                )
            } finally {
                ctxField.set(roboService, origBase)
            }
        } finally {
            scope.cancel()
        }
    }
}
