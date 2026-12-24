package com.andrerinas.openheadunit.aap

import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import com.andrerinas.openheadunit.App
import com.andrerinas.openheadunit.AppComponent
import com.andrerinas.openheadunit.app.BootCompleteReceiver
import com.andrerinas.openheadunit.app.BootRaiseGate
import com.andrerinas.openheadunit.app.ProjectionRaiseGate
import com.andrerinas.openheadunit.connection.CommManager
import com.andrerinas.openheadunit.connection.carplaynative.CarPlayNativeActivity
import com.andrerinas.openheadunit.connection.carplaynative.CarPlayNativeManager
import com.andrerinas.openheadunit.connection.carplaynative.ksw.KswBluetoothLine
import com.andrerinas.openheadunit.connection.carplaynative.ksw.KswCallBack
import com.andrerinas.openheadunit.connection.carplaynative.ksw.KswCallCover
import com.andrerinas.openheadunit.connection.carplaynative.ksw.KswCallRetirementToken
import com.andrerinas.openheadunit.connection.carplaynative.ksw.KswModule
import com.andrerinas.openheadunit.connection.carplaynative.ksw.KswSession
import com.andrerinas.openheadunit.connection.carplaynative.ksw.KswSettingsCallCache
import com.andrerinas.openheadunit.connection.carplaynative.ksw.KswStatus
import com.andrerinas.openheadunit.connection.carplaynative.wireless.CarPlayWirelessManager
import com.andrerinas.openheadunit.connection.wifi.WifiLauncherManager
import com.andrerinas.openheadunit.connection.wifi.WifiLauncherSharedServices
import com.andrerinas.openheadunit.connection.wifi.direct.WifiDirectManager
import com.andrerinas.openheadunit.connection.wifi.modes.WifiLauncherNative
import com.andrerinas.openheadunit.connection.wifi.modes.nativeaa.NativeAaHandshakeManager
import com.andrerinas.openheadunit.device.ReverseCameraHold
import com.andrerinas.openheadunit.executive.AttemptTrigger
import com.andrerinas.openheadunit.executive.ConnectionMode
import com.andrerinas.openheadunit.executive.DisconnectReason
import com.andrerinas.openheadunit.executive.DriverProfile
import com.andrerinas.openheadunit.executive.EnrollmentState
import com.andrerinas.openheadunit.executive.ExecutiveConfig
import com.andrerinas.openheadunit.executive.ExecutiveLauncherController
import com.andrerinas.openheadunit.executive.ExecutiveLauncherPolicy
import com.andrerinas.openheadunit.executive.ExecutiveProfileStore
import com.andrerinas.openheadunit.executive.LifecycleEpoch
import com.andrerinas.openheadunit.executive.ProjectionProtocol
import com.andrerinas.openheadunit.main.MainActivity
import com.andrerinas.openheadunit.utils.BluetoothAddressSeedPolicy
import com.andrerinas.openheadunit.utils.Settings
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Runnable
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
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.CoroutineContext

