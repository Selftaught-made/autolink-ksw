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
import com.andrerinas.openheadunit.connection.carplaynative.ksw.KswModule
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
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Deterministic regression tests for Claude Round 4 adversarial audit findings (CR4-01..CR4-03).
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [Build.VERSION_CODES.Q])
class ClaudeR4AuditRemediationTest {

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
        setModuleActiveAddresses(androidAddr = null, iphoneAddr = null)
        app.getSharedPreferences("carplay_ksw", Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences("executive_launcher_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @After
    fun tearDown() {
        KswBluetoothLine.writer = savedWriter
        KswBluetoothLine.startingCheck = savedStartingCheck
        KswStatus.resetCallStatusForTest()
        setModuleActiveAddresses(androidAddr = null, iphoneAddr = null)
    }

    /** Sets KswModule.activeAndroidAddress / activeIphoneAddress via KswModule.current snapshot. */
    private fun setModuleActiveAddresses(androidAddr: String?, iphoneAddr: String?) {
        val currentField = KswModule::class.java.getDeclaredField("current").apply { isAccessible = true }
        if (androidAddr == null && iphoneAddr == null) {
            currentField.set(null, null)
            return
        }
        val moduleMock = mock<KswModule>()
        val snapClass = Class.forName("com.andrerinas.openheadunit.connection.carplaynative.ksw.KswModule\$RouterSnapshot")
        val ctor = snapClass.getDeclaredConstructor(
            Boolean::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType,
            String::class.java,
            String::class.java,
            Boolean::class.javaPrimitiveType,
            String::class.java,
            Long::class.javaPrimitiveType,
        ).apply { isAccessible = true }
        val snap = ctor.newInstance(
            iphoneAddr != null,
            androidAddr != null,
            iphoneAddr,
            androidAddr,
            false,
            null,
            0L,
        )
        KswModule::class.java.getDeclaredField("snapshot").apply { isAccessible = true }.set(moduleMock, snap)
        currentField.set(null, moduleMock)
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

    private fun makeRealBridgeHarness(
        controller: ExecutiveLauncherController,
        callBack: KswCallBack,
        scope: CoroutineScope,
        onSelectAaTarget: (() -> Unit)? = null,
        onCarPlayConnect: ((DriverProfile, (Int) -> Unit) -> Boolean)? = null,
    ): Pair<AapService, ExecutiveLauncherController.TransportBridge> {
        val comm = mock<CommManager>()
        whenever(comm.isBusy).thenReturn(false)
        whenever(comm.isConnected).thenReturn(false)
        val cpMgr = mock<CarPlayWirelessManager>()
        whenever(cpMgr.isLive).thenReturn(false)
        val hs = mock<NativeAaHandshakeManager>()
        whenever(hs.isStarted()).thenReturn(true)
        whenever(hs.isActive()).thenReturn(true)
        if (onSelectAaTarget != null) {
            whenever(hs.selectTargetPhoneForExecutive(anyOrNull(), any(), anyOrNull())).thenAnswer {
                onSelectAaTarget()
                Unit
            }
        }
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
        AapService::class.java.getDeclaredField("kswCallBack").apply { isAccessible = true }.set(service, callBack)
        AapService::class.java.getDeclaredField("isDestroying").apply { isAccessible = true }.set(service, false)
        AapService::class.java.getDeclaredField("executiveAaCallLock").apply { isAccessible = true }.set(service, Any())
        AapService::class.java.getDeclaredField("executiveCarPlayStartLock").apply { isAccessible = true }.set(service, Any())
        AapService::class.java.getDeclaredField("wifiLauncherManager").apply { isAccessible = true }.set(service, wlm)
        AapService::class.java.getDeclaredField("carPlayWirelessWantedCheck").apply { isAccessible = true }.set(service, { true })
        AapService::class.java.getDeclaredField("executiveCarPlayConnectOverride").apply { isAccessible = true }
            .set(service, onCarPlayConnect ?: { _: DriverProfile, onGen: (Int) -> Unit -> onGen(1); true })

        val bridgeField = AapService::class.java.getDeclaredField("executiveTransportBridge").apply { isAccessible = true }
        val realService = Robolectric.buildService(AapService::class.java).get()
        val bridgeClass = bridgeField.get(realService).javaClass
        val boundBridge = bridgeClass.getDeclaredConstructor(AapService::class.java)
            .apply { isAccessible = true }.newInstance(service) as ExecutiveLauncherController.TransportBridge
        return service to boundBridge
    }

    // --- CR4-01: Late queued report must never overwrite 30s post-dial window with 90s cap ---

    @Test
    fun `cr4_01 real bridge answering dial before callAddress returns still ends attempt at 30s for AA and CarPlay`() {
        val settings = Settings(app)
        settings.executiveLauncherEnabled = true
        val scope = CoroutineScope(Dispatchers.Unconfined + SupervisorJob())
        try {
            for (driver in listOf(driverAa, driverCp)) {
                // Case A: callAddress answers done(true) synchronously BEFORE returning true!
                run {
                    val store = ExecutiveProfileStore(
                        prefs = app.getSharedPreferences("cr4_01_sync_${driver.protocol}", Context.MODE_PRIVATE)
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
                    val now = AtomicLong(200_000L)
                    val controller = ExecutiveLauncherController(
                        context = app, settings = settings, store = store,
                        clockMs = { now.get() }, bootCountProvider = { 500 + driver.protocol.ordinal }, activeCallProvider = { false },
                    )
                    val answered = CountDownLatch(1)
                    val afterEnqueue = CountDownLatch(1)
                    val mockCb = mock<KswCallBack>()
                    whenever(mockCb.callAddressWithResult(any(), any(), anyOrNull(), any(), anyOrNull(), any(), anyOrNull(), any())).thenAnswer { inv ->
                        @Suppress("UNCHECKED_CAST")
                        val done = inv.getArgument<(Boolean) -> Unit>(7)
                        // Force the exact race order: dial completes and invokes done(true) BEFORE callAddressWithResult returns!
                        done(true)
                        answered.countDown()
                        KswCallBack.CallAddressResult.QUEUED
                    }
                    val (service, boundBridge) = makeRealBridgeHarness(controller, mockCb, scope)
                    if (driver.protocol == ProjectionProtocol.CARPLAY) {
                        AapService::class.java.getDeclaredField("onAfterExecutiveCarPlayCallbackEnqueueForTest")
                            .apply { isAccessible = true }
                            .set(service, { afterEnqueue.countDown() })
                    }
                    controller.attachBridge(boundBridge)
                    controller.onServiceReady()
                    assertTrue("callAddress must have been invoked (${driver.protocol})", answered.await(2, TimeUnit.SECONDS))
                    if (driver.protocol == ProjectionProtocol.CARPLAY) {
                        assertTrue("CarPlay enqueue block must finish", afterEnqueue.await(2, TimeUnit.SECONDS))
                    }
                    shadowOf(Looper.getMainLooper()).idle()
                    assertNotNull("Attempt must still be live immediately after dial", controller.snapshot.value.activeAttempt)

                    // Advance 60.5s (< 120s cap, CR7-03): MUST expire at 60s! Without CR4-01, a late queued report overwrites it to 120s.
                    now.set(260_500L)
                    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(60_500L))
                    assertNull(
                        "Attempt must end 60s after dial even when done(true) fires before callAddressWithResult returns (${driver.protocol})",
                        controller.snapshot.value.activeAttempt,
                    )
                }

                // Case B: callAddress returns false -> must start 30s window, not stay at 90s cap!
                run {
                    val store = ExecutiveProfileStore(
                        prefs = app.getSharedPreferences("cr4_01_false_${driver.protocol}", Context.MODE_PRIVATE)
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
                    val now = AtomicLong(200_000L)
                    val controller = ExecutiveLauncherController(
                        context = app, settings = settings, store = store,
                        clockMs = { now.get() }, bootCountProvider = { 510 + driver.protocol.ordinal }, activeCallProvider = { false },
                    )
                    val callSeen = CountDownLatch(1)
                    val afterEnqueue = CountDownLatch(1)
                    val mockCb = mock<KswCallBack>()
                    whenever(mockCb.callAddressWithResult(any(), any(), anyOrNull(), any(), anyOrNull(), any(), anyOrNull(), any())).thenAnswer {
                        callSeen.countDown()
                        KswCallBack.CallAddressResult.REFUSED
                    }
                    val (service, boundBridge) = makeRealBridgeHarness(controller, mockCb, scope)
                    if (driver.protocol == ProjectionProtocol.CARPLAY) {
                        AapService::class.java.getDeclaredField("onAfterExecutiveCarPlayCallbackEnqueueForTest")
                            .apply { isAccessible = true }
                            .set(service, { afterEnqueue.countDown() })
                    }
                    controller.attachBridge(boundBridge)
                    controller.onServiceReady()
                    assertTrue(callSeen.await(2, TimeUnit.SECONDS))
                    if (driver.protocol == ProjectionProtocol.CARPLAY) {
                        assertTrue(afterEnqueue.await(2, TimeUnit.SECONDS))
                    }
                    shadowOf(Looper.getMainLooper()).idle()

                    now.set(260_500L)
                    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(60_500L))
                    assertNull(
                        "callAddressWithResult returning REFUSED must arm 60s window instead of 120s cap (${driver.protocol})",
                        controller.snapshot.value.activeAttempt,
                    )
                }
            }
        } finally {
            scope.cancel()
        }
    }

    // --- CR4-02: Call becoming unknown/active right before queueing still queues automatic dial (zero bytes while blocked) ---

    @Test
    fun `cr4_02 real bridge queues automatic dial even if call turns unknown or active after last refusal check, with zero bytes while blocked`() {
        AndroidSettings.System.putInt(app.contentResolver, KswCallCover.CALLING, 0)
        AndroidSettings.System.putInt(app.contentResolver, KswCallRelease.ON_PHONE, 0)
        KswBluetoothLine.startingCheck = { false }
        val settings = Settings(app)
        settings.executiveLauncherEnabled = true
        val scope = CoroutineScope(Dispatchers.Unconfined + SupervisorJob())
        try {
            var bootIdx = 600
            for (driver in listOf(driverAa, driverCp)) {
                for (blockedState in listOf<Boolean?>(null, true)) {
                    val store = ExecutiveProfileStore(
                        prefs = app.getSharedPreferences("cr4_02_${driver.protocol}_$blockedState", Context.MODE_PRIVATE)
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
                    val callState = AtomicReference<Boolean?>(false)
                    KswStatus.setCallStatusOverrideForTest(KswStatus.VendorCallState.CLEAR)
                    val dials = CopyOnWriteArrayList<String>()
                    KswBluetoothLine.writer = { _, bytes ->
                        dials += String(bytes).trim()
                        true
                    }
                    val cb = KswCallBack(app, makeHost())
                    cb.socketMadeAtProviderForTest = { 7_800L } // quietUntil = 42.8s
                    cb.wallClockMsForTest = { now.get() }
                    cb.lookForTest(now.get())

                    val controller = ExecutiveLauncherController(
                        context = app, settings = settings, store = store,
                        clockMs = { now.get() }, bootCountProvider = { ++bootIdx }, activeCallProvider = { callState.get() },
                    )
                    val cpDone = CountDownLatch(1)
                    val flipToBlocked = {
                        callState.set(blockedState)
                        KswStatus.setCallStatusOverrideForTest(
                            if (blockedState == true) KswStatus.VendorCallState.ACTIVE else KswStatus.VendorCallState.UNKNOWN_OR_STALE
                        )
                    }
                    val (service, boundBridge) = makeRealBridgeHarness(
                        controller = controller,
                        callBack = cb,
                        scope = scope,
                        onSelectAaTarget = if (driver.protocol == ProjectionProtocol.ANDROID_AUTO) flipToBlocked else null,
                        onCarPlayConnect = if (driver.protocol == ProjectionProtocol.CARPLAY) {
                            { _, onGen ->
                                onGen(1)
                                flipToBlocked()
                                true
                            }
                        } else null,
                    )
                    if (driver.protocol == ProjectionProtocol.CARPLAY) {
                        AapService::class.java.getDeclaredField("onAfterExecutiveCarPlayCallbackEnqueueForTest")
                            .apply { isAccessible = true }
                            .set(service, { cpDone.countDown() })
                    }
                    controller.attachBridge(boundBridge)
                    controller.onServiceReady()
                    if (driver.protocol == ProjectionProtocol.CARPLAY) {
                        assertTrue("CarPlay enqueue must run despite call=$blockedState", cpDone.await(2, TimeUnit.SECONDS))
                    }
                    shadowOf(Looper.getMainLooper()).idle()

                    // Advance past quietUntil while call is STILL blocked -> ZERO UART bytes!
                    now.set(44_000L)
                    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(19_000L))
                    cb.lookForTest(44_000L)
                    assertEquals("Zero bytes while call=$blockedState (${driver.protocol})", 0, dials.size)

                    // Call clears at 45s -> queued automatic dial fires ONCE!
                    callState.set(false)
                    KswStatus.setCallStatusOverrideForTest(KswStatus.VendorCallState.CLEAR)
                    now.set(45_000L)
                    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1_000L))
                    cb.lookForTest(45_000L)
                    assertEquals(
                        "Automatic dial must fire once call clears after blocked=$blockedState (${driver.protocol})",
                        1,
                        dials.size,
                    )
                    cb.stop()
                }
            }

            // Manual attempt keeps the pre-queueing call check (does NOT enqueue if call turns active right before queueing)
            run {
                val store = ExecutiveProfileStore(
                    prefs = app.getSharedPreferences("cr4_02_manual_check", Context.MODE_PRIVATE)
                        .also { it.edit().clear().commit() },
                )
                store.save(ExecutiveConfig(mode = ConnectionMode.MANUAL, profiles = listOf(driverAa)))
                val now = AtomicLong(50_000L)
                val callState = AtomicReference<Boolean?>(false)
                KswStatus.setCallStatusOverrideForTest(KswStatus.VendorCallState.CLEAR)
                val dials = CopyOnWriteArrayList<String>()
                KswBluetoothLine.writer = { _, bytes ->
                    dials += String(bytes).trim()
                    true
                }
                val cb = KswCallBack(app, makeHost())
                val controller = ExecutiveLauncherController(
                    context = app, settings = settings, store = store,
                    clockMs = { now.get() }, bootCountProvider = { ++bootIdx }, activeCallProvider = { callState.get() },
                )
                val (_, boundBridge) = makeRealBridgeHarness(
                    controller = controller,
                    callBack = cb,
                    scope = scope,
                    onSelectAaTarget = {
                        callState.set(true)
                        KswStatus.setCallStatusOverrideForTest(KswStatus.VendorCallState.ACTIVE)
                    },
                )
                controller.attachBridge(boundBridge)
                controller.onUserTapProfile(driverAa.id)
                shadowOf(Looper.getMainLooper()).idle()
                // Clear call later -> manual dial was NOT queued so still 0 writes!
                callState.set(false)
                KswStatus.setCallStatusOverrideForTest(KswStatus.VendorCallState.CLEAR)
                cb.lookForTest(55_000L)
                assertEquals("Manual attempt must keep pre-queueing call check", 0, dials.size)
                cb.stop()
            }
        } finally {
            scope.cancel()
        }
    }

    // --- CR4-03: Automatic requests wait on active module link instead of skipping/dropping ---

    @Test
    fun `cr4_03 automatic attempts wait on active module link across restart scenarios, stuck link, live session, and manual tap`() {
        AndroidSettings.System.putInt(app.contentResolver, KswCallCover.CALLING, 0)
        AndroidSettings.System.putInt(app.contentResolver, KswCallRelease.ON_PHONE, 0)
        KswStatus.setCallStatusOverrideForTest(KswStatus.VendorCallState.CLEAR)
        KswBluetoothLine.startingCheck = { false }
        val settings = Settings(app)
        settings.executiveLauncherEnabled = true
        var bootIdx = 700

        data class LinkScenario(
            val name: String,
            val linkedRanges: List<LongRange>,
            val expectFirstDialBeforeRestart: Boolean,
            val expectDialAfterRestart: Boolean,
        )

        val scenarios = listOf(
            LinkScenario("linked_22_to_46_1", listOf(22_000L..46_100L), expectFirstDialBeforeRestart = false, expectDialAfterRestart = true),
            LinkScenario("linked_40_to_46_1", listOf(40_000L..46_100L), expectFirstDialBeforeRestart = false, expectDialAfterRestart = true),
            LinkScenario("linked_45_to_51_after_43_dial", listOf(45_000L..51_000L), expectFirstDialBeforeRestart = true, expectDialAfterRestart = true),
            LinkScenario("never_linked_control", emptyList(), expectFirstDialBeforeRestart = true, expectDialAfterRestart = true),
        )

        for (scenario in scenarios) {
            for (mode in listOf(ConnectionMode.LAST_CONNECTED, ConnectionMode.PREFERRED_WITH_FALLBACK)) {
                val target = if (mode == ConnectionMode.LAST_CONNECTED) driverAa else driverCp
                val expectedCmd = if (target.id == driverAa.id) "AT#CC02AA00000001" else "AT#CC02BB00000002"
                val isTargetIphone = target.protocol == ProjectionProtocol.CARPLAY

                val store = ExecutiveProfileStore(
                    prefs = app.getSharedPreferences("cr4_03_${scenario.name}_${mode.name}", Context.MODE_PRIVATE)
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

                val now = AtomicLong(25_400L)
                val socketMtime = AtomicLong(7_800L) // quietUntil = 42.8s
                val dials = CopyOnWriteArrayList<Pair<Long, String>>()
                KswBluetoothLine.writer = { _, bytes ->
                    dials += now.get() to String(bytes).trim()
                    true
                }

                // Set initial module link state at attempt start (25.4s)!
                fun syncModuleLink(tMs: Long) {
                    val linked = scenario.linkedRanges.any { tMs in it }
                    if (linked) {
                        setModuleActiveAddresses(
                            androidAddr = if (!isTargetIphone) target.bluetoothAddress else null,
                            iphoneAddr = if (isTargetIphone) target.bluetoothAddress else null,
                        )
                    } else {
                        setModuleActiveAddresses(null, null)
                    }
                }
                syncModuleLink(now.get())

                val cb = KswCallBack(app, makeHost())
                cb.socketMadeAtProviderForTest = { socketMtime.get() }
                cb.wallClockMsForTest = { now.get() }
                cb.lookForTest(now.get())

                val ctrl = ExecutiveLauncherController(
                    context = app, settings = settings, store = store,
                    clockMs = { now.get() }, bootCountProvider = { ++bootIdx }, activeCallProvider = { false },
                )
                val tokens = HashMap<Long, KswCallRetirementToken>()
                ctrl.attachBridge(object : ExecutiveLauncherController.TransportBridge {
                    override fun startAndroidAutoForProfile(profile: DriverProfile, attemptId: Long) {
                        val tok = KswCallRetirementToken(attemptId)
                        tokens[attemptId] = tok
                        ctrl.onAutomaticAttemptDialQueued(attemptId)
                        val q = cb.callAddress(
                            rawAddress = profile.bluetoothAddress!!,
                            iphone = false,
                            retirement = tok,
                            automatic = true,
                            onRestartRetryQueued = { ctrl.onAutomaticAttemptDialQueued(attemptId) },
                            done = { _ -> ctrl.onAutomaticAttemptDialSent(attemptId) },
                        )
                        if (!q) ctrl.onAutomaticAttemptDialSent(attemptId)
                    }
                    override fun startCarPlayForProfile(profile: DriverProfile, attemptId: Long) {
                        val tok = KswCallRetirementToken(attemptId)
                        tokens[attemptId] = tok
                        ctrl.onAutomaticAttemptDialQueued(attemptId)
                        val q = cb.callAddress(
                            rawAddress = profile.bluetoothAddress!!,
                            iphone = true,
                            retirement = tok,
                            automatic = true,
                            onRestartRetryQueued = { ctrl.onAutomaticAttemptDialQueued(attemptId) },
                            done = { _ -> ctrl.onAutomaticAttemptDialSent(attemptId) },
                        )
                        if (!q) ctrl.onAutomaticAttemptDialSent(attemptId)
                    }
                    override fun disconnectAndroidAuto(operationId: Long, reason: DisconnectReason) {}
                    override fun disconnectCarPlay(operationId: Long, reason: DisconnectReason) {}
                    override fun cancelPendingBringUp(operationId: Long, protocol: ProjectionProtocol) {
                        tokens.values.forEach { cb.retireCall(it) }
                        ctrl.onTeardownCompleted(operationId)
                    }
                    override fun releasePendingReservation(operationId: Long, transportToken: String, protocol: ProjectionProtocol) {
                        ctrl.onTeardownCompleted(operationId)
                    }
                })
                ctrl.onServiceReady()
                shadowOf(Looper.getMainLooper()).idle()
                val firstAttemptId = ctrl.snapshot.value.activeAttempt!!.attemptId

                var restarted = false
                var attemptEndMs: Long? = null
                while (now.get() < 155_000L) {
                    now.addAndGet(1_000L)
                    if (!restarted && now.get() >= 46_100L) {
                        socketMtime.set(46_100L)
                        restarted = true
                    }
                    syncModuleLink(now.get())
                    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1_000L))
                    cb.lookForTest(now.get())
                    if (attemptEndMs == null && ctrl.snapshot.value.activeAttempt?.attemptId != firstAttemptId) {
                        attemptEndMs = now.get()
                        break
                    }
                }

                val targetDials = dials.filter { it.second == expectedCmd }
                val expectedTotal = (if (scenario.expectFirstDialBeforeRestart) 1 else 0) +
                    (if (scenario.expectDialAfterRestart) 1 else 0)
                assertEquals(
                    "${scenario.name}/$mode expected $expectedTotal dials for ${target.driverName}, got $dials",
                    expectedTotal,
                    targetDials.size,
                )
                assertEquals("${scenario.name}/$mode must dial target phone first", expectedCmd, dials.first().second)
                assertTrue(
                    "${scenario.name}/$mode must dial after quiet window (~82s+), last=${targetDials.last().first}",
                    targetDials.last().first >= 81_000L,
                )
                assertNotNull(attemptEndMs)
                assertTrue(
                    "${scenario.name}/$mode must give >= 20s after post-restart dial",
                    attemptEndMs!! - targetDials.last().first >= 20_000L,
                )
                cb.stop()
                setModuleActiveAddresses(null, null)
            }
        }

        // Link stays up forever without projecting -> 0 dials before 40s of waiting, then EXACTLY 1 stuck-link dial!
        run {
            setModuleActiveAddresses(androidAddr = driverAa.bluetoothAddress, iphoneAddr = null)
            val dials = CopyOnWriteArrayList<Long>()
            KswBluetoothLine.writer = { _, _ ->
                dials += 1L
                true
            }
            val cb = KswCallBack(app, makeHost())
            cb.socketMadeAtProviderForTest = { 7_800L }
            cb.wallClockMsForTest = { 25_400L }
            cb.lookForTest(25_400L)
            val tok = KswCallRetirementToken(801L)
            assertTrue(
                "Automatic callAddress must queue even when target phone is already active on module",
                cb.callAddress(driverAa.bluetoothAddress!!, iphone = false, retirement = tok, automatic = true),
            )
            // First wait check after quietUntil (42.8s): t = 43_000L records linkedSinceMs = 43_000L
            for (t in 43_000L..82_000L step 1_000L) {
                cb.lookForTest(t)
                assertEquals("Must not dial before 40s stuck-link wait (t=$t)", 0, dials.size)
            }
            cb.lookForTest(83_000L) // 40s elapsed -> 1 stuck-link dial!
            assertEquals("Stuck module link must get exactly 1 dial at 40s", 1, dials.size)
            cb.lookForTest(125_000L)
            assertEquals("Must not send a second dial after stuck-link dial completed", 1, dials.size)
            cb.stop()
            setModuleActiveAddresses(null, null)
        }

        // Session goes live while waiting on module link -> ZERO dials!
        run {
            setModuleActiveAddresses(androidAddr = driverAa.bluetoothAddress, iphoneAddr = null)
            val busy = AtomicBoolean(false)
            val dials = CopyOnWriteArrayList<String>()
            KswBluetoothLine.writer = { _, bytes ->
                dials += String(bytes)
                true
            }
            val cb = KswCallBack(app, makeHost(busy = busy))
            cb.socketMadeAtProviderForTest = { 1_000L }
            cb.wallClockMsForTest = { 100_000L }
            cb.lookForTest(50_000L)
            val tok = KswCallRetirementToken(802L)
            assertTrue(cb.callAddress(driverAa.bluetoothAddress!!, iphone = false, retirement = tok, automatic = true))
            cb.lookForTest(50_000L) // waiting on module link
            busy.set(true) // session goes live!
            cb.lookForTest(51_000L)
            setModuleActiveAddresses(null, null)
            cb.lookForTest(95_000L)
            assertEquals("Session going live while waiting must drop automatic dial with 0 writes", 0, dials.size)
            cb.stop()
        }

        // Manual tap on an already-active Android phone -> skipped immediately (returns false, 0 writes).
        // Manual tap on a believed-connected iPhone -> waits for fresh AT#IR announcement (CR7-02); when confirmed present, 0 writes!
        run {
            setModuleActiveAddresses(androidAddr = driverAa.bluetoothAddress, iphoneAddr = null)
            val dials = CopyOnWriteArrayList<String>()
            KswBluetoothLine.writer = { _, bytes ->
                dials += String(bytes)
                true
            }
            val cb = KswCallBack(app, makeHost())
            val tokAa = KswCallRetirementToken(803L)
            assertFalse(
                "Manual tap on already-active module Android phone must be skipped immediately",
                cb.callAddress(driverAa.bluetoothAddress!!, iphone = false, retirement = tokAa, automatic = false),
            )
            cb.lookForTest(60_000L)
            assertEquals(0, dials.size)

            setModuleActiveAddresses(androidAddr = null, iphoneAddr = driverCp.bluetoothAddress)
            val tokCp = KswCallRetirementToken(804L)
            assertTrue(
                "CR7-02: manual tap on believed-connected iPhone queues 1s AT#IR presence check",
                cb.callAddress(driverCp.bluetoothAddress!!, iphone = true, retirement = tokCp, automatic = false),
            )
            // Fresh AT#IR announcement confirms iPhone is really there -> 0 writes!
            KswModule.recordIphoneAnnouncement(driverCp.bluetoothAddress!!)
            cb.lookForTest(60_100L)
            assertEquals("Confirmed-present iPhone must receive 0 AT#CC writes", 0, dials.size)
            cb.stop()
            setModuleActiveAddresses(null, null)
        }
    }
}
