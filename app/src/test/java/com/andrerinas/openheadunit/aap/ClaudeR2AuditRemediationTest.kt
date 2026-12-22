package com.andrerinas.openheadunit.aap

import android.app.Application
import android.content.Context
import android.os.Build
import android.os.Looper
import android.provider.Settings as AndroidSettings
import com.andrerinas.openheadunit.App
import com.andrerinas.openheadunit.AppComponent
import com.andrerinas.openheadunit.connection.CommManager
import com.andrerinas.openheadunit.connection.carplaynative.ksw.CallBackPolicy
import com.andrerinas.openheadunit.connection.carplaynative.ksw.KswBluetoothLine
import com.andrerinas.openheadunit.connection.carplaynative.ksw.KswCallBack
import com.andrerinas.openheadunit.connection.carplaynative.ksw.KswCallCover
import com.andrerinas.openheadunit.connection.carplaynative.ksw.KswCallRelease
import com.andrerinas.openheadunit.connection.carplaynative.ksw.KswCallRetirementToken
import com.andrerinas.openheadunit.connection.carplaynative.ksw.KswModule
import com.andrerinas.openheadunit.connection.carplaynative.ksw.KswSession
import com.andrerinas.openheadunit.connection.carplaynative.ksw.KswSettingsCallCache
import com.andrerinas.openheadunit.connection.carplaynative.ksw.KswStatus
import com.andrerinas.openheadunit.connection.carplaynative.ksw.VoiceProbe
import com.andrerinas.openheadunit.connection.carplaynative.wireless.CarPlayWirelessManager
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
import com.andrerinas.openheadunit.utils.Settings
import kotlinx.coroutines.CoroutineDispatcher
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
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.CoroutineContext

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [Build.VERSION_CODES.Q])
class ClaudeR2AuditRemediationTest {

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

    private fun makeCallBackHost(
        busyCounter: AtomicInteger = AtomicInteger(0),
        arriving: AtomicBoolean = AtomicBoolean(false),
        busy: AtomicBoolean = AtomicBoolean(false),
    ): KswCallBack.Host = object : KswCallBack.Host {
        override fun busy(): Boolean {
            busyCounter.incrementAndGet()
            return busy.get()
        }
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

    private fun makeBoundBridgeAndService(
        controller: ExecutiveLauncherController,
        commBusy: AtomicBoolean = AtomicBoolean(false),
        carPlayLive: AtomicBoolean = AtomicBoolean(false),
        carPlayWanted: AtomicBoolean = AtomicBoolean(true),
        scope: CoroutineScope,
    ): Pair<AapService, ExecutiveLauncherController.TransportBridge> {
        val comm = mock<CommManager>()
        whenever(comm.isBusy).thenAnswer { commBusy.get() }
        val cpMgr = mock<CarPlayWirelessManager>()
        whenever(cpMgr.isLive).thenAnswer { carPlayLive.get() }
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
        AapService::class.java.getDeclaredField("isDestroying").apply { isAccessible = true }.set(service, false)
        AapService::class.java.getDeclaredField("executiveAaCallLock").apply { isAccessible = true }.set(service, Any())
        AapService::class.java.getDeclaredField("executiveCarPlayStartLock").apply { isAccessible = true }.set(service, Any())
        AapService::class.java.getDeclaredField("carPlayWirelessWantedCheck").apply { isAccessible = true }
            .set(service, { carPlayWanted.get() })

        val bridgeField = AapService::class.java.getDeclaredField("executiveTransportBridge").apply { isAccessible = true }
        val realService = Robolectric.buildService(AapService::class.java).get()
        val bridgeClass = bridgeField.get(realService).javaClass
        val boundBridge = bridgeClass.getDeclaredConstructor(AapService::class.java)
            .apply { isAccessible = true }.newInstance(service) as ExecutiveLauncherController.TransportBridge
        return service to boundBridge
    }

    private fun awaitControllerCondition(timeoutMs: Long = 2_000L, predicate: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            if (predicate()) return
            Thread.sleep(5)
        }
        shadowOf(Looper.getMainLooper()).idle()
    }

    // --- CR2-01: Deferred dial on real started KswCallBack thread must NOT spin CPU ---

    @Test
    fun `cr2_01 real started KswCallBack thread sleeps when automatic or startup-deferred dial waits and wakes promptly on new tap`() {
        AndroidSettings.System.putInt(app.contentResolver, KswCallCover.CALLING, 0)
        AndroidSettings.System.putInt(app.contentResolver, KswCallRelease.ON_PHONE, 0)
        KswStatus.setCallStatusOverrideForTest(KswStatus.VendorCallState.CLEAR)

        // Part 1: Deferred automatic dial waiting for START_MS (Robolectric starts near elapsedRealtime = 0 < 40s)
        val autoPasses = AtomicInteger(0)
        val written = CopyOnWriteArrayList<String>()
        val writeLatch = CountDownLatch(1)
        val btStarting = AtomicBoolean(false)
        KswBluetoothLine.startingCheck = { btStarting.get() }
        KswBluetoothLine.writer = { _, bytes ->
            written += String(bytes)
            writeLatch.countDown()
            true
        }
        val cb1 = KswCallBack(app, makeCallBackHost(busyCounter = autoPasses))
        cb1.socketMadeAtProviderForTest = { 1_000L }
        cb1.wallClockMsForTest = { 100_000L }
        cb1.start()
        try {
            val tok1 = KswCallRetirementToken(1L)
            assertTrue(cb1.callAddress(driverAa.bluetoothAddress!!, iphone = false, retirement = tok1, automatic = true))
            // Wait ~350ms on the real started thread: spinning runs >100,000 passes; sleeping runs <= 2.
            Thread.sleep(350)
            val passesDuringWait = autoPasses.get()
            assertTrue(
                "Deferred automatic dial must sleep between ticks (observed $passesDuringWait passes in 350ms)",
                passesDuringWait <= 4,
            )
            assertEquals("Must not write before START_MS", 0, written.size)

            // Part 3: A new manual tap while automatic dial is deferred must wake promptly (not wait 1000ms TICK_MS)
            val tapStartNs = System.nanoTime()
            val tok2 = KswCallRetirementToken(2L)
            assertTrue(cb1.callAddress(driverCp.bluetoothAddress!!, iphone = true, retirement = tok2, automatic = false))
            assertTrue("New manual tap must wake thread promptly", writeLatch.await(400, TimeUnit.MILLISECONDS))
            val wakeMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - tapStartNs)
            assertTrue("New tap should execute promptly (<400ms, took ${wakeMs}ms)", wakeMs < 400L)
            assertEquals(listOf("AT#CC02BB00000002\r\n"), written.toList())
        } finally {
            cb1.stop()
        }