/**
 * Deterministic regression tests for every finding (CR1-01 through CR1-13) from Claude's
 * Round 1 independent adversarial audit.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [29])
class ClaudeR1AuditRemediationTest {

    private val app: Application = RuntimeEnvironment.getApplication()

    private val driverAa = DriverProfile(
        id = "p-aa",
        driverName = "Driver A",
        deviceLabel = "Android Phone",
        protocol = ProjectionProtocol.ANDROID_AUTO,
        bluetoothAddress = "02:AA:00:00:00:01",
        enrollmentState = EnrollmentState.ENROLLED,
    )
    private val driverCp = DriverProfile(
        id = "p-cp",
        driverName = "Driver B",
        deviceLabel = "iPhone",
        protocol = ProjectionProtocol.CARPLAY,
        bluetoothAddress = "02:DD:00:00:00:03",
        enrollmentState = EnrollmentState.ENROLLED,
    )

    private fun setAapServiceInstance(service: AapService?) {
        AapService::class.java.getDeclaredField("instance").apply { isAccessible = true }.set(null, service)
    }

    private fun makeFakeWitsBinder(callStatusProvider: () -> Int?): IBinder = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code == 8) {
                data.enforceInterface("com.wits.pms.IPowerManagerAppService")
                val key = data.readString()
                if (key == KswStatus.CALL_STATUS) {
                    val v = callStatusProvider()
                    if (v != null && reply != null) {
                        reply.writeNoException()
                        reply.writeInt(v)
                        return true
                    }
                }
            }
            return false
        }
    }

    private val savedWriter = KswBluetoothLine.writer
    private val savedStartingCheck = KswBluetoothLine.startingCheck

    @Before
    @After
    fun resetState() {
        MainActivity.isForeground = false
        ProjectionRaiseGate.noteOurScreenInFront()
        ReverseCameraHold.process.disarm()
        BootCompleteReceiver.clearDeferredUnlockWatcher(app)
        KswStatus.resetCallStatusForTest()
        KswBluetoothLine.writer = savedWriter
        KswBluetoothLine.startingCheck = savedStartingCheck
        KswBluetoothLine.resetForTest()
        setAapServiceInstance(null)
    }

    // --- CR1-01: CALL_ON latch releases only after settle + fresh isCalling=0 + post-latch vendor CLEAR ---

    @Test
    fun `cr1_01 CALL_ON latch releases after settle only when fresh isCalling is 0 and vendor CLEAR is post-latch`() {
        val fakeClock = AtomicLong(10_000L)
        val vendorStatus = AtomicInteger(4) // active call initially
        KswStatus.isKswBuildOverrideForTest = true
        KswStatus.setCallStatusPollerHooksForTest(
            serviceBinder = { makeFakeWitsBinder { vendorStatus.get().takeIf { it >= 0 } } },
            clock = { fakeClock.get() },
            pollIntervalMs = 10L,
        )
        // Hook KswSettingsCallCache clock if present (will be added by CR1-01 fix)
        runCatching {
            val f = KswSettingsCallCache::class.java.getDeclaredField("clockMs").apply { isAccessible = true }
            f.set(KswSettingsCallCache, { fakeClock.get() })
        }
        KswSettingsCallCache.rawIntReaderForTest = { _, _ -> 0 }

        // Pre-latch vendor CLEAR sample at t=10_000
        vendorStatus.set(0)
        KswStatus.ensureCallStatusPolling()
        val deadlinePre = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (KswStatus.currentCallStatusSnapshot().state != KswStatus.VendorCallState.CLEAR && System.nanoTime() < deadlinePre) {
            Thread.yield()
        }
        assertEquals(KswStatus.VendorCallState.CLEAR, KswStatus.currentCallStatusSnapshot().state)

        // Latch CALL_ON at t=11_000 (simulating missed CALL_OFF after session end)
        fakeClock.set(11_000L)
        KswSettingsCallCache.noteCallOn()

        // Case 4: Inside settle window (t=12_000 < 14_000), still ACTIVE even if isCalling=0 & post-latch CLEAR
        fakeClock.set(12_000L)
        val deadlineInSettle = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (KswStatus.currentCallStatusSnapshot().updatedAtMs <= 11_000L && System.nanoTime() < deadlineInSettle) {
            Thread.yield()
        }
        assertEquals(
            "Inside settle window, CALL_ON latch must stay ACTIVE even with isCalling=0 and post-latch CLEAR",
            KswSettingsCallCache.CallingRead.ACTIVE,
            KswSettingsCallCache.readCalling(app.contentResolver, waitBudgetMs = 200L),
        )

        // Case 2: After settle (t=15_000), vendor becomes UNKNOWN/absent (-1) -> must stay ACTIVE
        vendorStatus.set(-1)
        fakeClock.set(15_000L)
        val deadlineUnknown = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (KswStatus.currentCallStatusSnapshot().state != KswStatus.VendorCallState.UNKNOWN_OR_STALE && System.nanoTime() < deadlineUnknown) {
            Thread.yield()
        }
        assertEquals(
            "When vendor status is unknown/stale after settle, CALL_ON latch must stay ACTIVE",
            KswSettingsCallCache.CallingRead.ACTIVE,
            KswSettingsCallCache.readCalling(app.contentResolver, waitBudgetMs = 200L),
        )

        // Case 3: Pre-latch vendor CLEAR sample only (updatedAtMs <= latchedAt) MUST stay ACTIVE!
        KswStatus.setCallStatusPollerHooksForTest(serviceBinder = null, clock = { fakeClock.get() })
        KswStatus.isKswBuildOverrideForTest = true
        fakeClock.set(18_000L)
        KswStatus.setCallStatusOverrideForTest(KswStatus.VendorCallState.CLEAR) // sampled at t=18_000
        fakeClock.set(19_000L)
        KswSettingsCallCache.noteCallOn() // latched at t=19_000 (AFTER the CLEAR sample!)
        fakeClock.set(22_500L) // past 3s settle (22_500 - 19_000 = 3_500)
        assertEquals(
            "Pre-latch vendor CLEAR sample must NOT release CALL_ON latch",
            KswSettingsCallCache.CallingRead.ACTIVE,
            KswSettingsCallCache.readCalling(app.contentResolver, waitBudgetMs = 200L),
        )

        // Case 1: Now vendor emits a fresh CLEAR sample strictly AFTER latch (t=22_500 > 19_000) + isCalling=0 -> releases to CLEAR!
        KswStatus.setCallStatusOverrideForTest(KswStatus.VendorCallState.CLEAR) // sampled at t=22_500 > 19_000!
        assertEquals(
            "After settle with fresh isCalling=0 and post-latch vendor CLEAR, CALL_ON latch must release to CLEAR",
            KswSettingsCallCache.CallingRead.CLEAR,
            KswSettingsCallCache.readCalling(app.contentResolver, waitBudgetMs = 200L),
        )
    }

    // --- CR1-02: Re-dial ALWAYS requires elapsed >= minPageTimeoutMs (ignores 51ms hangup DT) ---

    @Test
    fun `cr1_02 redial ignores 51ms hangup DT even with no prior projection phone and triggers only on 5_3s Page Timeout`() {
        // CR2-06: use deterministic controlled CoroutineDispatcher (zero timed waits!).
        val queued = ArrayList<Runnable>()
        val immediateDispatcher = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                queued += block
            }
        }
        fun drain() {
            while (queued.isNotEmpty()) {
                queued.removeAt(0).run()
            }
        }
        val scope = CoroutineScope(immediateDispatcher + SupervisorJob())
        try {
            val redialCount = AtomicInteger(0)
            val callBack = mock<KswCallBack>()
            whenever(callBack.callAddress(any(), any(), anyOrNull(), any(), any())).thenAnswer {
                redialCount.incrementAndGet()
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
            val mockApp = mock<App>()
            App::class.java.getDeclaredField("component\$delegate")
                .apply { isAccessible = true }.set(mockApp, lazyOf(component))

            // Use a REAL WifiDirectManager mock inside WifiLauncherManager (NOT isArrivingOverride!)
            val p2p = mock<WifiDirectManager>()
            val phoneInGroupFlag = AtomicBoolean(false)
            whenever(p2p.phoneInGroup).thenAnswer { phoneInGroupFlag.get() }
            val shared = mock<WifiLauncherSharedServices>()
            whenever(shared.wifiDirectManager).thenReturn(p2p)
            val wlm = mock<WifiLauncherManager>()
            whenever(wlm.sharedServices).thenReturn(shared)
            whenever(wlm.active).thenReturn(null)

            val service = mock<AapService>(defaultAnswer = CALLS_REAL_METHODS)
            doReturn(mockApp).whenever(service).applicationContext
            doReturn(null).whenever(service).carPlayWirelessManagerIfMade
            AapService::class.java.getDeclaredField("serviceScope").apply { isAccessible = true }.set(service, scope)
            AapService::class.java.getDeclaredField("kswCallBack").apply { isAccessible = true }.set(service, callBack)
            AapService::class.java.getDeclaredField("isDestroying").apply { isAccessible = true }.set(service, false)
            AapService::class.java.getDeclaredField("wifiLauncherManager")
                .apply { isAccessible = true }.set(service, wlm)

            // Case 1: 51ms DT must NOT trigger redial even when no projection phone was previously connected!
            val token = KswCallRetirementToken(attemptId = 201L)
            val clock = AtomicLong(100_000L)
            service.scheduleSingleRedialOnModuleDisconnect(
                targetAddress = driverAa.bluetoothAddress!!,
                iphone = false,
                attemptId = 201L,
                callToken = token,
                minPageTimeoutMs = 2_000L,
                watchTimeoutMs = 5_000L,
                settleDelayMs = 0L,
                clockMs = { clock.get() },
                dispatcher = immediateDispatcher,
            )
            drain()
            clock.set(100_051L) // 51ms after dial — immediate AT#CC hang-up!
            KswModule.notifyDisconnectForTest()
            drain()
            assertEquals("51ms hangup DT must NEVER trigger a re-dial", 0, redialCount.get())

            // Later real 5.3s Page Timeout DT triggers exactly 1 re-dial
            clock.set(105_300L)
            KswModule.notifyDisconnectForTest()
            drain()
            assertEquals("5.3s Page Timeout DT must trigger exactly one re-dial", 1, redialCount.get())
            verify(callBack, times(1)).callAddress(eq(driverAa.bluetoothAddress!!), eq(false), eq(token), eq(false), any())

            // Case 2: 51ms DT, then real phoneInGroup becomes true at 2.6s -> zero re-dials even if late DT arrives!
            val redialCount2 = AtomicInteger(0)
            whenever(callBack.callAddress(any(), any(), anyOrNull(), any(), any())).thenAnswer {
                redialCount2.incrementAndGet()
                true
            }
            val token2 = KswCallRetirementToken(attemptId = 202L)
            val clock2 = AtomicLong(200_000L)
            phoneInGroupFlag.set(false)
            service.scheduleSingleRedialOnModuleDisconnect(
                targetAddress = driverAa.bluetoothAddress!!,
                iphone = false,
                attemptId = 202L,
                callToken = token2,
                minPageTimeoutMs = 2_000L,
                watchTimeoutMs = 5_000L,
                settleDelayMs = 0L,
                clockMs = { clock2.get() },
                dispatcher = immediateDispatcher,
            )
            drain()
            clock2.set(200_051L)
            KswModule.notifyDisconnectForTest()
            drain()
            clock2.set(202_600L)
            phoneInGroupFlag.set(true) // Phone arrived on p2p0!
            KswModule.notifyDisconnectForTest()
            drain()
            assertEquals(
                "Phone arriving on real wifiDirectManager.phoneInGroup must suppress re-dial",
                0,
                redialCount2.get(),
            )
        } finally {
            scope.cancel()
        }
    }

    // --- CR1-03: Option 1 Sink OFF->ON->OFF blanks unit's own MAC & ZJ seeder obeys resolveForUnit ---

    @Test
    fun `cr1_03 Option 1 sink OFF-ON-OFF clears unit own MAC and keeps manual OEM MAC`() {
        val unitMac = "02:CC:00:00:00:10"
        val manualOemMac = "00:1A:7D:DA:71:13"
        val knownPhones = setOf("02:BB:00:00:00:02")

        // Sink OFF -> ""
        val step1 = BluetoothAddressSeedPolicy.resolveForUnit(
            stored = "",
            detected = unitMac,
            knownPhoneAddresses = knownPhones,
            keepCallsOnPhone = true,
            enableAudioSink = false,
        )
        assertEquals("", step1)

        // Sink ON -> unit MAC seeded
        val step2 = BluetoothAddressSeedPolicy.resolveForUnit(
            stored = step1,
            detected = unitMac,
            knownPhoneAddresses = knownPhones,
            keepCallsOnPhone = true,
            enableAudioSink = true,
        )
        assertEquals(unitMac, step2)

        // Sink OFF again -> unit's own MAC MUST revert to blank under Option 1!
        val step3 = BluetoothAddressSeedPolicy.resolveForUnit(
            stored = step2,
            detected = unitMac,
            knownPhoneAddresses = knownPhones,
            keepCallsOnPhone = true,
            enableAudioSink = false,
        )
        assertEquals("Turning Audio Sink back OFF must clear the unit's own auto-seeded MAC under Option 1", "", step3)

        // Manual OEM car BT MAC stays untouched across OFF -> ON -> OFF!
        val manual1 = BluetoothAddressSeedPolicy.resolveForUnit(
            stored = manualOemMac,
            detected = unitMac,
            knownPhoneAddresses = knownPhones,
            keepCallsOnPhone = true,
            enableAudioSink = false,
        )
        val manual2 = BluetoothAddressSeedPolicy.resolveForUnit(
            stored = manual1,
            detected = unitMac,
            knownPhoneAddresses = knownPhones,
            keepCallsOnPhone = true,
            enableAudioSink = true,
        )
        val manual3 = BluetoothAddressSeedPolicy.resolveForUnit(
            stored = manual2,
            detected = unitMac,
            knownPhoneAddresses = knownPhones,
            keepCallsOnPhone = true,
            enableAudioSink = false,
        )
        assertEquals(manualOemMac, manual1)
        assertEquals(manualOemMac, manual2)
        assertEquals(manualOemMac, manual3)
    }

    @Test
    fun `cr1_03a NativeAaHandshakeManager seedBluetoothAddressFromModule obeys Option 1 and rejects known phone MAC`() {
        val settings = Settings(app)
        settings.keepCallsOnPhone = true
        settings.enableAudioSink = false
        settings.bluetoothAddress = ""
        app.getSharedPreferences("carplay_ksw", Context.MODE_PRIVATE).edit()
            .putStringSet("iphones", setOf("02BB00000002"))
            .commit()

        val mockService = mock<AapService>()
        whenever(mockService.applicationContext).thenReturn(app)
        whenever(mockService.getSharedPreferences(any(), any())).thenAnswer { inv ->
            app.getSharedPreferences(inv.getArgument(0), inv.getArgument(1))
        }
        val mgr = mock<NativeAaHandshakeManager>(defaultAnswer = CALLS_REAL_METHODS)
        NativeAaHandshakeManager::class.java.getDeclaredField("context").apply { isAccessible = true }.set(mgr, mockService)
        NativeAaHandshakeManager::class.java.getDeclaredField("settings").apply { isAccessible = true }.set(mgr, settings)

        // KSW ZJ route must read persist.sys.zj.bt (kswModuleAddress), NEVER persist.zj.BTmac!
        assertEquals(
            null,
            mgr.resolveZjModuleSeedAddress(
                isKsw = true,
                kswModuleAddress = null,
                zjPropertyAddress = "02:BB:00:00:00:02",
            ),
        )
        assertEquals(
            "02:CC:00:00:00:10",
            mgr.resolveZjModuleSeedAddress(
                isKsw = true,
                kswModuleAddress = "02:CC:00:00:00:10",
                zjPropertyAddress = "02:BB:00:00:00:02",
            ),
        )
        // Non-KSW ZJ route retains zjPropertyAddress behavior
        assertEquals(
            "AA:BB:CC:DD:EE:FF",
            mgr.resolveZjModuleSeedAddress(
                isKsw = false,
                kswModuleAddress = null,
                zjPropertyAddress = "AA:BB:CC:DD:EE:FF",
            ),
        )

        val seedMethod = NativeAaHandshakeManager::class.java
            .getDeclaredMethod("seedBluetoothAddressFromModule", String::class.java)
            .apply { isAccessible = true }
        seedMethod.invoke(mgr, "02:BB:00:00:00:02")
        assertEquals(
            "seedBluetoothAddressFromModule must NOT write a phone MAC or seed under Option 1",
            "",
            settings.bluetoothAddress,
        )

        // Announce-time backstop: Option 1 with unit's own MAC already stored -> withheld!
        assertEquals(
            "",
            BluetoothAddressSeedPolicy.effectiveAnnounceAddress(
                configured = "02:CC:00:00:00:10",
                detectedUnitMac = "02:CC:00:00:00:10",
                knownPhoneAddresses = setOf("02:BB:00:00:00:02"),
                keepCallsOnPhone = true,
                enableAudioSink = false,
            ),
        )
        // Manual BMW OEM MAC stays announced even under Option 1
        assertEquals(
            "00:1A:7D:DA:71:13",
            BluetoothAddressSeedPolicy.effectiveAnnounceAddress(
                configured = "00:1A:7D:DA:71:13",
                detectedUnitMac = "02:CC:00:00:00:10",
                knownPhoneAddresses = setOf("02:BB:00:00:00:02"),
                keepCallsOnPhone = true,
                enableAudioSink = false,
            ),
        )
    }

    @Test
    fun `cr1_04_guards automatic KswCallBack dial respects START_MS QUIET_MS GAP_MS and call safety`() {
        android.provider.Settings.System.putInt(app.contentResolver, KswCallCover.CALLING, 0)
        android.provider.Settings.System.putInt(app.contentResolver, com.andrerinas.openheadunit.connection.carplaynative.ksw.KswCallRelease.ON_PHONE, 0)
        KswStatus.setCallStatusOverrideForTest(KswStatus.VendorCallState.CLEAR)
        KswBluetoothLine.startingCheck = { false }
        val written = CopyOnWriteArrayList<String>()
        KswBluetoothLine.writer = { _, bytes ->
            written += String(bytes)
            true
        }
        val calls = KswCallBack(app, object : KswCallBack.Host {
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
            val token = KswCallRetirementToken(attemptId = 404L)
            assertTrue(calls.callAddress(driverCp.bluetoothAddress!!, iphone = true, retirement = token, automatic = true))
            // Inside START_MS (t=10_000 < 40_000) -> deferred, 0 UART bytes!
            calls.callForButton(10_000L)
            assertEquals("No automatic dial inside START_MS", 0, written.size)
            // Past START_MS (t=45_000) -> dials CarPlay iPhone ONLY (never Android phone!)
            calls.callForButton(45_000L)
            assertEquals(1, written.size)
            assertTrue(written.single().contains("AT#CC02DD00000003"))

            // Next automatic dial inside GAP_MS (45_000 + 20_000 = 65_000) -> deferred!
            val token2 = KswCallRetirementToken(attemptId = 405L)
            assertTrue(calls.callAddress(driverAa.bluetoothAddress!!, iphone = false, retirement = token2, automatic = true))
            calls.callForButton(55_000L)
            assertEquals("No automatic dial inside GAP_MS", 1, written.size)
            // Call becomes unknown -> vetoed (0 bytes!)
            KswStatus.setCallStatusOverrideForTest(KswStatus.VendorCallState.UNKNOWN_OR_STALE)
            calls.callForButton(70_000L)
            assertEquals("No automatic dial when vendor call status is unknown", 1, written.size)
        } finally {
            calls.stop()
        }
    }

    // --- CR1-04: Automatic attempts (AUTO_LAST, AUTO_PREFERRED, AUTO_FALLBACK) issue one targeted dial ---

    @Test
    fun `cr1_04 automatic Executive triggers dial the attempt target address instead of leaving nobody dialling`() {
        val scope = CoroutineScope(Dispatchers.Unconfined + SupervisorJob())
        try {
            for (trigger in listOf(AttemptTrigger.AUTO_LAST, AttemptTrigger.AUTO_PREFERRED, AttemptTrigger.AUTO_FALLBACK)) {
                val dialedAddresses = CopyOnWriteArrayList<Pair<String, Boolean>>()
                val callBack = mock<KswCallBack>()
                whenever(callBack.callAddressWithResult(any(), any(), anyOrNull(), any(), anyOrNull(), any(), anyOrNull(), any())).thenAnswer { inv ->
                    dialedAddresses += (inv.getArgument<String>(0) to inv.getArgument<Boolean>(1))
                    KswCallBack.CallAddressResult.QUEUED
                }
                val policy = mock<ExecutiveLauncherPolicy>()
                whenever(policy.currentAttempt()).thenReturn(
                    com.andrerinas.openheadunit.executive.ActiveAttempt(
                        attemptId = 500L,
                        profileId = driverAa.id,
                        protocol = ProjectionProtocol.ANDROID_AUTO,
                        trigger = trigger,
                        startedAtMs = 50_000L,
                        stageLabel = "Connecting…",
                    )
                )
                val exec = mock<ExecutiveLauncherController>()
                whenever(exec.isAttemptActive(500L)).thenReturn(true)
                whenever(exec.isUnitCallActive()).thenReturn(false)
                whenever(exec.policy).thenReturn(policy)
                val comm = mock<CommManager>()
                whenever(comm.isBusy).thenReturn(false)
                whenever(comm.isConnected).thenReturn(false)
                val component = mock<AppComponent>()
                whenever(component.executiveLauncher).thenReturn(exec)
                whenever(component.commManager).thenReturn(comm)
                val mockApp = mock<App>()
                App::class.java.getDeclaredField("component\$delegate")
                    .apply { isAccessible = true }.set(mockApp, lazyOf(component))

                val hs = mock<NativeAaHandshakeManager>()
                whenever(hs.isStarted()).thenReturn(true)
                whenever(hs.isActive()).thenReturn(true)
                val nativeLauncher = mock<WifiLauncherNative>()
                whenever(nativeLauncher.handshakeManager).thenReturn(hs)
                val shared = mock<WifiLauncherSharedServices>()
                val wlm = mock<WifiLauncherManager>()
                whenever(wlm.active).thenReturn(nativeLauncher)
                whenever(wlm.activeIsStarted).thenReturn(true)
                whenever(wlm.sharedServices).thenReturn(shared)

                val service = mock<AapService>(defaultAnswer = CALLS_REAL_METHODS)
                doReturn(mockApp).whenever(service).applicationContext
                doReturn(null).whenever(service).carPlayWirelessManagerIfMade
                AapService::class.java.getDeclaredField("serviceScope").apply { isAccessible = true }.set(service, scope)
                AapService::class.java.getDeclaredField("kswCallBack").apply { isAccessible = true }.set(service, callBack)
                AapService::class.java.getDeclaredField("isDestroying").apply { isAccessible = true }.set(service, false)
                AapService::class.java.getDeclaredField("executiveAaCallLock").apply { isAccessible = true }.set(service, Any())
                AapService::class.java.getDeclaredField("wifiLauncherManager").apply { isAccessible = true }.set(service, wlm)

                val bridgeField = AapService::class.java.getDeclaredField("executiveTransportBridge").apply { isAccessible = true }
                val realService = org.robolectric.Robolectric.buildService(AapService::class.java).get()
                val bridgeClass = bridgeField.get(realService).javaClass
                val boundBridge = bridgeClass.getDeclaredConstructor(AapService::class.java)
                    .apply { isAccessible = true }.newInstance(service) as ExecutiveLauncherController.TransportBridge

                boundBridge.startAndroidAutoForProfile(driverAa, attemptId = 500L)
                shadowOf(Looper.getMainLooper()).idle()

                assertEquals(
                    "Trigger $trigger must issue exactly 1 targeted dial to ${driverAa.bluetoothAddress}",
                    listOf(driverAa.bluetoothAddress!! to false),
                    dialedAddresses.toList(),
                )
            }
        } finally {
            scope.cancel()
        }
    }

    // --- CR1-05: Auto-connect re-evaluates on 2s poll until epoch is evaluated ---

    @Test
    fun `cr1_05 controller re-evaluates auto-start on poll when initial call state was unknown or active`() {
        val callState = AtomicReference<Boolean?>(null)
        val now = AtomicLong(10_000L)
        val startedAttempts = CopyOnWriteArrayList<Pair<String, Long>>()
        val settings = Settings(app)
        settings.executiveLauncherEnabled = true
        val store = ExecutiveProfileStore(
            prefs = app.getSharedPreferences("exec_cr1_05_test", Context.MODE_PRIVATE).also { it.edit().clear().commit() },
        )
        val initialCfg = ExecutiveConfig(
            mode = ConnectionMode.LAST_CONNECTED,
            lastConnectedProfileId = driverAa.id,
            lastConnectedAnchorAddress = driverAa.bluetoothAddress,
            profiles = listOf(driverAa, driverCp),
        )
        store.save(initialCfg)

        val controller = ExecutiveLauncherController(
            context = app,
            settings = settings,
            store = store,
            clockMs = { now.get() },
            bootCountProvider = { 7 },
            activeCallProvider = { callState.get() },
            bluetoothReadyProvider = { null to null },
        )
        controller.attachBridge(object : ExecutiveLauncherController.TransportBridge {
            override fun startAndroidAutoForProfile(profile: DriverProfile, attemptId: Long) {
                startedAttempts += profile.id to attemptId
            }
            override fun startCarPlayForProfile(profile: DriverProfile, attemptId: Long) {
                startedAttempts += profile.id to attemptId
            }
            override fun disconnectAndroidAuto(operationId: Long, reason: DisconnectReason) = Unit
            override fun disconnectCarPlay(operationId: Long, reason: DisconnectReason) = Unit
            override fun cancelPendingBringUp(operationId: Long, protocol: ProjectionProtocol) = Unit
            override fun releasePendingReservation(operationId: Long, transportToken: String, protocol: ProjectionProtocol) = Unit
        })

        // Initial service ready while call status is unknown -> paused, zero starts
        controller.onServiceReady()
        assertEquals(0, startedAttempts.size)

        // Advance Main looper 2s while still unknown -> still zero starts
        now.addAndGet(ExecutiveLauncherController.BLUETOOTH_READY_POLL_MS)
        shadowOf(Looper.getMainLooper()).idleFor(ExecutiveLauncherController.BLUETOOTH_READY_POLL_MS, TimeUnit.MILLISECONDS)
        assertEquals(0, startedAttempts.size)

        // Call status becomes CLEAR -> next 2s poll MUST re-evaluate and start exactly 1 auto attempt!
        callState.set(false)
        now.addAndGet(ExecutiveLauncherController.BLUETOOTH_READY_POLL_MS)
        shadowOf(Looper.getMainLooper()).idleFor(ExecutiveLauncherController.BLUETOOTH_READY_POLL_MS, TimeUnit.MILLISECONDS)
        assertEquals(
            "Auto-connect must re-evaluate and start once call status becomes CLEAR",
            1,
            startedAttempts.size,
        )
        assertEquals(driverAa.id, startedAttempts.single().first)

        // Sub-case B: active call -> clear => 1 attempt
        val callStateB = AtomicReference<Boolean?>(true)
        val startedB = CopyOnWriteArrayList<Pair<String, Long>>()
        val storeB = ExecutiveProfileStore(
            prefs = app.getSharedPreferences("exec_cr1_05_test_b", Context.MODE_PRIVATE).also { it.edit().clear().commit() },
        )
        storeB.save(initialCfg)
        val ctrlB = ExecutiveLauncherController(
            context = app,
            settings = settings,
            store = storeB,
            clockMs = { now.get() },
            bootCountProvider = { 8 },
            activeCallProvider = { callStateB.get() },
            bluetoothReadyProvider = { null to null },
        )
        ctrlB.attachBridge(object : ExecutiveLauncherController.TransportBridge {
            override fun startAndroidAutoForProfile(profile: DriverProfile, attemptId: Long) { startedB += profile.id to attemptId }
            override fun startCarPlayForProfile(profile: DriverProfile, attemptId: Long) { startedB += profile.id to attemptId }
            override fun disconnectAndroidAuto(operationId: Long, reason: DisconnectReason) = Unit
            override fun disconnectCarPlay(operationId: Long, reason: DisconnectReason) = Unit
            override fun cancelPendingBringUp(operationId: Long, protocol: ProjectionProtocol) = Unit
            override fun releasePendingReservation(operationId: Long, transportToken: String, protocol: ProjectionProtocol) = Unit
        })
        ctrlB.onServiceReady()
        assertEquals(0, startedB.size)
        callStateB.set(false)
        now.addAndGet(ExecutiveLauncherController.BLUETOOTH_READY_POLL_MS)
        shadowOf(Looper.getMainLooper()).idleFor(ExecutiveLauncherController.BLUETOOTH_READY_POLL_MS, TimeUnit.MILLISECONDS)
        assertEquals("Active call -> clear must trigger 1 auto attempt", 1, startedB.size)

        // Sub-case C: unknown -> manual tap in between -> clear => 0 auto attempts
        val callStateC = AtomicReference<Boolean?>(null)
        val startedC = CopyOnWriteArrayList<Pair<String, Long>>()
        val storeC = ExecutiveProfileStore(
            prefs = app.getSharedPreferences("exec_cr1_05_test_c", Context.MODE_PRIVATE).also { it.edit().clear().commit() },
        )
        storeC.save(initialCfg)
        val ctrlC = ExecutiveLauncherController(
            context = app,
            settings = settings,
            store = storeC,
            clockMs = { now.get() },
            bootCountProvider = { 9 },
            activeCallProvider = { callStateC.get() },
            bluetoothReadyProvider = { null to null },
        )
        ctrlC.attachBridge(object : ExecutiveLauncherController.TransportBridge {
            override fun startAndroidAutoForProfile(profile: DriverProfile, attemptId: Long) { startedC += profile.id to attemptId }
            override fun startCarPlayForProfile(profile: DriverProfile, attemptId: Long) { startedC += profile.id to attemptId }
            override fun disconnectAndroidAuto(operationId: Long, reason: DisconnectReason) = Unit
            override fun disconnectCarPlay(operationId: Long, reason: DisconnectReason) = Unit
            override fun cancelPendingBringUp(operationId: Long, protocol: ProjectionProtocol) = Unit
            override fun releasePendingReservation(operationId: Long, transportToken: String, protocol: ProjectionProtocol) = Unit
        })
        ctrlC.onServiceReady()
        assertEquals(0, startedC.size)
        // User taps a driver manually (or cancels -> manual hold) before call clears
        callStateC.set(false)
        ctrlC.onUserTapProfile(driverCp.id)
        assertEquals(1, startedC.size)
        assertEquals(driverCp.id, startedC.single().first)
        // Next poll must NOT fire any extra auto-start!
        now.addAndGet(ExecutiveLauncherController.BLUETOOTH_READY_POLL_MS)
        shadowOf(Looper.getMainLooper()).idleFor(ExecutiveLauncherController.BLUETOOTH_READY_POLL_MS, TimeUnit.MILLISECONDS)
        assertEquals("Manual tap in between must prevent extra auto attempt", 1, startedC.size)
    }

    // --- CR1-06: Concurrent settings reads join the in-flight future within budget ---

    @Test
    fun `cr1_06 overlapping settings reads join the in-flight read and return CLEAR with one underlying read`() {
        val readStarted = CountDownLatch(1)
        val allowFinish = CountDownLatch(1)
        val underlyingReads = AtomicInteger(0)
        KswSettingsCallCache.rawIntReaderForTest = { _, _ ->
            underlyingReads.incrementAndGet()
            readStarted.countDown()
            allowFinish.await(2, TimeUnit.SECONDS)
            0
        }

        val r1 = AtomicReference<KswSettingsCallCache.CallingRead?>()
        val r2 = AtomicReference<KswSettingsCallCache.CallingRead?>()
        val t1Done = CountDownLatch(1)
        val t2Done = CountDownLatch(1)

        val t1 = Thread {
            r1.set(KswSettingsCallCache.readCalling(app.contentResolver, waitBudgetMs = 500L))
            t1Done.countDown()
        }
        t1.start()
        assertTrue(readStarted.await(2, TimeUnit.SECONDS))

        // Overlapping second caller joins the same in-flight read while t1 is waiting
        val t2 = Thread {
            r2.set(KswSettingsCallCache.readCalling(app.contentResolver, waitBudgetMs = 500L))
            t2Done.countDown()
        }
        t2.start()
        // Wait briefly until t2 is blocked inside readCalling (not finished prematurely with UNAVAILABLE!)
        assertFalse("Second concurrent caller must join in-flight read rather than failing immediately", t2Done.await(40, TimeUnit.MILLISECONDS))

        allowFinish.countDown()
        assertTrue(t1Done.await(2, TimeUnit.SECONDS))
        assertTrue(t2Done.await(2, TimeUnit.SECONDS))
        assertEquals(KswSettingsCallCache.CallingRead.CLEAR, r1.get())
        assertEquals(KswSettingsCallCache.CallingRead.CLEAR, r2.get())
        assertEquals("Both callers should share 1 underlying read", 1, underlyingReads.get())

        // Stalled provider: first caller times out, second caller returns UNAVAILABLE immediately (0ms wait)!
        val stallStarted = CountDownLatch(1)
        val releaseStall = CountDownLatch(1)
        KswSettingsCallCache.rawIntReaderForTest = { _, _ ->
            stallStarted.countDown()
            releaseStall.await(2, TimeUnit.SECONDS)
            0
        }
        val firstRes = KswSettingsCallCache.readCalling(app.contentResolver, waitBudgetMs = 20L)
        assertEquals(KswSettingsCallCache.CallingRead.UNAVAILABLE, firstRes)
        assertTrue(stallStarted.await(1, TimeUnit.SECONDS))
        val tStartNs = System.nanoTime()
        val secondRes = KswSettingsCallCache.readCalling(app.contentResolver, waitBudgetMs = 500L)
        val secondElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - tStartNs)
        releaseStall.countDown()
        assertEquals(KswSettingsCallCache.CallingRead.UNAVAILABLE, secondRes)
        assertTrue("Stalled provider must fail fast for subsequent callers (took ${secondElapsedMs}ms)", secondElapsedMs < 100L)
    }

    // --- CR1-07: Unknown call state during recovery defers (3 x 5s) instead of immediate manualHold ---

    @Test
    fun `cr1_07 unknown call state during recovery defers in bounded 3x5s window across all 4 entry points`() {
        val cfg = ExecutiveConfig(
            mode = ConnectionMode.LAST_CONNECTED,
            lastConnectedProfileId = driverAa.id,
            lastConnectedAnchorAddress = driverAa.bluetoothAddress,
            profiles = listOf(driverAa, driverCp),
        )

        // Entry point 1: onSessionEnded(TRANSIENT_TRANSPORT_LOSS, activeCallOnUnit = null)
        run {
            val policy = ExecutiveLauncherPolicy(cfg, initialEpoch = LifecycleEpoch(10, 0L))
            val res = policy.tryReserveAdmission("aa:1", ProjectionProtocol.ANDROID_AUTO, driverAa.bluetoothAddress, nowMs = 1_000L).reservation!!
            val tok = policy.commitReservation(res.reservationId, driverAa.bluetoothAddress, nowMs = 1_100L).snapshot.committedSession!!.sessionToken
            val drop = policy.onSessionEnded(tok, DisconnectReason.TRANSIENT_TRANSPORT_LOSS, nowMs = 5_000L, activeCallOnUnit = null)
            assertFalse("onSessionEnded with unknown call must defer, not immediately hold", drop.snapshot.manualHold)
            assertTrue("Must not emit StartConnect while call state is unknown", drop.effects.none { it is ExecutiveLauncherPolicy.Effect.StartConnect })
            val sched = drop.effects.filterIsInstance<ExecutiveLauncherPolicy.Effect.ScheduleRecovery>().single()
            assertEquals(ExecutiveLauncherPolicy.ACTIVE_CALL_DEFER_MS, sched.delayMs)
            // Clears within window -> resumes!
            val resumed = policy.onScheduledRecoveryDue(sched.generation, nowMs = 10_000L, activeCallOnUnit = false)
            assertTrue(resumed.effects.any { it is ExecutiveLauncherPolicy.Effect.StartConnect })
        }

        // Entry points 2, 3, 4: onAttemptFailed + onTeardownCompleted + onScheduledRecoveryDue with activeCallOnUnit = null
        run {
            val policy = ExecutiveLauncherPolicy(cfg, initialEpoch = LifecycleEpoch(11, 0L))
            val res = policy.tryReserveAdmission("aa:2", ProjectionProtocol.ANDROID_AUTO, driverAa.bluetoothAddress, nowMs = 1_000L).reservation!!
            val tok = policy.commitReservation(res.reservationId, driverAa.bluetoothAddress, nowMs = 1_100L).snapshot.committedSession!!.sessionToken
            val s1 = policy.onSessionEnded(tok, DisconnectReason.TRANSIENT_TRANSPORT_LOSS, nowMs = 5_000L, activeCallOnUnit = false)
                .effects.filterIsInstance<ExecutiveLauncherPolicy.Effect.ScheduleRecovery>().single()
            val a1 = policy.onScheduledRecoveryDue(s1.generation, nowMs = 7_000L, activeCallOnUnit = false)
                .effects.filterIsInstance<ExecutiveLauncherPolicy.Effect.StartConnect>().single().attempt

            // Entry point 2: onAttemptFailed with unknown call -> retiring with pending SAME_PEER_RECOVERY (not immediate manualHold)
            val f1 = policy.onAttemptFailed(a1.attemptId, "Timeout", nowMs = 37_000L, activeCallOnUnit = null)
            assertFalse("onAttemptFailed with unknown call must not immediately arm manualHold", f1.snapshot.manualHold)
            val td1 = f1.effects.filterIsInstance<ExecutiveLauncherPolicy.Effect.TearDownAttempt>().single()

            // Entry point 3: onTeardownCompleted with unknown call -> deferral 1/3 (zero StartConnect)
            val d1 = policy.onTeardownCompleted(td1.operationId, nowMs = 37_500L, activeCallOnUnit = null)
            assertFalse("onTeardownCompleted with unknown call must defer (1/3)", d1.snapshot.manualHold)
            assertTrue(d1.effects.none { it is ExecutiveLauncherPolicy.Effect.StartConnect })
            var sched = d1.effects.filterIsInstance<ExecutiveLauncherPolicy.Effect.ScheduleRecovery>().single()

            // Entry point 4: onScheduledRecoveryDue with unknown call -> deferrals 2/3, 3/3, then hold!
            val d2 = policy.onScheduledRecoveryDue(sched.generation, nowMs = 42_500L, activeCallOnUnit = null)
            assertFalse("2nd unknown deferral must not hold yet", d2.snapshot.manualHold)
            assertTrue(d2.effects.none { it is ExecutiveLauncherPolicy.Effect.StartConnect })
            sched = d2.effects.filterIsInstance<ExecutiveLauncherPolicy.Effect.ScheduleRecovery>().single()

            val d3 = policy.onScheduledRecoveryDue(sched.generation, nowMs = 47_500L, activeCallOnUnit = null)
            assertFalse("3rd unknown deferral must not hold yet", d3.snapshot.manualHold)
            assertTrue(d3.effects.none { it is ExecutiveLauncherPolicy.Effect.StartConnect })
            sched = d3.effects.filterIsInstance<ExecutiveLauncherPolicy.Effect.ScheduleRecovery>().single()

            val held = policy.onScheduledRecoveryDue(sched.generation, nowMs = 52_500L, activeCallOnUnit = null)
            assertTrue("Exhausted 3x5s unknown-call deferral must enter durable manualHold", held.snapshot.manualHold)
            assertTrue(held.effects.any { it is ExecutiveLauncherPolicy.Effect.PersistConfig && it.config.holdState.manualHold })
        }
    }

    // --- CR1-08: Tap while Bluetooth is starting keeps dial queued until startup ends ---

    @Test
    fun `cr1_08 executive callAddress stays queued while Bluetooth is starting and dials once startup ends`() {
        android.provider.Settings.System.putInt(app.contentResolver, KswCallCover.CALLING, 0)
        KswStatus.setCallStatusOverrideForTest(KswStatus.VendorCallState.CLEAR)
        val btStarting = AtomicBoolean(true)
        val written = CopyOnWriteArrayList<String>()
        KswBluetoothLine.startingCheck = { btStarting.get() }
        KswBluetoothLine.writer = { _, bytes ->
            written += String(bytes)
            true
        }

        val calls = KswCallBack(app, object : KswCallBack.Host {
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
            val token = KswCallRetirementToken(attemptId = 801L)
            val doneResult = AtomicReference<Boolean?>(null)
            val doneLatch = CountDownLatch(1)
            assertTrue(calls.callAddress(driverAa.bluetoothAddress!!, iphone = false, retirement = token) {
                doneResult.set(it)
                doneLatch.countDown()
            })

            // Tick while BT is starting -> zero UART bytes, request NOT dropped!
            calls.callForButton(50_000L)
            assertEquals("Zero UART writes while BT is starting", 0, written.size)
            assertFalse("Request must stay queued while BT is starting, not answered false immediately", doneLatch.count == 0L)

            // BT finishes starting -> next tick sends exactly 1 AT#CC!
            btStarting.set(false)
            calls.callForButton(51_000L)
            assertTrue("Dial must complete once BT startup finishes", doneLatch.await(1, TimeUnit.SECONDS))
            assertEquals(true, doneResult.get())
            assertEquals(1, written.size)
            assertTrue(written.single().contains("AT#CC02AA00000001"))

            // Cancel during startup -> 0 writes after startup ends!
            btStarting.set(true)
            val tokenCancel = KswCallRetirementToken(attemptId = 802L)
            assertTrue(calls.callAddress(driverCp.bluetoothAddress!!, iphone = true, retirement = tokenCancel))
            calls.callForButton(52_000L)
            calls.retireCall(tokenCancel)
            btStarting.set(false)
            calls.callForButton(53_000L)
            assertEquals("Cancelled request during startup must write 0 bytes after startup ends", 1, written.size)

            // Active call begins during startup -> 0 writes after startup ends!
            btStarting.set(true)
            val tokenCall = KswCallRetirementToken(attemptId = 803L)
            assertTrue(calls.callAddress(driverCp.bluetoothAddress!!, iphone = true, retirement = tokenCall))
            calls.callForButton(54_000L)
            android.provider.Settings.System.putInt(app.contentResolver, KswCallCover.CALLING, 1)
            btStarting.set(false)
            calls.callForButton(55_000L)
            assertEquals("Active call during startup must block dial once startup ends", 1, written.size)
        } finally {
            calls.stop()
        }
    }

    // --- CR1-09: Boot token commits on MainActivity resume, allowing 1 retry if never resumed ---

    @Test
    fun `cr1_09 boot raise token allows one retry on BOOT_COMPLETED when MainActivity never resumed`() {
        val gate = BootRaiseGate()
        // Simulate requesting a boot raise (not yet confirmed resumed)
        val reqMethod = runCatching {
            BootRaiseGate::class.java.getDeclaredMethod("recordBootRaiseRequested", java.lang.Integer::class.java)
        }.getOrNull()
        assertNotNull("BootRaiseGate must distinguish requested vs resumed boot raise (CR1-09)", reqMethod)
        reqMethod!!.invoke(gate, 1)
        assertFalse(
            "Unconfirmed boot raise must allow one retry when BOOT_COMPLETED arrives",
            gate.isDuplicateBootRaise(1),
        )
        // Confirm MainActivity resumed -> now subsequent BOOT_COMPLETED is deduplicated!
        val confirmMethod = BootRaiseGate::class.java.getDeclaredMethod("confirmBootScreenResumed", java.lang.Integer::class.java)
        confirmMethod.invoke(gate, 1)
        assertTrue(
            "Confirmed MainActivity resume must deduplicate subsequent BOOT_COMPLETED",
            gate.isDuplicateBootRaise(1),
        )
    }

    // --- CR1-10: Disconnect listener cleaned up via job.invokeOnCompletion when scope cancelled before body runs ---

    @Test
    fun `cr1_10 disconnect listener does not leak when serviceScope is cancelled before coroutine body runs`() {
        val listenersField = KswModule::class.java.getDeclaredField("disconnectListeners").apply { isAccessible = true }
        val listeners = listenersField.get(null) as CopyOnWriteArrayList<*>
        val beforeCount = listeners.size

        // Paused dispatcher: enqueues task without running it so body's finally block NEVER executes!
        val pausedQueue = ArrayList<Runnable>()
        val pausedDispatcher = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                pausedQueue += block
            }
        }
        val scope = CoroutineScope(SupervisorJob())
        val exec = mock<ExecutiveLauncherController>()
        whenever(exec.isAttemptActive(any())).thenReturn(true)
        val comm = mock<CommManager>()
        whenever(comm.isBusy).thenReturn(false)
        val component = mock<AppComponent>()
        whenever(component.executiveLauncher).thenReturn(exec)
        whenever(component.commManager).thenReturn(comm)
        val mockApp = mock<App>()
        App::class.java.getDeclaredField("component\$delegate")
            .apply { isAccessible = true }.set(mockApp, lazyOf(component))
        val service = mock<AapService>(defaultAnswer = CALLS_REAL_METHODS)
        doReturn(mockApp).whenever(service).applicationContext
        doReturn(null).whenever(service).carPlayWirelessManagerIfMade
        AapService::class.java.getDeclaredField("serviceScope").apply { isAccessible = true }.set(service, scope)
        AapService::class.java.getDeclaredField("isDestroying").apply { isAccessible = true }.set(service, false)

        val token = KswCallRetirementToken(attemptId = 1001L)
        service.scheduleSingleRedialOnModuleDisconnect(
            targetAddress = driverAa.bluetoothAddress!!,
            iphone = false,
            attemptId = 1001L,
            callToken = token,
            minPageTimeoutMs = 2_000L,
            watchTimeoutMs = 5_000L,
            settleDelayMs = 10L,
            dispatcher = pausedDispatcher,
        )
        assertEquals("Listener must be registered while watcher is pending", beforeCount + 1, listeners.size)
        // Cancel scope BEFORE pausedDispatcher runs the coroutine body, then drain queued cancellation
        // dispatch (body never runs its try/finally; ONLY job.invokeOnCompletion cleans up the listener!).
        scope.cancel()
        while (pausedQueue.isNotEmpty()) {
            pausedQueue.removeAt(0).run()
        }
        assertEquals("job.invokeOnCompletion must remove listener even when coroutine body never ran", beforeCount, listeners.size)
    }

    // --- CR1-11: Abandoned starts for call state report onStartRefused promptly ---

    @Test
    fun `cr1_11 startAndroidAutoForProfile reports onStartRefused when call state becomes active or unknown`() {
        val scope = CoroutineScope(Dispatchers.Unconfined + SupervisorJob())
        try {
            val exec = mock<ExecutiveLauncherController>()
            whenever(exec.isAttemptActive(401L)).thenReturn(true)
            whenever(exec.isUnitCallActive()).thenReturn(true)
            val comm = mock<CommManager>()
            whenever(comm.isBusy).thenReturn(false)
            val component = mock<AppComponent>()
            whenever(component.executiveLauncher).thenReturn(exec)
            whenever(component.commManager).thenReturn(comm)
            val mockApp = mock<App>()
            App::class.java.getDeclaredField("component\$delegate")
                .apply { isAccessible = true }.set(mockApp, lazyOf(component))

            val service = mock<AapService>(defaultAnswer = CALLS_REAL_METHODS)
            doReturn(mockApp).whenever(service).applicationContext
            doReturn(null).whenever(service).carPlayWirelessManagerIfMade
            AapService::class.java.getDeclaredField("serviceScope").apply { isAccessible = true }.set(service, scope)
            AapService::class.java.getDeclaredField("isDestroying").apply { isAccessible = true }.set(service, false)
            AapService::class.java.getDeclaredField("executiveAaCallLock").apply { isAccessible = true }.set(service, Any())

            val bridgeField = AapService::class.java.getDeclaredField("executiveTransportBridge").apply { isAccessible = true }
            val realService = org.robolectric.Robolectric.buildService(AapService::class.java).get()
            val bridgeClass = bridgeField.get(realService).javaClass
            val boundBridge = bridgeClass.getDeclaredConstructor(AapService::class.java)
                .apply { isAccessible = true }.newInstance(service) as ExecutiveLauncherController.TransportBridge

            boundBridge.startAndroidAutoForProfile(driverAa, attemptId = 401L)
            shadowOf(Looper.getMainLooper()).idle()

            verify(exec, times(1)).onStartRefusedForCallState(eq(401L), eq(true))
        } finally {
            scope.cancel()
        }
    }

    // --- CR1-12: Cancelling serviceScope immediately after stopSessionAsync still runs stopSession(USER_EXIT) ---

    @Test
    fun `cr1_12 cancelling serviceScope immediately after stopSessionAsync still records CarPlay USER_EXIT`() {
        val stopCount = AtomicInteger(0)
        val stopLatch = CountDownLatch(1)
        val wireless = mock<CarPlayWirelessManager>()
        whenever(wireless.stopSession(CarPlayNativeManager.USER_EXIT)).thenAnswer {
            stopCount.incrementAndGet()
            stopLatch.countDown()
        }

        // Paused serviceScope: if stopSessionAsync uses serviceScope, cancelling it right away drops stopSession!
        val pausedDispatcher = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                // Intentionally never runs before cancel()!
            }
        }
        val serviceScope = CoroutineScope(pausedDispatcher + SupervisorJob())
        val service = mock<AapService>()
        whenever(service.serviceScope).thenReturn(serviceScope)
        whenever(service.carPlayWirelessManagerIfMade).thenReturn(wireless)
        setAapServiceInstance(service)

        val activity = mock<CarPlayNativeActivity>(defaultAnswer = CALLS_REAL_METHODS)
        CarPlayNativeActivity::class.java.getDeclaredField("usingWireless")
            .apply { isAccessible = true }.set(activity, true)
        val stopMethod = CarPlayNativeActivity::class.java.getDeclaredMethod("stopSessionAsync", String::class.java)
            .apply { isAccessible = true }

        // Pre-cancel serviceScope (worst-case race where ACTION_STOP_SERVICE wins before stopSessionAsync runs)
        serviceScope.cancel()
        stopMethod.invoke(activity, CarPlayNativeManager.USER_EXIT)

        assertTrue(
            "CarPlay USER_EXIT stop must complete even when serviceScope is cancelled",
            stopLatch.await(2, TimeUnit.SECONDS),
        )
        assertEquals(1, stopCount.get())
    }
}
