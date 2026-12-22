// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.aap

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.os.Looper
import com.andrerinas.openheadunit.App
import com.andrerinas.openheadunit.AppComponent
import com.andrerinas.openheadunit.connection.CommManager
import com.andrerinas.openheadunit.connection.carplaynative.ksw.KswBluetoothLine
import com.andrerinas.openheadunit.connection.carplaynative.ksw.KswCallBack
import com.andrerinas.openheadunit.connection.carplaynative.ksw.KswCallCover
import com.andrerinas.openheadunit.connection.carplaynative.ksw.KswSession
import com.andrerinas.openheadunit.executive.ConnectionMode
import com.andrerinas.openheadunit.executive.DisconnectReason
import com.andrerinas.openheadunit.executive.DriverProfile
import com.andrerinas.openheadunit.executive.EnrollmentState
import com.andrerinas.openheadunit.executive.ExecutiveLauncherController
import com.andrerinas.openheadunit.executive.ExecutiveProfileStore
import com.andrerinas.openheadunit.executive.ProjectionProtocol
import com.andrerinas.openheadunit.utils.Settings
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.AdditionalAnswers
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Bridge-level integration tests against the real [AapService.executiveTransportBridge]:
 * - R4-05: Disabled / Android-only CarPlay (with KSW chip setting still ON) never constructs or
 *   starts CarPlayWirelessManager/KswModule/listeners, failing cleanly through policy retirement
 *   into AA fallback; re-checked immediately before manager generation admission.
 * - R4-07: Retiring an Executive CarPlay attempt retires its KswCallRetirementToken BEFORE
 *   cancelOther/join, so a late callback enqueue racing past the active check writes ZERO AT#CC
 *   bytes even when the real KswCallBack worker runs before join returns.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [29])
class AapServiceExecutiveBridgeTest {

    private lateinit var realApp: Application
    private lateinit var app: App
    private lateinit var settings: Settings
    private lateinit var store: ExecutiveProfileStore
    private lateinit var controller: ExecutiveLauncherController
    private lateinit var service: AapService
    private val backing = mutableMapOf<String, String>()

    private val driverCp = DriverProfile(
        id = "driver-cp",
        driverName = "Bob",
        deviceLabel = "iPhone 16",
        protocol = ProjectionProtocol.CARPLAY,
        bluetoothAddress = "02:AA:BB:CC:DD:EE",
        carPlayPairingId = "cp-bob-1",
        enrollmentState = EnrollmentState.ENROLLED,
        sortOrder = 0,
    )

    private val driverAa = DriverProfile(
        id = "driver-aa",
        driverName = "Alice",
        deviceLabel = "Pixel 9",
        protocol = ProjectionProtocol.ANDROID_AUTO,
        bluetoothAddress = "02:11:22:33:44:55",
        wppDeviceId = "wpp-alice-1",
        enrollmentState = EnrollmentState.ENROLLED,
        sortOrder = 1,
    )

    @Before
    fun setUp() {
        realApp = RuntimeEnvironment.getApplication()
        app = mock(defaultAnswer = AdditionalAnswers.delegatesTo<Any>(realApp))
        doReturn(app).whenever(app).applicationContext
        settings = Settings(realApp).apply {
            executiveLauncherEnabled = true
            carPlayKswChip = true
        }
        android.provider.Settings.System.putInt(realApp.contentResolver, KswCallCover.CALLING, 0)

        backing.clear()
        store = ExecutiveProfileStore(
            readRaw = { backing[it] },
            writeRawDurable = { k, v -> backing[k] = v; true },
        )
        store.upsertProfile(driverCp)
        store.upsertProfile(driverAa)
        store.updateConnectionSettings(ConnectionMode.PREFERRED_WITH_FALLBACK, driverCp.id)

        controller = ExecutiveLauncherController(
            context = app,
            settings = settings,
            store = store,
            clockMs = { 10_000L },
            wallClockMs = { 10_000L },
            bootCountProvider = { 1 },
            activeCallProvider = { false },
            bluetoothReadyProvider = { null to null },
        )
        val mockComm = mock<CommManager> {
            on { isBusy } doReturn false
            on { isConnected } doReturn false
        }
        val component = mock<AppComponent> {
            on { this.settings } doReturn settings
            on { this.executiveLauncher } doReturn controller
            on { this.commManager } doReturn mockComm
        }
        App::class.java.getDeclaredField("component\$delegate").apply {
            isAccessible = true
            set(app, lazyOf(component))
        }

        service = Robolectric.buildService(AapService::class.java).get()
        ContextWrapper::class.java.getDeclaredField("mBase").apply {
            isAccessible = true
            set(service, app)
        }
    }