        // Part 2 & 4: Manual dial deferred during BT startup sleeps <= 4 passes, then writes ONCE when startup ends
        val manualPasses = AtomicInteger(0)
        val written2 = CopyOnWriteArrayList<String>()
        val writeLatch2 = CountDownLatch(1)
        btStarting.set(true)
        KswBluetoothLine.writer = { _, bytes ->
            written2 += String(bytes)
            writeLatch2.countDown()
            true
        }
        val cb2 = KswCallBack(app, makeCallBackHost(busyCounter = manualPasses))
        cb2.socketMadeAtProviderForTest = { 1_000L }
        cb2.wallClockMsForTest = { 100_000L }
        cb2.start()
        try {
            val tok3 = KswCallRetirementToken(3L)
            assertTrue(cb2.callAddress(driverAa.bluetoothAddress!!, iphone = false, retirement = tok3, automatic = false))
            Thread.sleep(350)
            val passesDuringStart = manualPasses.get()
            assertTrue(
                "Startup-deferred manual dial must sleep between ticks (observed $passesDuringStart passes in 350ms)",
                passesDuringStart <= 4,
            )
            assertEquals(0, written2.size)

            // Guard ends -> exactly 1 write on next tick
            btStarting.set(false)
            assertTrue("Must send dial once BT startup ends", writeLatch2.await(2_500, TimeUnit.MILLISECONDS))
            Thread.sleep(150)
            assertEquals(listOf("AT#CC02AA00000001\r\n"), written2.toList())
        } finally {
            cb2.stop()
        }
    }

    // --- CR2-02: Automatic dial respects HFP link, arriving, unavailable, beforeWrite re-check, STUCK_MS ---

    @Test
    fun `cr2_02 automatic dial defers when HFP linked, arriving, unavailable, or mid-race link and recovers after STUCK_MS while manual stays unchanged`() {
        AndroidSettings.System.putInt(app.contentResolver, KswCallCover.CALLING, 0)
        KswStatus.setCallStatusOverrideForTest(KswStatus.VendorCallState.CLEAR)
        KswBluetoothLine.startingCheck = { false }
        val written = CopyOnWriteArrayList<String>()
        KswBluetoothLine.writer = { _, bytes ->
            written += String(bytes)
            true
        }
        val arriving = AtomicBoolean(false)
        val cb = KswCallBack(app, makeCallBackHost(arriving = arriving))
        cb.socketMadeAtProviderForTest = { 1_000L }
        cb.wallClockMsForTest = { 100_000L }

        // 1. Linked (HFP CONNECTED) -> 0 writes while < STUCK_MS, then 1 write at >= STUCK_MS with no progress
        AndroidSettings.System.putInt(app.contentResolver, KswCallRelease.ON_PHONE, 1)
        val tLinked = KswCallRetirementToken(10L)
        assertTrue(cb.callAddress(driverAa.bluetoothAddress!!, iphone = false, retirement = tLinked, automatic = true))
        cb.callForButton(45_000L)
        cb.callForButton(84_999L)
        assertEquals("Linked phone (< STUCK_MS) must not be hung up by automatic dial", 0, written.size)
        cb.callForButton(85_000L) // 40s stuck without progress -> STUCK_MS allows 1 recovery dial
        assertEquals("Stuck linked phone (>= STUCK_MS) must get 1 recovery dial", 1, written.size)
        written.clear()

        // 2. Arriving -> 0 writes even when HFP is DISCONNECTED (and resets STUCK_MS)
        AndroidSettings.System.putInt(app.contentResolver, KswCallRelease.ON_PHONE, 0)
        arriving.set(true)
        val tArriving = KswCallRetirementToken(11L)
        assertTrue(cb.callAddress(driverAa.bluetoothAddress!!, iphone = false, retirement = tArriving, automatic = true))
        cb.callForButton(120_000L)
        cb.callForButton(170_000L)
        assertEquals("Arriving phone must suppress automatic dial", 0, written.size)
        cb.retireCall(tArriving)
        arriving.set(false)

        // 3. Hands-free UNAVAILABLE -> 0 writes (never treated as disconnected or stuck)
        KswSettingsCallCache.rawIntReaderForTest = { _, key ->
            if (key == KswCallRelease.ON_PHONE) throw RuntimeException("provider unavailable") else 0
        }
        val tUnavail = KswCallRetirementToken(12L)
        assertTrue(cb.callAddress(driverAa.bluetoothAddress!!, iphone = false, retirement = tUnavail, automatic = true))
        cb.callForButton(200_000L)
        cb.callForButton(260_000L)
        assertEquals("Unavailable HFP status must defer automatic dial", 0, written.size)
        cb.retireCall(tUnavail)
        KswSettingsCallCache.rawIntReaderForTest = null

        // 4. Phone links between initial check and beforeWrite -> 0 writes
        val hfpCalls = AtomicInteger(0)
        KswSettingsCallCache.rawIntReaderForTest = { _, key ->
            when (key) {
                KswCallRelease.ON_PHONE -> if (hfpCalls.incrementAndGet() == 1) 0 else 1
                else -> 0
            }
        }
        val tRace = KswCallRetirementToken(13L)
        assertTrue(cb.callAddress(driverAa.bluetoothAddress!!, iphone = false, retirement = tRace, automatic = true))
        cb.callForButton(300_000L)
        assertEquals("Phone linking between pre-check and beforeWrite must veto automatic dial", 0, written.size)
        cb.retireCall(tRace)
        KswSettingsCallCache.rawIntReaderForTest = null

        // 5. Not linked and not arriving -> 1 write
        AndroidSettings.System.putInt(app.contentResolver, KswCallRelease.ON_PHONE, 0)
        val tClear = KswCallRetirementToken(14L)
        assertTrue(cb.callAddress(driverAa.bluetoothAddress!!, iphone = false, retirement = tClear, automatic = true))
        cb.callForButton(350_000L)
        assertEquals("Disconnected and not arriving must allow 1 automatic dial", listOf("AT#CC02AA00000001\r\n"), written.toList())
        written.clear()

        // 6. Manual tap while linked -> unchanged (dials immediately)
        AndroidSettings.System.putInt(app.contentResolver, KswCallRelease.ON_PHONE, 1)
        val tManual = KswCallRetirementToken(15L)
        assertTrue(cb.callAddress(driverCp.bluetoothAddress!!, iphone = true, retirement = tManual, automatic = false))
        cb.callForButton(355_000L)
        assertEquals("Manual tap must keep dialing even when another phone is linked", listOf("AT#CC02BB00000002\r\n"), written.toList())
    }

    // --- CR2-03: Call-state start refusal depends on trigger (AUTO / RECOVERY / MANUAL) for AA & CarPlay ---

    @Test
    fun `cr2_03 call-state refusal retries AUTO on poll, defers RECOVERY 3x then holds, ends MANUAL promptly for AA and CarPlay`() {
        val settings = Settings(app)
        settings.executiveLauncherEnabled = true
        val scope = CoroutineScope(Dispatchers.Unconfined + SupervisorJob())
        try {
            // Test both Android Auto and CarPlay profiles
            for (driver in listOf(driverAa, driverCp)) {
                val store = ExecutiveProfileStore(app)
                store.save(
                    ExecutiveConfig(
                        mode = ConnectionMode.LAST_CONNECTED,
                        lastConnectedProfileId = driver.id,
                        lastConnectedAnchorAddress = driver.bluetoothAddress,
                        profiles = listOf(driver),
                    )
                )
                val now = AtomicLong(10_000L)
                val callState = AtomicReference<Boolean?>(false)
                val controller = ExecutiveLauncherController(
                    context = app,
                    settings = settings,
                    store = store,
                    clockMs = { now.get() },
                    bootCountProvider = { 50 },
                    activeCallProvider = { callState.get() },
                )
                val (service, realBridge) = makeBoundBridgeAndService(controller, scope = scope)

                // A. AUTO_LAST: refused once for unknown (null), then clear -> retries on 2s poll!
                val autoStarts = AtomicInteger(0)
                val spyBridge = object : ExecutiveLauncherController.TransportBridge {
                    override fun startAndroidAutoForProfile(profile: DriverProfile, attemptId: Long) {
                        autoStarts.incrementAndGet()
                        if (autoStarts.get() == 1) {
                            callState.set(null) // unknown arrives right before AapService runs!
                            realBridge.startAndroidAutoForProfile(profile, attemptId)
                        }
                    }
                    override fun startCarPlayForProfile(profile: DriverProfile, attemptId: Long) {
                        autoStarts.incrementAndGet()
                        if (autoStarts.get() == 1) {
                            callState.set(null)
                            realBridge.startCarPlayForProfile(profile, attemptId)
                            awaitControllerCondition { controller.snapshot.value.activeAttempt == null }
                        }
                    }
                    override fun disconnectAndroidAuto(operationId: Long, reason: DisconnectReason) {}
                    override fun disconnectCarPlay(operationId: Long, reason: DisconnectReason) {}
                    override fun cancelPendingBringUp(operationId: Long, protocol: ProjectionProtocol) {}
                    override fun releasePendingReservation(operationId: Long, transportToken: String, protocol: ProjectionProtocol) {}
                }
                controller.attachBridge(spyBridge)
                controller.onServiceReady()
                shadowOf(Looper.getMainLooper()).idle()

                assertEquals("Initial AUTO_LAST start must have fired (${driver.protocol})", 1, autoStarts.get())
                assertNull("Refused AUTO_LAST attempt must be cleared (${driver.protocol})", controller.snapshot.value.activeAttempt)
                assertFalse("AUTO_LAST refusal must not arm manualHold (${driver.protocol})", controller.snapshot.value.manualHold)
                assertTrue(
                    "AUTO_LAST refusal for unknown call must keep needsAutoEvaluation=true (${driver.protocol})",
                    controller.policy.needsAutoEvaluation(),
                )

                // While call remains unknown -> poll does NOT start or crash loop
                now.addAndGet(ExecutiveLauncherController.BLUETOOTH_READY_POLL_MS)
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ExecutiveLauncherController.BLUETOOTH_READY_POLL_MS))
                assertEquals("Must not start while call remains unknown (${driver.protocol})", 1, autoStarts.get())

                // Call clears -> 2s poll retries AUTO_LAST exactly once!
                callState.set(false)
                now.addAndGet(ExecutiveLauncherController.BLUETOOTH_READY_POLL_MS)
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ExecutiveLauncherController.BLUETOOTH_READY_POLL_MS))
                assertEquals("AUTO_LAST must retry once call clears (${driver.protocol})", 2, autoStarts.get())
                assertNotNull("Retried attempt must be active (${driver.protocol})", controller.snapshot.value.activeAttempt)

                // B. SAME_PEER_RECOVERY: refused for unknown -> defers 3x5s then enters manualHold!
                val res = controller.tryReserveAdmission(
                    transportToken = "${driver.protocol.name}:tok1",
                    protocol = driver.protocol,
                    verifiedAddress = driver.bluetoothAddress,
                    wppDeviceId = driver.wppDeviceId,
                    carPlayPairingId = driver.carPlayPairingId,
                ).reservation!!
                val sessionTok = controller.commitReservation(
                    reservationId = res.reservationId,
                    verifiedAddress = driver.bluetoothAddress,
                    wppDeviceId = driver.wppDeviceId,
                    carPlayPairingId = driver.carPlayPairingId,
                )!!
                val recBridge = object : ExecutiveLauncherController.TransportBridge {
                    override fun startAndroidAutoForProfile(profile: DriverProfile, attemptId: Long) {
                        callState.set(null)
                        realBridge.startAndroidAutoForProfile(profile, attemptId)
                    }
                    override fun startCarPlayForProfile(profile: DriverProfile, attemptId: Long) {
                        callState.set(null)
                        realBridge.startCarPlayForProfile(profile, attemptId)
                        awaitControllerCondition {
                            controller.snapshot.value.activeAttempt == null &&
                                (controller.policy.pendingRecoveryGeneration() != null || controller.snapshot.value.manualHold)
                        }
                    }
                    override fun disconnectAndroidAuto(operationId: Long, reason: DisconnectReason) {}
                    override fun disconnectCarPlay(operationId: Long, reason: DisconnectReason) {}
                    override fun cancelPendingBringUp(operationId: Long, protocol: ProjectionProtocol) {}
                    override fun releasePendingReservation(operationId: Long, transportToken: String, protocol: ProjectionProtocol) {}
                }
                controller.attachBridge(recBridge)
                now.addAndGet(5_000L)
                controller.onSessionEnded(sessionTok, DisconnectReason.TRANSIENT_TRANSPORT_LOSS)
                // Let initial 2s recovery fire -> recBridge triggers unknown refusal -> deferral 1/3
                now.addAndGet(2_000L)
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(2_000L))
                assertFalse("1st recovery call-refusal must defer, not immediately hold (${driver.protocol})", controller.snapshot.value.manualHold)
                assertNotNull("Pending recovery must remain armed (${driver.protocol})", controller.policy.pendingRecoveryGeneration())

                // Deferrals 2/3, 3/3, then hold
                now.addAndGet(ExecutiveLauncherPolicy.ACTIVE_CALL_DEFER_MS)
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ExecutiveLauncherPolicy.ACTIVE_CALL_DEFER_MS))
                assertFalse("2nd deferral must still wait (${driver.protocol})", controller.snapshot.value.manualHold)

                now.addAndGet(ExecutiveLauncherPolicy.ACTIVE_CALL_DEFER_MS)
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ExecutiveLauncherPolicy.ACTIVE_CALL_DEFER_MS))
                assertFalse("3rd deferral must still wait (${driver.protocol})", controller.snapshot.value.manualHold)

                now.addAndGet(ExecutiveLauncherPolicy.ACTIVE_CALL_DEFER_MS)
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ExecutiveLauncherPolicy.ACTIVE_CALL_DEFER_MS))
                assertTrue("4th unknown check must enter manualHold (${driver.protocol})", controller.snapshot.value.manualHold)

                // C. MANUAL tap refused for active call AND unknown call -> ends promptly with message!
                for (blockedState in listOf<Boolean?>(true, null)) {
                    callState.set(false)
                    val manualBridge = object : ExecutiveLauncherController.TransportBridge {
                        override fun startAndroidAutoForProfile(profile: DriverProfile, attemptId: Long) {
                            callState.set(blockedState)
                            realBridge.startAndroidAutoForProfile(profile, attemptId)
                        }
                        override fun startCarPlayForProfile(profile: DriverProfile, attemptId: Long) {
                            callState.set(blockedState)
                            realBridge.startCarPlayForProfile(profile, attemptId)
                            awaitControllerCondition { controller.snapshot.value.activeAttempt == null }
                        }
                        override fun disconnectAndroidAuto(operationId: Long, reason: DisconnectReason) {}
                        override fun disconnectCarPlay(operationId: Long, reason: DisconnectReason) {}
                        override fun cancelPendingBringUp(operationId: Long, protocol: ProjectionProtocol) {}
                        override fun releasePendingReservation(operationId: Long, transportToken: String, protocol: ProjectionProtocol) {}
                    }
                    controller.attachBridge(manualBridge)
                    controller.onUserTapProfile(driver.id)
                    shadowOf(Looper.getMainLooper()).idle()
                    assertNull("MANUAL refusal ($blockedState) must end attempt promptly (${driver.protocol})", controller.snapshot.value.activeAttempt)
                    assertTrue(
                        "MANUAL refusal ($blockedState) must surface call message (${driver.protocol})",
                        controller.snapshot.value.footerMessage.contains("call", ignoreCase = true),
                    )
                }

                // D. Retired/inactive attempt stays silent (does not cancel a newer active attempt!)
                callState.set(true)
                realBridge.startAndroidAutoForProfile(driverAa, attemptId = 999_999L)
                realBridge.startCarPlayForProfile(driverCp, attemptId = 999_998L)
                val startField = AapService::class.java.getDeclaredField("executiveCarPlayStart").apply { isAccessible = true }
                val retiredRecord = startField.get(service)
                if (retiredRecord != null) {
                    val job = retiredRecord.javaClass.getDeclaredField("job").apply { isAccessible = true }
                        .get(retiredRecord) as? kotlinx.coroutines.Job
                    if (job != null) kotlinx.coroutines.runBlocking { job.join() }
                }
                shadowOf(Looper.getMainLooper()).idle()
                assertNull(controller.snapshot.value.activeAttempt)

                // E. "End the current projection first" refusal keeps cancelUnstartedAttempt behavior
                callState.set(false)
                val busyFlag = AtomicBoolean(true)
                val (_, busyRealBridge) = makeBoundBridgeAndService(controller, commBusy = busyFlag, scope = scope)
                controller.attachBridge(object : ExecutiveLauncherController.TransportBridge {
                    override fun startAndroidAutoForProfile(profile: DriverProfile, attemptId: Long) {
                        busyRealBridge.startAndroidAutoForProfile(profile, attemptId)
                    }
                    override fun startCarPlayForProfile(profile: DriverProfile, attemptId: Long) {
                        busyRealBridge.startCarPlayForProfile(profile, attemptId)
                        awaitControllerCondition { controller.snapshot.value.activeAttempt == null }
                    }
                    override fun disconnectAndroidAuto(operationId: Long, reason: DisconnectReason) {}
                    override fun disconnectCarPlay(operationId: Long, reason: DisconnectReason) {}
                    override fun cancelPendingBringUp(operationId: Long, protocol: ProjectionProtocol) {}
                    override fun releasePendingReservation(operationId: Long, transportToken: String, protocol: ProjectionProtocol) {}
                })
                controller.onUserTapProfile(driver.id)
                shadowOf(Looper.getMainLooper()).idle()
                assertNull("Busy refusal must end attempt promptly (${driver.protocol})", controller.snapshot.value.activeAttempt)
                assertEquals("End the current projection first", controller.snapshot.value.footerMessage)
            }

            // F. AUTO_PREFERRED & AUTO_FALLBACK in PREFERRED_WITH_FALLBACK: brief unknown keeps retry on poll
            val fbStore = ExecutiveProfileStore(app)
            fbStore.save(
                ExecutiveConfig(
                    mode = ConnectionMode.PREFERRED_WITH_FALLBACK,
                    preferredProfileId = driverCp.id,
                    profiles = listOf(driverAa, driverCp),
                )
            )
            val fbNow = AtomicLong(20_000L)
            val fbCall = AtomicReference<Boolean?>(false)
            val fbCtrl = ExecutiveLauncherController(
                context = app,
                settings = settings,
                store = fbStore,
                clockMs = { fbNow.get() },
                bootCountProvider = { 51 },
                activeCallProvider = { fbCall.get() },
            )
            val (_, fbRealBridge) = makeBoundBridgeAndService(fbCtrl, scope = scope)
            val startedProfiles = CopyOnWriteArrayList<String>()
            val refusedOnce = AtomicBoolean(false)
            fbCtrl.attachBridge(object : ExecutiveLauncherController.TransportBridge {
                override fun startAndroidAutoForProfile(profile: DriverProfile, attemptId: Long) {
                    startedProfiles += profile.id
                    if (refusedOnce.compareAndSet(false, true)) {
                        fbCall.set(null)
                        fbRealBridge.startAndroidAutoForProfile(profile, attemptId)
                    }
                }
                override fun startCarPlayForProfile(profile: DriverProfile, attemptId: Long) {
                    startedProfiles += profile.id
                }
                override fun disconnectAndroidAuto(operationId: Long, reason: DisconnectReason) {}
                override fun disconnectCarPlay(operationId: Long, reason: DisconnectReason) {}
                override fun cancelPendingBringUp(operationId: Long, protocol: ProjectionProtocol) {
                    fbCtrl.onTeardownCompleted(operationId)
                }
                override fun releasePendingReservation(operationId: Long, transportToken: String, protocol: ProjectionProtocol) {
                    fbCtrl.onTeardownCompleted(operationId)
                }
            })
            fbCtrl.onServiceReady()
            shadowOf(Looper.getMainLooper()).idle()
            // Fail preferred -> transitions to AUTO_FALLBACK (driverAa), which hits brief unknown refusal once!
            val prefId = fbCtrl.snapshot.value.activeAttempt!!.attemptId
            fbCtrl.onAttemptFailed(prefId, "Timed out")
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue("AUTO_FALLBACK refusal for unknown must keep needsAutoEvaluation=true", fbCtrl.policy.needsAutoEvaluation())
            // Call clears -> 2s poll retries AUTO_FALLBACK (driverAa), NOT preferred again!
            fbCall.set(false)
            fbNow.addAndGet(ExecutiveLauncherController.BLUETOOTH_READY_POLL_MS)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ExecutiveLauncherController.BLUETOOTH_READY_POLL_MS))
            assertEquals(AttemptTrigger.AUTO_FALLBACK, fbCtrl.snapshot.value.activeAttempt?.trigger)
            assertEquals(driverAa.id, fbCtrl.snapshot.value.activeAttempt?.profileId)
        } finally {
            scope.cancel()
        }
    }

    // --- CR2-04: Atomic CALL_ON latch release cannot erase a new CALL_ON injected at the final check ---

    @Test
    fun `cr2_04 new CALL_ON injected at final check cannot be erased by latch release`() {
        val now = AtomicLong(1_000L)
        KswStatus.setCallStatusPollerHooksForTest(clock = { now.get() })
        KswSettingsCallCache.clockMs = { now.get() }
        KswSettingsCallCache.rawIntReaderForTest = { _, _ -> 0 }

        KswSettingsCallCache.noteCallOn() // latched at t = 1_000L

        // Advance past settle and post a post-latch vendor CLEAR
        now.set(5_000L)
        KswStatus.setCallStatusOverrideForTest(KswStatus.VendorCallState.CLEAR)

        // Inject a brand-new CALL_ON inside the final clockMs() check right before release!
        val clockCalls = AtomicInteger(0)
        val injected = AtomicBoolean(false)
        KswSettingsCallCache.clockMs = {
            val c = clockCalls.incrementAndGet()
            val t = now.get()
            // Call 1: initial settle check; Call 2: readKeyBounded start timestamp;
            // Call 3: final hasFreshVendorClearAfter(..., nowMs = clockMs()) right before release -> inject new CALL_ON!
            if (c == 3 && injected.compareAndSet(false, true)) {
                now.set(5_010L)
                KswSettingsCallCache.noteCallOn()
            }
            t
        }

        val r1 = KswSettingsCallCache.readCalling(app.contentResolver)
        assertTrue("Test must have actually injected noteCallOn during final check", injected.get())
        assertEquals("Read that raced a new CALL_ON must return ACTIVE", KswSettingsCallCache.CallingRead.ACTIVE, r1)

        // Subsequent read MUST ALSO be ACTIVE (the new latch was NOT wiped!)
        KswSettingsCallCache.clockMs = { now.get() }
        val r2 = KswSettingsCallCache.readCalling(app.contentResolver)
        assertEquals("Next read must still observe the new CALL_ON latch as ACTIVE", KswSettingsCallCache.CallingRead.ACTIVE, r2)
    }

    // --- CR2-05: Cold-boot automatic attempt window from dial + 1 post-restart retry + fixed cap + cancel ---

    @Test
    fun `cr2_05 cold-boot preferred and fallback each get at least 20s after dial, 1 post-restart retry, fixed cap, and clean cancel`() {
        AndroidSettings.System.putInt(app.contentResolver, KswCallCover.CALLING, 0)
        AndroidSettings.System.putInt(app.contentResolver, KswCallRelease.ON_PHONE, 0)
        KswStatus.setCallStatusOverrideForTest(KswStatus.VendorCallState.CLEAR)
        KswBluetoothLine.startingCheck = { false }

        val settings = Settings(app)
        settings.executiveLauncherEnabled = true
        val store = ExecutiveProfileStore(app)
        store.save(
            ExecutiveConfig(
                mode = ConnectionMode.PREFERRED_WITH_FALLBACK,
                preferredProfileId = driverCp.id,
                profiles = listOf(driverAa, driverCp),
            )
        )

        val now = AtomicLong(25_400L)
        val controller = ExecutiveLauncherController(
            context = app,
            settings = settings,
            store = store,
            clockMs = { now.get() },
            bootCountProvider = { 99 },
            activeCallProvider = { false },
        )

        val dials = CopyOnWriteArrayList<Pair<Long, String>>()
        KswBluetoothLine.writer = { _, bytes ->
            dials += now.get() to String(bytes).trim()
            true
        }
        val socketMtime = AtomicLong(7_900L) // BT restarted at 7.9s -> quietUntil = 42.9s!
        val cb = KswCallBack(app, makeCallBackHost())
        cb.socketMadeAtProviderForTest = { socketMtime.get() }
        cb.wallClockMsForTest = { now.get() }
        // First look at 25.4s captures warm-boot quiet window (7.9s + 35s = 42.9s)
        cb.lookForTest(25_400L)

        val activeTokens = HashMap<Long, KswCallRetirementToken>()
        val bridge = object : ExecutiveLauncherController.TransportBridge {
            override fun startAndroidAutoForProfile(profile: DriverProfile, attemptId: Long) {
                val tok = KswCallRetirementToken(attemptId)
                activeTokens[attemptId] = tok
                val queued = cb.callAddress(
                    rawAddress = profile.bluetoothAddress!!,
                    iphone = false,
                    retirement = tok,
                    automatic = true,
                    onRestartRetryQueued = { controller.onAutomaticAttemptDialQueued(attemptId) },
                    done = { sent -> if (sent) controller.onAutomaticAttemptDialSent(attemptId) },
                )
                if (queued) controller.onAutomaticAttemptDialQueued(attemptId)
            }
            override fun startCarPlayForProfile(profile: DriverProfile, attemptId: Long) {
                val tok = KswCallRetirementToken(attemptId)
                activeTokens[attemptId] = tok
                val queued = cb.callAddress(
                    rawAddress = profile.bluetoothAddress!!,
                    iphone = true,
                    retirement = tok,
                    automatic = true,
                    onRestartRetryQueued = { controller.onAutomaticAttemptDialQueued(attemptId) },
                    done = { sent -> if (sent) controller.onAutomaticAttemptDialSent(attemptId) },
                )
                if (queued) controller.onAutomaticAttemptDialQueued(attemptId)
            }
            override fun disconnectAndroidAuto(operationId: Long, reason: DisconnectReason) {}
            override fun disconnectCarPlay(operationId: Long, reason: DisconnectReason) {}
            override fun cancelPendingBringUp(operationId: Long, protocol: ProjectionProtocol) {
                activeTokens.values.forEach { cb.retireCall(it) }
                controller.onTeardownCompleted(operationId)
            }
            override fun releasePendingReservation(operationId: Long, transportToken: String, protocol: ProjectionProtocol) {
                controller.onTeardownCompleted(operationId)
            }
        }
        controller.attachBridge(bridge)
        controller.onServiceReady()
        shadowOf(Looper.getMainLooper()).idle()

        // Preferred (Driver B CP) started at 25.4s; dial waits until 42.9s
        val prefAttempt = controller.snapshot.value.activeAttempt
        assertNotNull(prefAttempt)
        assertEquals(driverCp.id, prefAttempt!!.profileId)

        // Advance to 42.9s -> Preferred dials!
        now.set(42_900L)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(17_500L))
        cb.lookForTest(42_900L)
        assertEquals("Preferred must dial at 42.9s", 1, dials.size)
        assertEquals("AT#CC02BB00000002", dials[0].second)

        // At 46.1s, vendor restarts Bluetooth (3.2s after dial)!
        now.set(46_100L)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(3_200L))
        socketMtime.set(46_100L)
        cb.lookForTest(46_100L) // sets quietUntil = 81.1s and queues 1 post-restart retry

        // Must NOT expire before post-restart retry fires at 81.1s!
        now.set(81_100L)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(35_000L))
        assertEquals("Preferred must still be alive for its post-restart retry at 81.1s", driverCp.id, controller.snapshot.value.activeAttempt?.profileId)
        cb.lookForTest(81_100L)
        assertEquals("Restart after dial must produce exactly one more dial for Preferred", 2, dials.size)
        assertEquals("AT#CC02BB00000002", dials[1].second)

        // A 2nd BT restart after the 1 post-restart dial must NOT trigger a 3rd dial for Preferred!
        now.set(85_000L)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(3_900L))
        socketMtime.set(85_000L)
        cb.lookForTest(85_000L)

        // Preferred must get at least 20s after its 81.1s dial (still alive at 101.0s)!
        now.set(101_000L)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16_000L))
        assertEquals("Preferred must still have window 19.9s after post-restart dial", driverCp.id, controller.snapshot.value.activeAttempt?.profileId)
        assertEquals("Second BT restart must NOT trigger a third Preferred dial", 2, dials.size)

        // Once Preferred hits the cap / post-dial timeout, Fallback (Driver A AA) starts and gets >= 20s after its dial!
        // Note: 2nd restart at 85s set quietUntil = 120s, so Fallback starts at 111.1s, waits until 120s, then dials!
        now.set(116_000L)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(15_000L))
        val fbAttempt = controller.snapshot.value.activeAttempt
        assertNotNull("Fallback must start after Preferred expires", fbAttempt)
        assertEquals(driverAa.id, fbAttempt!!.profileId)

        // Passive arrival stays accepted while waiting for dial
        assertTrue(controller.allowsEarlyArrival(ProjectionProtocol.ANDROID_AUTO, driverAa.bluetoothAddress))

        // At 120.1s quiet window ends -> Fallback dials Driver A!
        now.set(120_100L)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(4_100L))
        cb.lookForTest(120_100L)
        assertEquals("Fallback must dial Driver A", 3, dials.size)
        assertEquals("AT#CC02AA00000001", dials[2].second)

        // Fallback still alive 20s after its dial!
        now.set(140_100L)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(20_000L))
        assertEquals("Fallback must still be alive 20s after dial", driverAa.id, controller.snapshot.value.activeAttempt?.profileId)

        // Overall cap reached -> Fallback fails normally!
        now.set(210_000L)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(70_000L))
        assertNull("Attempt must fail normally once cap/window expires", controller.snapshot.value.activeAttempt)

        // User cancel while waiting -> no dial!
        val cancelStore = ExecutiveProfileStore(app)
        cancelStore.save(
            ExecutiveConfig(
                mode = ConnectionMode.LAST_CONNECTED,
                lastConnectedProfileId = driverAa.id,
                lastConnectedAnchorAddress = driverAa.bluetoothAddress,
                profiles = listOf(driverAa),
            )
        )
        val now2 = AtomicLong(10_000L)
        val cbCancel = KswCallBack(app, makeCallBackHost())
        cbCancel.socketMadeAtProviderForTest = { 1_000L }
        cbCancel.wallClockMsForTest = { 100_000L }
        val dialsBeforeCancel = dials.size
        val ctrl2 = ExecutiveLauncherController(
            context = app, settings = settings, store = cancelStore,
            clockMs = { now2.get() }, bootCountProvider = { 100 }, activeCallProvider = { false },
        )
        var cancelToken: KswCallRetirementToken? = null
        ctrl2.attachBridge(object : ExecutiveLauncherController.TransportBridge {
            override fun startAndroidAutoForProfile(profile: DriverProfile, attemptId: Long) {
                cancelToken = KswCallRetirementToken(attemptId)
                cbCancel.callAddress(profile.bluetoothAddress!!, iphone = false, retirement = cancelToken, automatic = true)
            }
            override fun startCarPlayForProfile(profile: DriverProfile, attemptId: Long) {}
            override fun disconnectAndroidAuto(operationId: Long, reason: DisconnectReason) {}
            override fun disconnectCarPlay(operationId: Long, reason: DisconnectReason) {}
            override fun cancelPendingBringUp(operationId: Long, protocol: ProjectionProtocol) {
                cancelToken?.let { cbCancel.retireCall(it) }
                ctrl2.onTeardownCompleted(operationId)
            }
            override fun releasePendingReservation(operationId: Long, transportToken: String, protocol: ProjectionProtocol) {}
        })
        ctrl2.onServiceReady()
        shadowOf(Looper.getMainLooper()).idle()
        ctrl2.onUserCancel()
        now2.set(60_000L)
        cbCancel.lookForTest(60_000L)
        assertEquals("User cancel while waiting must send zero dials", dialsBeforeCancel, dials.size)
    }

    // --- CR2-06: Live Audio Sink toggle re-check on AapService.settingsPreferenceListener ---

    @Test
    fun `cr2_06 live Audio Sink toggle re-runs fillBluetoothAddressIfUnset and clears unit MAC under Option 1`() {
        val unitMac = "02:CC:00:00:00:10"
        val settings = Settings(app)
        settings.keepCallsOnPhone = true
        settings.enableAudioSink = true
        settings.bluetoothAddress = unitMac

        val scope = CoroutineScope(Dispatchers.Unconfined + SupervisorJob())
        try {
            val component = mock<AppComponent>()
            whenever(component.settings).thenReturn(settings)
            val mockApp = mock<App>()
            whenever(mockApp.applicationContext).thenReturn(mockApp)
            whenever(mockApp.getSystemService(Context.BLUETOOTH_SERVICE))
                .thenReturn(app.getSystemService(Context.BLUETOOTH_SERVICE))
            whenever(mockApp.getSharedPreferences(any(), any())).thenAnswer { inv ->
                app.getSharedPreferences(inv.getArgument(0), inv.getArgument(1))
            }
            whenever(mockApp.contentResolver).thenReturn(app.contentResolver)
            App::class.java.getDeclaredField("component\$delegate")
                .apply { isAccessible = true }.set(mockApp, lazyOf(component))

            val btMgr = app.getSystemService(Context.BLUETOOTH_SERVICE) as android.bluetooth.BluetoothManager
            shadowOf(btMgr.adapter).setAddress(unitMac)

            val service = mock<AapService>(defaultAnswer = CALLS_REAL_METHODS)
            doReturn(mockApp).whenever(service).applicationContext
            doReturn(btMgr).whenever(service).getSystemService(Context.BLUETOOTH_SERVICE)
            doReturn(app.contentResolver).whenever(service).contentResolver
            doReturn(null).whenever(service).carPlayWirelessManagerIfMade
            doReturn(null).whenever(service).carPlayNativeManagerIfMade
            org.mockito.kotlin.doAnswer { inv ->
                app.getSharedPreferences(inv.getArgument(0), inv.getArgument(1))
            }.whenever(service).getSharedPreferences(any(), any())
            AapService::class.java.getDeclaredField("settings\$delegate").apply { isAccessible = true }.set(service, lazyOf(settings))
            AapService::class.java.getDeclaredField("serviceScope").apply { isAccessible = true }.set(service, scope)
            val realService = Robolectric.buildService(AapService::class.java).get()
            val listenerField = AapService::class.java.getDeclaredField("settingsPreferenceListener").apply { isAccessible = true }
            val listenerClass = listenerField.get(realService).javaClass
            val listener = listenerClass.getDeclaredConstructor(AapService::class.java)
                .apply { isAccessible = true }.newInstance(service) as android.content.SharedPreferences.OnSharedPreferenceChangeListener
            val prefs = app.getSharedPreferences("settings", Context.MODE_PRIVATE)

            // Toggle Audio Sink OFF -> listener MUST trigger live re-check and clear unit's own MAC!
            settings.enableAudioSink = false
            listener.onSharedPreferenceChanged(prefs, "enable-audio-sink")
            val deadline = System.currentTimeMillis() + 2_000L
            while (settings.bluetoothAddress.isNotEmpty() && System.currentTimeMillis() < deadline) {
                Thread.sleep(10)
            }
            assertEquals(
                "Toggling enable-audio-sink OFF must live-clear unit's own MAC under Option 1",
                "",
                settings.bluetoothAddress,
            )

            // Manual non-phone OEM MAC MUST remain untouched when toggling Audio Sink OFF!
            val manualOem = "00:1A:7D:DA:71:13"
            settings.enableAudioSink = true
            settings.bluetoothAddress = manualOem
            settings.enableAudioSink = false
            listener.onSharedPreferenceChanged(prefs, "enable-audio-sink")
            Thread.sleep(50)
            assertEquals(
                "Toggling enable-audio-sink OFF must preserve a manual non-phone OEM MAC",
                manualOem,
                settings.bluetoothAddress,
            )
        } finally {
            scope.cancel()
        }
    }

    // --- CR2-07: VoiceProbe back-to-back probes of the same family must not race thread exit ---

    @Test
    fun `cr2_07 VoiceProbe back-to-back probes in the same codec family never spuriously return UNKNOWN`() {
        val family = "aac-eld-race-test"
        val testingField = VoiceProbe::class.java.getDeclaredField("testing").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val testingMap = testingField.get(VoiceProbe) as Map<String, Thread>
        for (i in 1..100) {
            val verdict = VoiceProbe.run("probe-$i", limitMs = 1_000L, family = family) { true }
            assertEquals(
                "Back-to-back probe #$i in same family must return WORKS, never UNKNOWN due to thread exit race",
                VoiceProbe.Verdict.WORKS,
                verdict,
            )
            val probeThread = testingMap[family]
            assertFalse(
                "Probe thread #$i must have exited before VoiceProbe.run returns (CR2-07)",
                probeThread?.isAlive == true,
            )
        }
        // Timed-out probe must still return UNKNOWN promptly without blocking beyond limitMs
        val block = CountDownLatch(1)
        val t0 = System.nanoTime()
        val timeoutVerdict = VoiceProbe.run("probe-timeout", limitMs = 60L, family = "timeout-family") {
            block.await(5, TimeUnit.SECONDS)
            true
        }
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)
        block.countDown()
        assertEquals(VoiceProbe.Verdict.UNKNOWN, timeoutVerdict)
        assertTrue("Timed-out probe must return promptly (took ${elapsedMs}ms)", elapsedMs < 500L)
    }
}