    @After
    fun tearDown() {
        service.kswCallBack?.stop()
        service.kswCallBack = null
        service.onBeforeExecutiveCarPlayCallbackEnqueueForTest = null
        service.onAfterExecutiveCarPlayCallbackEnqueueForTest = null
        service.executiveCarPlayConnectOverride = null
        service.serviceScope.cancel()
        controller.beginServiceRetirement(service.executiveTransportBridge)
    }

    private fun awaitCondition(timeoutMs: Long = 3_000L, condition: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            if (condition()) return true
            Thread.sleep(10L)
        }
        shadowOf(Looper.getMainLooper()).idle()
        return condition()
    }

    @Test
    fun `R4-05 Android-only platform with KSW chip ON creates zero CarPlay manager and dispatches exact AA fallback`() {
        settings.projectionPlatform = Settings.ProjectionPlatform.ANDROID_AUTO
        settings.carPlayNativeEnabled = true
        settings.carPlayKswChip = true

        val aaFallbackDispatched = AtomicReference<Pair<String, Long>?>(null)
        val cpStartCalled = AtomicInteger(0)
        val realBridge = service.executiveTransportBridge
        val spyBridge = object : ExecutiveLauncherController.TransportBridge {
            override fun startAndroidAutoForProfile(profile: DriverProfile, attemptId: Long) {
                aaFallbackDispatched.set(profile.id to attemptId)
            }
            override fun startCarPlayForProfile(profile: DriverProfile, attemptId: Long) {
                cpStartCalled.incrementAndGet()
                realBridge.startCarPlayForProfile(profile, attemptId)
            }
            override fun disconnectAndroidAuto(operationId: Long, reason: DisconnectReason) =
                realBridge.disconnectAndroidAuto(operationId, reason)
            override fun disconnectCarPlay(operationId: Long, reason: DisconnectReason) =
                realBridge.disconnectCarPlay(operationId, reason)
            override fun cancelPendingBringUp(operationId: Long, protocol: ProjectionProtocol) =
                realBridge.cancelPendingBringUp(operationId, protocol)
            override fun cancelPendingBringUp(operationId: Long, protocol: ProjectionProtocol, targetAddress: String?) =
                realBridge.cancelPendingBringUp(operationId, protocol, targetAddress)
            override fun releasePendingReservation(operationId: Long, transportToken: String, protocol: ProjectionProtocol) =
                realBridge.releasePendingReservation(operationId, transportToken, protocol)
        }

        controller.attachBridge(spyBridge)
        controller.onServiceReady()

        assertTrue(
            "disabled CarPlay must fail through retirement into AA fallback promptly",
            awaitCondition { aaFallbackDispatched.get() != null },
        )
        assertEquals(1, cpStartCalled.get())
        assertEquals(driverAa.id, aaFallbackDispatched.get()?.first)
        assertEquals(
            "fallback attempt must have AUTO_FALLBACK trigger",
            com.andrerinas.openheadunit.executive.AttemptTrigger.AUTO_FALLBACK,
            controller.policy.currentAttempt()?.trigger,
        )
        assertNull("CarPlayWirelessManager must NEVER be constructed when Android-only", service.carPlayWirelessManagerIfMade)
    }

    @Test
    fun `R4-05 Native CarPlay OFF with BOTH platforms and KSW chip ON creates zero CarPlay manager and dispatches AA fallback`() {
        settings.projectionPlatform = Settings.ProjectionPlatform.BOTH
        settings.carPlayNativeEnabled = false
        settings.carPlayKswChip = true

        val aaFallbackDispatched = AtomicReference<Pair<String, Long>?>(null)
        val realBridge = service.executiveTransportBridge
        val spyBridge = object : ExecutiveLauncherController.TransportBridge {
            override fun startAndroidAutoForProfile(profile: DriverProfile, attemptId: Long) {
                aaFallbackDispatched.set(profile.id to attemptId)
            }
            override fun startCarPlayForProfile(profile: DriverProfile, attemptId: Long) =
                realBridge.startCarPlayForProfile(profile, attemptId)
            override fun disconnectAndroidAuto(operationId: Long, reason: DisconnectReason) =
                realBridge.disconnectAndroidAuto(operationId, reason)
            override fun disconnectCarPlay(operationId: Long, reason: DisconnectReason) =
                realBridge.disconnectCarPlay(operationId, reason)
            override fun cancelPendingBringUp(operationId: Long, protocol: ProjectionProtocol) =
                realBridge.cancelPendingBringUp(operationId, protocol)
            override fun cancelPendingBringUp(operationId: Long, protocol: ProjectionProtocol, targetAddress: String?) =
                realBridge.cancelPendingBringUp(operationId, protocol, targetAddress)
            override fun releasePendingReservation(operationId: Long, transportToken: String, protocol: ProjectionProtocol) =
                realBridge.releasePendingReservation(operationId, transportToken, protocol)
        }

        controller.attachBridge(spyBridge)
        controller.onServiceReady()

        assertTrue(
            "Native CarPlay OFF must fail through retirement into AA fallback promptly",
            awaitCondition { aaFallbackDispatched.get() != null },
        )
        assertEquals(driverAa.id, aaFallbackDispatched.get()?.first)
        assertNull("CarPlayWirelessManager must NEVER be constructed when Native CarPlay is OFF", service.carPlayWirelessManagerIfMade)
    }

    @Test
    fun `R4-05 disabling CarPlay immediately before manager generation admission blocks generation and dispatches AA fallback`() {
        // Flip carPlayWirelessWantedCheck from true (entry) to false right before manager generation admission!
        val checkCount = AtomicInteger(0)
        service.carPlayWirelessWantedCheck = { checkCount.incrementAndGet() == 1 }
        val generationAdmitted = AtomicBoolean(false)
        service.executiveCarPlayConnectOverride = { _, _ ->
            generationAdmitted.set(true)
            true
        }

        val aaFallbackDispatched = AtomicReference<String?>(null)
        val realBridge = service.executiveTransportBridge
        val spyBridge = object : ExecutiveLauncherController.TransportBridge {
            override fun startAndroidAutoForProfile(profile: DriverProfile, attemptId: Long) {
                aaFallbackDispatched.set(profile.id)
            }
            override fun startCarPlayForProfile(profile: DriverProfile, attemptId: Long) =
                realBridge.startCarPlayForProfile(profile, attemptId)
            override fun disconnectAndroidAuto(operationId: Long, reason: DisconnectReason) =
                realBridge.disconnectAndroidAuto(operationId, reason)
            override fun disconnectCarPlay(operationId: Long, reason: DisconnectReason) =
                realBridge.disconnectCarPlay(operationId, reason)
            override fun cancelPendingBringUp(operationId: Long, protocol: ProjectionProtocol) =
                realBridge.cancelPendingBringUp(operationId, protocol)
            override fun cancelPendingBringUp(operationId: Long, protocol: ProjectionProtocol, targetAddress: String?) =
                realBridge.cancelPendingBringUp(operationId, protocol, targetAddress)
            override fun releasePendingReservation(operationId: Long, transportToken: String, protocol: ProjectionProtocol) =
                realBridge.releasePendingReservation(operationId, transportToken, protocol)
        }

        controller.attachBridge(spyBridge)
        controller.onServiceReady()

        assertTrue(
            "CarPlay disabled right before generation admission must fall back to AA",
            awaitCondition { aaFallbackDispatched.get() != null },
        )
        assertEquals(driverAa.id, aaFallbackDispatched.get())
        assertTrue("re-check before manager admission must prevent generation admission", !generationAdmitted.get())
        assertNull(service.carPlayWirelessManagerIfMade)
    }

    @Test
    fun `R4-07 retiring Executive CarPlay attempt before late callback enqueue writes zero AT#CC bytes on real KswCallBack worker`() {
        val origWriter = KswBluetoothLine.writer
        val origClock = KswBluetoothLine.clockMs
        val origSleep = KswBluetoothLine.sleepMs
        val origStarting = KswBluetoothLine.startingCheck
        KswBluetoothLine.resetForTest()
        val writes = Collections.synchronizedList(ArrayList<String>())
        val fakeClock = AtomicLong(1_000L)
        KswBluetoothLine.startingCheck = { false }
        KswBluetoothLine.clockMs = { fakeClock.get() }
        KswBluetoothLine.sleepMs = { ms -> fakeClock.addAndGet(ms) }
        KswBluetoothLine.writer = { _, bytes ->
            writes += String(bytes)
            true
        }

        val realCalls = KswCallBack(realApp, object : KswCallBack.Host {
            override fun busy() = false
            override fun live(): KswSession? = null
            override fun stopped() = false
            override fun stoppedByUser() = false
            override fun arriving() = false
            override fun mayStartAndroidAuto() = false
            override fun onOtherPhone() = false
            override fun androidAutoUp() = true
            override fun onAndroidAutoDown() = false
        })
        try {
            service.kswCallBack = realCalls
            realCalls.start()

            val pausedAfterActiveCheck = CountDownLatch(1)
            val resumeEnqueue = CountDownLatch(1)
            service.carPlayWirelessWantedCheck = { true }
            service.executiveCarPlayConnectOverride = { _, onGen ->
                onGen(1)
                true
            }
            service.onBeforeExecutiveCarPlayCallbackEnqueueForTest = {
                pausedAfterActiveCheck.countDown()
                resumeEnqueue.await(5, TimeUnit.SECONDS)
            }
            val workerTickedBeforeJoin = CountDownLatch(1)
            service.onAfterExecutiveCarPlayCallbackEnqueueForTest = {
                // Drive the real KswCallBack dispatch path BEFORE startRecord.job finishes and join() returns!
                realCalls.callForButton(android.os.SystemClock.elapsedRealtime())
                workerTickedBeforeJoin.countDown()
            }

            controller.attachBridge(service.executiveTransportBridge)
            controller.onUserTapProfile(driverCp.id)
            assertTrue(
                "startCarPlayForProfile must reach pause point right after active check",
                pausedAfterActiveCheck.await(3, TimeUnit.SECONDS),
            )

            // Trigger cancellation/retirement WHILE startCarPlayForProfile is paused right before callAddress!
            // retireExecutiveCarPlayBringUp marks startRecord.callRetirement.retire() BEFORE cancelOther() and join()!
            controller.onUserCancel()
            assertTrue(
                "retireExecutiveCarPlayBringUp must retire call token BEFORE join returns",
                awaitCondition { service.isExecutiveCarPlayCallRetiredForTest() },
            )

            // Resume late enqueue and run the real KswCallBack worker BEFORE join() returns!
            resumeEnqueue.countDown()
            assertTrue(
                "real KswCallBack worker must run after late enqueue before join returns",
                workerTickedBeforeJoin.await(3, TimeUnit.SECONDS),
            )

            assertTrue(
                "teardown retirement must complete cleanly after join",
                awaitCondition { controller.policy.currentRetiring() == null },
            )
            assertTrue("manualHold must be active after cancel", controller.snapshot.value.manualHold)
            assertTrue(
                "ZERO AT#CC bytes may be written by a late enqueue after token retirement; got: $writes",
                writes.none { it.startsWith("AT#CC") },
            )
        } finally {
            realCalls.stop()
            service.kswCallBack = null
            KswBluetoothLine.writer = origWriter
            KswBluetoothLine.clockMs = origClock
            KswBluetoothLine.sleepMs = origSleep
            KswBluetoothLine.startingCheck = origStarting
            KswBluetoothLine.resetForTest()
        }
    }
}
