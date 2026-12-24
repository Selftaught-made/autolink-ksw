// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.aap

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.wifi.WifiManager
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Looper
import android.provider.Settings as AndroidSettings
import com.andrerinas.openheadunit.App
import com.andrerinas.openheadunit.AppComponent
import com.andrerinas.openheadunit.connection.CommManager
import com.andrerinas.openheadunit.connection.carplaybox.BoxAudioSink
import com.andrerinas.openheadunit.connection.carplaybox.BoxVideoSink
import com.andrerinas.openheadunit.connection.carplaynative.BoxGate
import com.andrerinas.openheadunit.connection.carplaynative.CarPlayIdentityFile
import com.andrerinas.openheadunit.connection.carplaynative.ksw.KswBluetoothLine
import com.andrerinas.openheadunit.connection.carplaynative.ksw.KswCallBack
import com.andrerinas.openheadunit.connection.carplaynative.ksw.KswCallCover
import com.andrerinas.openheadunit.connection.carplaynative.ksw.KswModule
import com.andrerinas.openheadunit.connection.carplaynative.ksw.KswSettingsCallCache
import com.andrerinas.openheadunit.connection.carplaynative.ksw.KswStatus
import com.andrerinas.openheadunit.connection.carplaynative.ksw.ZjControlPort
import com.andrerinas.openheadunit.connection.carplaynative.ksw.ZjSharedStream
import com.andrerinas.openheadunit.connection.carplaynative.ksw.ZjSocketKeeper
import com.andrerinas.openheadunit.connection.carplaynative.wireless.CarPlayWirelessManager
import com.andrerinas.openheadunit.connection.wifi.P2pGroupClaims
import com.andrerinas.openheadunit.connection.wifi.WifiLauncherManager
import com.andrerinas.openheadunit.connection.wifi.WifiLauncherMode
import com.andrerinas.openheadunit.connection.wifi.direct.StoredP2pIdentity
import com.andrerinas.openheadunit.connection.wifi.direct.WifiDirectManager
import com.andrerinas.openheadunit.connection.wifi.modes.WifiLauncherAuto
import com.andrerinas.openheadunit.connection.wifi.modes.WifiLauncherHelper
import com.andrerinas.openheadunit.connection.wifi.modes.WifiLauncherManual
import com.andrerinas.openheadunit.connection.wifi.modes.WifiLauncherNative
import com.andrerinas.openheadunit.connection.wifi.modes.helper.HelperStrategy
import com.andrerinas.openheadunit.connection.wifi.modes.nativeaa.NativeAaHandshakeManager
import com.andrerinas.openheadunit.connection.wifi.modes.nativeaa.NativeStrategy
import com.andrerinas.openheadunit.executive.ConnectionMode
import com.andrerinas.openheadunit.executive.DriverProfile
import com.andrerinas.openheadunit.executive.EnrollmentState
import com.andrerinas.openheadunit.executive.ExecutiveConfig
import com.andrerinas.openheadunit.executive.ExecutiveLauncherController
import com.andrerinas.openheadunit.executive.ExecutiveProfileStore
import com.andrerinas.openheadunit.executive.KswIgnitionTracker
import com.andrerinas.openheadunit.executive.ProjectionProtocol
import com.andrerinas.openheadunit.utils.Settings
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.AdditionalAnswers
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.stub
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.time.Duration
import java.util.Collections
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Round 9 remediation & proof tests (CR9-01 through CR9-04), including both control tests
 * from Claude's Round 9 proof suite (`R9ProofTest`).
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [Build.VERSION_CODES.Q])
class Cr9AuditRemediationTest {

    private lateinit var realApp: Application
    private lateinit var app: App
    private lateinit var settings: Settings
    private lateinit var store: ExecutiveProfileStore
    private lateinit var controller: ExecutiveLauncherController
    private lateinit var service: AapService
    private lateinit var fakeP2p: FakeP2pPlatform
    private lateinit var wdm: WifiDirectManager
    private lateinit var wlm: WifiLauncherManager
    private lateinit var cpMgr: CarPlayWirelessManager
    private lateinit var mockComm: CommManager
    private val backing = mutableMapOf<String, String>()
    private val clock = AtomicLong(100_000L)
    private val bootCount = AtomicInteger(900)
    private val aaConnectionState = MutableStateFlow<CommManager.ConnectionState>(CommManager.ConnectionState.Disconnected())
    private val aaConnected = AtomicBoolean(false)
    private val uartWrites = Collections.synchronizedList(ArrayList<String>())

    private val origWriter = KswBluetoothLine.writer
    private val origStarting = KswBluetoothLine.startingCheck
    private val origClock = KswBluetoothLine.clockMs
    private val origSleep = KswBluetoothLine.sleepMs

    private val driverCp = DriverProfile(
        id = "drv-cp",
        driverName = "Alex",
        deviceLabel = "iPhone",
        protocol = ProjectionProtocol.CARPLAY,
        bluetoothAddress = "02:AA:00:00:00:01",
        carPlayPairingId = "cp-alex",
        enrollmentState = EnrollmentState.ENROLLED,
    )

    private val driverAa = DriverProfile(
        id = "drv-aa",
        driverName = "Sam",
        deviceLabel = "Android Phone",
        protocol = ProjectionProtocol.ANDROID_AUTO,
        bluetoothAddress = "02:BB:00:00:00:02",
        wppDeviceId = "aa-sam",
        enrollmentState = EnrollmentState.ENROLLED,
    )

    private class FakeP2pPlatform {
        val manager: WifiP2pManager = mock()
        val channel: WifiP2pManager.Channel = mock()
        @Volatile var currentGroup: WifiP2pGroup? = null
        val createCount = AtomicInteger(0)
        val removeCount = AtomicInteger(0)
        val initCount = AtomicInteger(0)
        val discoverPeersCount = AtomicInteger(0)
        val eventLog = Collections.synchronizedList(ArrayList<String>())
        @Volatile var holdRemoveCallback: ((() -> Unit) -> Unit)? = null

        init {
            whenever(manager.initialize(any(), any(), anyOrNull())).thenAnswer {
                initCount.incrementAndGet()
                mock<WifiP2pManager.Channel>()
            }
            doAnswer { inv ->
                inv.getArgument<WifiP2pManager.GroupInfoListener>(1).onGroupInfoAvailable(currentGroup)
                null
            }.whenever(manager).requestGroupInfo(any(), any())
            doAnswer { inv ->
                val cfg = inv.getArgument<WifiP2pConfig>(1)
                val idx = createCount.incrementAndGet()
                val rawSsid = runCatching {
                    WifiP2pConfig::class.java.getDeclaredField("networkName").apply { isAccessible = true }.get(cfg) as? String
                }.getOrNull() ?: runCatching { cfg.networkName }.getOrNull()
                val rawPass = runCatching {
                    WifiP2pConfig::class.java.getDeclaredField("passphrase").apply { isAccessible = true }.get(cfg) as? String
                }.getOrNull() ?: runCatching { cfg.passphrase }.getOrNull()
                val ssid = rawSsid?.takeIf { it.isNotBlank() } ?: "DIRECT-AA-Gen$idx"
                val pass = rawPass?.takeIf { it.isNotBlank() } ?: "PassWord$idx"
                eventLog += "create"
                currentGroup = makeGroup(ssid, pass)
                inv.getArgument<WifiP2pManager.ActionListener>(2).onSuccess()
                null
            }.whenever(manager).createGroup(any(), any<WifiP2pConfig>(), any())
            doAnswer { inv ->
                val idx = createCount.incrementAndGet()
                eventLog += "create"
                currentGroup = makeGroup("DIRECT-AA-Plain$idx", "PlainPass$idx")
                inv.getArgument<WifiP2pManager.ActionListener>(1).onSuccess()
                null
            }.whenever(manager).createGroup(any(), any<WifiP2pManager.ActionListener>())
            doAnswer { inv ->
                val listener = inv.getArgument<WifiP2pManager.ActionListener>(1)
                val complete = {
                    if (currentGroup != null) {
                        removeCount.incrementAndGet()
                        eventLog += "remove"
                        currentGroup = null
                        listener.onSuccess()
                    } else {
                        // Matches Android WifiP2pService when no group exists (e.g. defensive remove before create).
                        listener.onFailure(WifiP2pManager.ERROR)
                    }
                }
                val hold = holdRemoveCallback
                if (hold != null) hold(complete) else complete()
                null
            }.whenever(manager).removeGroup(any(), any())
            doAnswer { inv ->
                discoverPeersCount.incrementAndGet()
                inv.getArgument<WifiP2pManager.ActionListener>(1).onSuccess()
                null
            }.whenever(manager).discoverPeers(any(), any())
            doAnswer { inv ->
                val info = mock<android.net.wifi.p2p.WifiP2pInfo>().apply {
                    groupFormed = currentGroup != null
                    isGroupOwner = currentGroup != null
                }
                inv.getArgument<WifiP2pManager.ConnectionInfoListener>(1).onConnectionInfoAvailable(info)
                null
            }.whenever(manager).requestConnectionInfo(any(), any())
        }

        fun seedGroup(ssid: String = "DIRECT-AA-OldNet", pass: String = "OldPass1234"): WifiP2pGroup {
            return makeGroup(ssid, pass).also { currentGroup = it }
        }

        private fun makeGroup(ssid: String, pass: String): WifiP2pGroup = mock<WifiP2pGroup>().apply {
            whenever(isGroupOwner).thenReturn(true)
            whenever(networkName).thenReturn(ssid)
            whenever(passphrase).thenReturn(pass)
            whenever(`interface`).thenReturn("p2p-wlan0-0")
            whenever(frequency).thenReturn(5180)
            whenever(clientList).thenReturn(emptyList())
        }
    }

    @Before
    fun setUp() {
        P2pGroupClaims.resetForTest()
        P2pGroupClaims.clockMs = { clock.get() }
        P2pGroupClaims.scheduleTimer = { _, _ -> ({}) }
        KswStatus.resetCallStatusForTest()
        KswStatus.setCallStatusOverrideForTest(KswStatus.VendorCallState.CLEAR)
        KswSettingsCallCache.resetForTest()
        KswModule.resetIphonePresenceForTest()
        ZjSocketKeeper.resetForTest()
        uartWrites.clear()
        KswBluetoothLine.resetForTest()
        KswBluetoothLine.startingCheck = { false }
        KswBluetoothLine.clockMs = { clock.get() }
        KswBluetoothLine.sleepMs = {}
        KswBluetoothLine.writer = { _, bytes -> uartWrites += String(bytes).trim(); true }

        realApp = RuntimeEnvironment.getApplication()
        shadowOf(realApp).grantPermissions("${realApp.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        shadowOf(realApp.getSystemService(Context.WIFI_SERVICE) as WifiManager).setWifiState(WifiManager.WIFI_STATE_ENABLED)
        CarPlayIdentityFile.certificateFile(realApp).apply { parentFile?.mkdirs(); writeBytes(byteArrayOf(1)) }
        CarPlayIdentityFile.keyFile(realApp).apply { parentFile?.mkdirs(); writeBytes(byteArrayOf(1)) }
        realApp.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().clear().commit()
        realApp.getSharedPreferences("ksw_ignition_state", Context.MODE_PRIVATE).edit().clear().commit()
        realApp.getSharedPreferences("carplay_ksw", Context.MODE_PRIVATE).edit().clear().commit()
        AndroidSettings.System.putInt(realApp.contentResolver, KswCallCover.CALLING, 0)
        AndroidSettings.System.putInt(realApp.contentResolver, KswCallBack.ON_PHONE, 0)

        fakeP2p = FakeP2pPlatform()
        app = mock(defaultAnswer = AdditionalAnswers.delegatesTo<Any>(realApp))
        doReturn(app).whenever(app).applicationContext
        doReturn(fakeP2p.manager).whenever(app).getSystemService(Context.WIFI_P2P_SERVICE)

        settings = Settings(realApp).apply {
            executiveLauncherEnabled = true
            wifiConnectionMode = WifiLauncherMode.NATIVE
            wifiDirectStableIdentity = true
            wifiDirectGroupIdentity = StoredP2pIdentity("DIRECT-AA-TestUnit", "TestPass1234")
            projectionPlatform = Settings.ProjectionPlatform.BOTH
            carPlayNativeEnabled = true
            carPlayKswChip = true
        }

        backing.clear()
        store = ExecutiveProfileStore(
            readRaw = { backing[it] },
            writeRawDurable = { k, v -> backing[k] = v; true },
        )
        store.save(
            ExecutiveConfig(
                mode = ConnectionMode.LAST_CONNECTED,
                preferredProfileId = driverCp.id,
                lastConnectedProfileId = driverAa.id,
                lastConnectedAnchorAddress = driverAa.bluetoothAddress,
                profiles = listOf(driverCp, driverAa),
            ),
        )

        controller = ExecutiveLauncherController(
            context = app,
            settings = settings,
            store = store,
            clockMs = { clock.get() },
            wallClockMs = { clock.get() },
            bootCountProvider = { bootCount.get() },
            activeCallProvider = { false },
            bluetoothReadyProvider = { null to null },
        )

        aaConnected.set(false)
        aaConnectionState.value = CommManager.ConnectionState.Disconnected()
        mockComm = mock {
            on { isBusy } doReturn false
            on { isConnected } doAnswer { aaConnected.get() }
            on { connectionState } doReturn aaConnectionState
            on { rearmSnapshot() } doReturn (null to null)
        }
        installComponent(controller)

        service = Robolectric.buildService(AapService::class.java).get()
        ContextWrapper::class.java.getDeclaredField("mBase").apply { isAccessible = true }.set(service, app)

        wdm = WifiDirectManager(app)
        WifiDirectManager::class.java.getDeclaredField("manager").apply { isAccessible = true }.set(wdm, fakeP2p.manager)
        WifiDirectManager::class.java.getDeclaredField("channel").apply { isAccessible = true }.set(wdm, fakeP2p.channel)
        WifiDirectManager::class.java.getDeclaredField("isGroupOwner").apply { isAccessible = true }.setBoolean(wdm, true)

        wlm = WifiLauncherManager(service)
        wlm.sharedServices.javaClass.getDeclaredField("wifiDirectManager").apply { isAccessible = true }.set(wlm.sharedServices, wdm)
        AapService::class.java.getDeclaredField("wifiLauncherManager").apply { isAccessible = true }.set(service, wlm)

        cpMgr = CarPlayWirelessManager(
            context = app,
            video = mock<BoxVideoSink>(),
            audio = mock<BoxAudioSink>(),
            gate = mock<BoxGate>(),
            aaSessionLive = { aaConnected.get() },
            displaySize = { 1280 to 480 },
            densityDpi = { 160 },
            onRaiseScreen = {},
            androidAutoHostsGroup = { false },
        )
        AapService::class.java.getDeclaredField("carPlayWirelessLazy").apply {
            isAccessible = true
            set(service, lazyOf<CarPlayWirelessManager?>(cpMgr))
        }
        service.carPlayWirelessManager
    }

    @After
    fun tearDown() {
        service.kswCallBack?.stop()
        service.kswCallBack = null
        service.serviceScope.cancel()
        controller.beginServiceRetirement(service.executiveTransportBridge)
        P2pGroupClaims.resetForTest()
        KswBluetoothLine.writer = origWriter
        KswBluetoothLine.startingCheck = origStarting
        KswBluetoothLine.clockMs = origClock
        KswBluetoothLine.sleepMs = origSleep
        KswBluetoothLine.resetForTest()
        KswStatus.resetCallStatusForTest()
        KswSettingsCallCache.resetForTest()
        KswModule.resetIphonePresenceForTest()
        ZjSocketKeeper.resetForTest()
    }

    private fun installComponent(ctrl: ExecutiveLauncherController) {
        val component = mock<AppComponent> {
            on { this.settings } doReturn settings
            on { this.executiveLauncher } doReturn ctrl
            on { this.commManager } doReturn mockComm
            on { this.carKeysManager } doReturn mock()
            on { this.videoDecoder } doReturn mock()
            on { this.audioDecoder } doReturn mock()
            on { this.notificationManager } doReturn (realApp.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager)
            on { this.wifiManager } doReturn (realApp.getSystemService(Context.WIFI_SERVICE) as WifiManager)
        }
        App::class.java.getDeclaredField("component\$delegate").apply { isAccessible = true }.set(app, lazyOf(component))
    }

    private fun wireRealAapServiceIgnition() {
        AapService::class.java.getDeclaredMethod("registerReceivers").apply { isAccessible = true }.invoke(service)
        controller.attachBridge(service.executiveTransportBridge)
        controller.onServiceReady()
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun sendKswAcc(action: String) {
        val receiver = AapService::class.java.getDeclaredField("kswIgnitionReceiver")
            .apply { isAccessible = true }
            .get(service) as android.content.BroadcastReceiver
        receiver.onReceive(app, Intent(action))
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun startCpHotspot(cp: CarPlayWirelessManager, gen: Int = 0, create: Boolean = true) {
        CarPlayWirelessManager::class.java.getDeclaredMethod(
            "startLocalHotspotIfSupported",
            Int::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType,
        ).apply { isAccessible = true }.invoke(cp, gen, create)
    }

    private fun native(hs: NativeAaHandshakeManager?, rearmCounter: AtomicInteger? = null): WifiLauncherNative {
        val n = mock<WifiLauncherNative>()
        whenever(n.mode).thenReturn(WifiLauncherMode.NATIVE)
        whenever(n.hasWifiDirect()).thenReturn(true)
        whenever(n.strategy).thenReturn(NativeStrategy.WIFI_DIRECT)
        whenever(n.handshakeManager).thenReturn(hs)
        if (rearmCounter != null) {
            doAnswer { rearmCounter.incrementAndGet(); null }.whenever(n).rearmAfterSessionEnd(any())
        }
        install(n)
        return n
    }

    private fun install(n: Any) {
        WifiLauncherManager::class.java.getDeclaredField("active").apply { isAccessible = true }.set(wlm, n)
        WifiLauncherManager::class.java.getDeclaredField("activeIsStarted").apply { isAccessible = true }.setBoolean(wlm, true)
    }

    private fun pump(ms: Long) {
        val e = System.nanoTime() + ms * 1_000_000
        while (System.nanoTime() < e) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
    }

    private fun ignitionOffFlag(): Boolean =
        AapService::class.java.getDeclaredField("ignitionOffTeardownActive").apply { isAccessible = true }.getBoolean(service)

    private fun switchMode(m: ConnectionMode) {
        store.save(ExecutiveConfig(mode = m, preferredProfileId = null, lastConnectedProfileId = null, profiles = listOf(driverCp, driverAa)))
        controller = ExecutiveLauncherController(
            context = app,
            settings = settings,
            store = store,
            clockMs = { clock.get() },
            wallClockMs = { clock.get() },
            bootCountProvider = { 990 },
            activeCallProvider = { false },
            bluetoothReadyProvider = { null to null },
        )
        installComponent(controller)
    }

    private fun invokeOnDisconnected(state: CommManager.ConnectionState.Disconnected) {
        AapService::class.java.getDeclaredMethod("onDisconnected", CommManager.ConnectionState.Disconnected::class.java)
            .apply { isAccessible = true }
            .invoke(service, state)
        shadowOf(Looper.getMainLooper()).idle()
    }

    // =========================================================================
    // CR9-01: Proof tests (control + real sync Disconnected order) + 9 s return + SCREEN_ON deep sleep
    // =========================================================================

    private fun liveAaOff(syncState: Boolean): Pair<Int, Int> {
        val hs = mock<NativeAaHandshakeManager> { on { isStarted() } doReturn true; on { isActive() } doReturn true }
        native(hs)
        wireRealAapServiceIgnition()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2))
        fakeP2p.seedGroup("DIRECT-AA-Live", "LivePass1234")
        aaConnected.set(true)
        aaConnectionState.value = CommManager.ConnectionState.TransportStarted
        val done = CompletableDeferred<Unit>()
        val asked = AtomicInteger(0)
        doAnswer {
            asked.incrementAndGet()
            if (syncState) {
                aaConnected.set(false)
                aaConnectionState.value = CommManager.ConnectionState.Disconnected(hadPhysicalConnection = true, isUserExit = false)
            }
            true
        }.whenever(mockComm).disconnectIfSerial(any(), any(), any(), any())
        mockComm.stub { onBlocking { awaitDisconnectComplete() } doSuspendableAnswer { done.await() } }
        val res = controller.tryReserveAdmission("aa-serial:7", ProjectionProtocol.ANDROID_AUTO, driverAa.bluetoothAddress, wppDeviceId = driverAa.wppDeviceId)
        controller.commitReservation(res.reservation!!.reservationId, driverAa.bluetoothAddress, wppDeviceId = driverAa.wppDeviceId)
        val before = fakeP2p.removeCount.get()
        sendKswAcc(KswIgnitionTracker.ACTION_KSW_ACC_OFF)
        clock.addAndGet(8_000L)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(8))
        pump(300)
        return asked.get() to (fakeP2p.removeCount.get() - before)
    }

    @Test
    fun `CR9-01 P1 control state still connected after disconnect call`() {
        assertEquals(1 to 0, liveAaOff(false))
    }

    @Test
    fun `CR9-01 P1 real order state already disconnected - removal must still wait`() {
        assertEquals(1 to 0, liveAaOff(true))
    }

    @Test
    fun `CR9-01 return at 9s while removal is pending finishes removal first then brings network up once`() {
        val hs = mock<NativeAaHandshakeManager> { on { isStarted() } doReturn true; on { isActive() } doReturn true }
        native(hs)
        wireRealAapServiceIgnition()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2))
        fakeP2p.seedGroup("DIRECT-AA-Live", "LivePass1234")
        aaConnected.set(true)
        aaConnectionState.value = CommManager.ConnectionState.TransportStarted
        val done = CompletableDeferred<Unit>()
        doAnswer {
            aaConnected.set(false)
            aaConnectionState.value = CommManager.ConnectionState.Disconnected(hadPhysicalConnection = true, isUserExit = false)
            true
        }.whenever(mockComm).disconnectIfSerial(any(), any(), any(), any())
        mockComm.stub { onBlocking { awaitDisconnectComplete() } doSuspendableAnswer { done.await() } }

        val res = controller.tryReserveAdmission("aa-serial:7", ProjectionProtocol.ANDROID_AUTO, driverAa.bluetoothAddress, wppDeviceId = driverAa.wppDeviceId)
        controller.commitReservation(res.reservation!!.reservationId, driverAa.bluetoothAddress, wppDeviceId = driverAa.wppDeviceId)
        val removesBefore = fakeP2p.removeCount.get()
        val createsBefore = fakeP2p.createCount.get()
        fakeP2p.eventLog.clear()

        // 8 s ACC_OFF -> disconnect runs, removal waits for awaitDisconnectComplete()
        sendKswAcc(KswIgnitionTracker.ACTION_KSW_ACC_OFF)
        clock.addAndGet(8_000L)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(8))
        assertEquals("0 removals while disconnect still in flight", removesBefore, fakeP2p.removeCount.get())

        // 9 s ACC_ON arrives WHILE removal is still pending -> MUST NOT cancel removal and MUST NOT create yet!
        clock.addAndGet(1_000L)
        sendKswAcc(KswIgnitionTracker.ACTION_KSW_ACC_ON)
        pump(200)
        assertEquals("must NOT cancel removal or create before disconnect finishes", removesBefore, fakeP2p.removeCount.get())
        assertEquals("must NOT create while removal is pending", createsBefore, fakeP2p.createCount.get())

        // Now disconnect finishes -> ONE removal happens FIRST, THEN ONE create!
        done.complete(Unit)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(3))
        pump(300)

        assertEquals("exactly one removal after disconnect finishes", removesBefore + 1, fakeP2p.removeCount.get())
        assertEquals("exactly one create after removal finishes", createsBefore + 1, fakeP2p.createCount.get())
        assertEquals("removal must strictly precede create", listOf("remove", "create"), fakeP2p.eventLog)
        assertFalse("ignitionOffTeardownActive must be false after return completes", ignitionOffFlag())
    }

    @Test
    fun `CR9-01 SCREEN_ON first after deep sleep with Android Auto live waits for disconnect removes once then creates once`() {
        val hs = mock<NativeAaHandshakeManager> { on { isStarted() } doReturn true; on { isActive() } doReturn true }
        native(hs)
        wireRealAapServiceIgnition()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2))
        fakeP2p.seedGroup("DIRECT-AA-DeepSleep", "DeepPass1234")
        aaConnected.set(true)
        aaConnectionState.value = CommManager.ConnectionState.TransportStarted
        val done = CompletableDeferred<Unit>()
        doAnswer {
            aaConnected.set(false)
            aaConnectionState.value = CommManager.ConnectionState.Disconnected(hadPhysicalConnection = true, isUserExit = false)
            true
        }.whenever(mockComm).disconnectIfSerial(any(), any(), any(), any())
        mockComm.stub { onBlocking { awaitDisconnectComplete() } doSuspendableAnswer { done.await() } }

        val res = controller.tryReserveAdmission("aa-serial:11", ProjectionProtocol.ANDROID_AUTO, driverAa.bluetoothAddress, wppDeviceId = driverAa.wppDeviceId)
        controller.commitReservation(res.reservation!!.reservationId, driverAa.bluetoothAddress, wppDeviceId = driverAa.wppDeviceId)
        val removesBefore = fakeP2p.removeCount.get()
        val createsBefore = fakeP2p.createCount.get()
        fakeP2p.eventLog.clear()

        // Deep sleep skipped the 8 s timer; SCREEN_ON arrives first at 65 s -> end and return run back-to-back!
        controller.ignitionTracker.scheduleTimer = { _, _ -> ({}) }
        val offAt = clock.get()
        sendKswAcc(KswIgnitionTracker.ACTION_KSW_ACC_OFF)
        clock.addAndGet(65_000L)
        assertTrue(controller.onScreenOnAfterSleep(offAt, 65_000L))
        pump(200)

        assertEquals("removal must wait for disconnect even on back-to-back deep-sleep SCREEN_ON", removesBefore, fakeP2p.removeCount.get())
        assertEquals("create must wait until removal finishes", createsBefore, fakeP2p.createCount.get())

        done.complete(Unit)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(3))
        pump(300)

        assertEquals("exactly one removal on deep-sleep wake", removesBefore + 1, fakeP2p.removeCount.get())
        assertEquals("exactly one create after removal", createsBefore + 1, fakeP2p.createCount.get())
        assertEquals("strict remove-then-create ordering", listOf("remove", "create"), fakeP2p.eventLog)
        assertFalse("ignitionOffTeardownActive must end after return", ignitionOffFlag())
    }

    // =========================================================================
    // CR9-02: Proof tests (control + commit while off) + tap CP/AA with & without ACC_ON + later AA drop re-arms
    // =========================================================================

    private fun offThen(commitWhileOff: Boolean): Pair<Boolean, Boolean> {
        switchMode(ConnectionMode.FIRST_AVAILABLE)
        val hs = mock<NativeAaHandshakeManager> { on { isStarted() } doReturn true; on { isActive() } doReturn true }
        val rearmCalls = AtomicInteger(0)
        native(hs, rearmCalls)
        wireRealAapServiceIgnition()
        fakeP2p.seedGroup()
        val g = cpMgr.installActiveGenerationForTest()
        startCpHotspot(cpMgr, gen = g, create = true)
        sendKswAcc(KswIgnitionTracker.ACTION_KSW_ACC_OFF)
        clock.addAndGet(8_000L)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(8))
        assertFalse(cpMgr.isListening)
        val off = cpMgr.currentStartGeneration
        clock.addAndGet(12_000L)
        if (commitWhileOff) {
            val r = controller.tryReserveAdmission("aa-serial:9", ProjectionProtocol.ANDROID_AUTO, driverAa.bluetoothAddress, wppDeviceId = driverAa.wppDeviceId)
            assertNotNull("reservation", r.reservation)
            assertNotNull("commit", controller.commitReservation(r.reservation!!.reservationId, driverAa.bluetoothAddress, wppDeviceId = driverAa.wppDeviceId))
        }
        clock.addAndGet(20_000L)
        sendKswAcc(KswIgnitionTracker.ACTION_KSW_ACC_ON)
        pump(700)
        val cpRestored = cpMgr.isListening || cpMgr.currentStartGeneration > off
        val flagAfter = ignitionOffFlag()
        if (commitWhileOff) {
            // Later Android Auto drop must re-arm (not stay suppressed by ignitionOffTeardownActive)!
            val disc = CommManager.ConnectionState.Disconnected(hadPhysicalConnection = true, isUserExit = false)
            aaConnected.set(false)
            aaConnectionState.value = disc
            invokeOnDisconnected(disc)
            assertEquals("CR9-02: later AA drop must re-arm once ignitionOffTeardownActive ended", 1, rearmCalls.get())
        }
        return cpRestored to flagAfter
    }

    @Test
    fun `CR9-02 P2 control nobody connects while off`() {
        assertEquals(true to false, offThen(false))
    }

    @Test
    fun `CR9-02 P2 a phone connects while off then ACC_ON - listeners back flag cleared and later AA drop re-arms`() {
        assertEquals(true to false, offThen(true))
    }

    private fun verifyTapWhileOff(targetProfile: DriverProfile, sendAccOnAfter: Boolean) {
        switchMode(ConnectionMode.FIRST_AVAILABLE)
        val hs = mock<NativeAaHandshakeManager> { on { isStarted() } doReturn true; on { isActive() } doReturn true }
        val rearmCalls = AtomicInteger(0)
        native(hs, rearmCalls)
        wireRealAapServiceIgnition()
        val returnBringUpCalls = AtomicInteger(0)
        val origReturn = controller.onIgnitionReturnListeners
        controller.onIgnitionReturnListeners = {
            returnBringUpCalls.incrementAndGet()
            origReturn?.invoke()
        }

        fakeP2p.seedGroup()
        val g = cpMgr.installActiveGenerationForTest()
        startCpHotspot(cpMgr, gen = g, create = true)
        sendKswAcc(KswIgnitionTracker.ACTION_KSW_ACC_OFF)
        clock.addAndGet(8_000L)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(8))
        assertFalse("CarPlay stopped at 8 s off", cpMgr.isListening)
        assertTrue("ignitionOffTeardownActive set at 8 s off", ignitionOffFlag())
        val cpGenAtOff = cpMgr.currentStartGeneration
        uartWrites.clear()

        // Tap driver tile while ignition is still off (12 s after ACC_OFF)
        clock.addAndGet(12_000L)
        controller.onUserTapProfile(targetProfile.id)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2))
        pump(400)

        assertEquals("return bring-up must run exactly once on tap after 8 s teardown", 1, returnBringUpCalls.get())
        assertFalse("ignitionOffTeardownActive must end after tap", ignitionOffFlag())
        assertTrue(
            "CarPlay listener must be restored on tap (target=${targetProfile.protocol})",
            cpMgr.isListening || cpMgr.currentStartGeneration > cpGenAtOff,
        )
        assertTrue(
            "AA WifiDirectManager must be restored on tap (target=${targetProfile.protocol})",
            !wdm.isStopped && wdm.hasOpenChannel,
        )

        if (sendAccOnAfter) {
            clock.addAndGet(20_000L)
            sendKswAcc(KswIgnitionTracker.ACTION_KSW_ACC_ON)
            pump(300)
            assertEquals("later ACC_ON must NOT run return bring-up a second time", 1, returnBringUpCalls.get())
        }

        // Later Android Auto drop must re-arm!
        val disc = CommManager.ConnectionState.Disconnected(hadPhysicalConnection = true, isUserExit = false)
        aaConnected.set(false)
        aaConnectionState.value = disc
        invokeOnDisconnected(disc)
        assertEquals("later AA drop must re-arm", 1, rearmCalls.get())
    }

    @Test
    fun `CR9-02 tap CarPlay tile while off followed by ACC_ON restores once clears flag and later AA drop re-arms`() {
        verifyTapWhileOff(driverCp, sendAccOnAfter = true)
    }

    @Test
    fun `CR9-02 tap CarPlay tile while off with NO ACC_ON restores once clears flag and later AA drop re-arms`() {
        verifyTapWhileOff(driverCp, sendAccOnAfter = false)
    }

    @Test
    fun `CR9-02 tap Android Auto tile while off followed by ACC_ON restores once clears flag and later AA drop re-arms`() {
        verifyTapWhileOff(driverAa, sendAccOnAfter = true)
    }

    @Test
    fun `CR9-02 tap Android Auto tile while off with NO ACC_ON restores once clears flag and later AA drop re-arms`() {
        verifyTapWhileOff(driverAa, sendAccOnAfter = false)
    }

    // =========================================================================
    // CR9-03: Helper mode return uses makeVisible via launcher (not startNativeAaQuietHost); other modes untouched
    // =========================================================================

    @Test
    fun `CR9-03 P3 helper mode return must not start a native group and uses helper makeVisible path`() {
        switchMode(ConnectionMode.FIRST_AVAILABLE)
        settings.wifiConnectionMode = WifiLauncherMode.HELPER
        settings.helperConnectionStrategy = HelperStrategy.WIFI_DIRECT
        val helper = mock<WifiLauncherHelper>()
        whenever(helper.mode).thenReturn(WifiLauncherMode.HELPER)
        whenever(helper.hasWifiDirect()).thenReturn(true)
        install(helper)
        wireRealAapServiceIgnition()
        fakeP2p.seedGroup()

        sendKswAcc(KswIgnitionTracker.ACTION_KSW_ACC_OFF)
        clock.addAndGet(8_000L)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(8))
        clock.addAndGet(20_000L)
        sendKswAcc(KswIgnitionTracker.ACTION_KSW_ACC_ON)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(3))

        val nativeStamp = WifiDirectManager::class.java.getDeclaredField("lastNativeBringUpAtMs").apply { isAccessible = true }.getLong(wdm)
        assertEquals("native bring-up stamp must stay 0 in helper mode", 0L, nativeStamp)
        verify(helper).restartDiscovery()
    }

    @Test
    fun `CR9-03 AUTO and MANUAL modes on return never call startNativeAaQuietHost`() {
        for (launcher in listOf(WifiLauncherAuto(wlm), WifiLauncherManual(wlm))) {
            switchMode(ConnectionMode.FIRST_AVAILABLE)
            settings.wifiConnectionMode = launcher.mode
            install(launcher)
            wireRealAapServiceIgnition()
            fakeP2p.seedGroup()
            WifiDirectManager::class.java.getDeclaredField("channel").apply { isAccessible = true }.set(wdm, fakeP2p.channel)
            WifiDirectManager::class.java.getDeclaredField("isGroupOwner").apply { isAccessible = true }.setBoolean(wdm, true)

            sendKswAcc(KswIgnitionTracker.ACTION_KSW_ACC_OFF)
            clock.addAndGet(8_000L)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(8))
            clock.addAndGet(20_000L)
            sendKswAcc(KswIgnitionTracker.ACTION_KSW_ACC_ON)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(3))

            val nativeStamp = WifiDirectManager::class.java.getDeclaredField("lastNativeBringUpAtMs").apply { isAccessible = true }.getLong(wdm)
            assertEquals("mode=${launcher.mode}: must NEVER call startNativeAaQuietHost", 0L, nativeStamp)
        }
    }

    // =========================================================================
    // CR9-04: HFP NOT connected + AT#IR marked sent + announcement 100 ms later -> NOT confirmed
    // =========================================================================

    @Test
    fun `CR9-04 HFP disconnected with AT#IR marked sent and announcement 100ms later must NOT confirm unit`() {
        val t = AtomicLong(100_000L)
        val lines = LinkedBlockingQueue<String>()
        val rx = LinkedBlockingQueue<ByteArray>()
        val mod = KswModule(
            openControl = {
                object : ZjControlPort {
                    override fun read(timeoutMs: Int) = lines.poll(2, TimeUnit.MILLISECONDS)?.toByteArray() ?: ByteArray(0)
                    override fun write(bytes: ByteArray) = true
                    override fun close() = Unit
                }
            },
            openData = {
                ZjSharedStream(object : InputStream() {
                    override fun read() = throw UnsupportedOperationException()
                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        val c = rx.take()
                        return if (c.isEmpty()) -1 else { c.copyInto(b, off); c.size }
                    }
                }, ByteArrayOutputStream(), drains = false) { rx.offer(ByteArray(0)) }
            },
            busy = { false },
            onCarPlay = {},
            log = {},
            clock = t::get,
        )
        try {
            mod.ready()
            val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (!mod.socketOpened && System.nanoTime() < end) Thread.sleep(5)
            lines.add("IS100123456789ABIE\r\n")
            while (KswModule.activeIphoneAddress != "01:23:45:67:89:AB" && System.nanoTime() < end) Thread.sleep(5)
            mod.hold()

            // CR9-04: HFP NOT connected, AT#IR explicitly marked sent, announcement 100 ms later -> MUST NOT confirm!
            t.addAndGet(1_000L)
            KswModule.requestIphonePresenceProbe(hfpConnected = false)
            KswModule.markAtIrSent(t.get())
            t.addAndGet(100L)
            KswModule.recordIphoneAnnouncement("01:23:45:67:89:AB", t.get())
            assertFalse(
                "CR9-04: announcement 100 ms after AT#IR with HFP NOT connected must NOT confirm unit",
                KswModule.atIrReannounceObserved,
            )

            // Positive control: HFP connected, AT#IR marked sent, announcement 100 ms later -> DOES confirm!
            t.addAndGet(5_000L)
            KswModule.requestIphonePresenceProbe(hfpConnected = true)
            KswModule.markAtIrSent(t.get())
            t.addAndGet(100L)
            KswModule.recordIphoneAnnouncement("01:23:45:67:89:AB", t.get())
            assertTrue(
                "positive control: announcement 100 ms after AT#IR with HFP connected confirms unit",
                KswModule.atIrReannounceObserved,
            )
        } finally {
            mod.close()
            rx.offer(ByteArray(0))
        }
    }

    // =========================================================================
    // R10 Proof Tests (T1, T3, T9 from Claude's Round 10 proof suite)
    // =========================================================================

    private fun setupLiveAaForR10Proof(disconnectDone: CompletableDeferred<Unit>) {
        wireRealAapServiceIgnition()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2))
        fakeP2p.seedGroup("DIRECT-AA-Live", "LivePass1234")
        aaConnected.set(true)
        aaConnectionState.value = CommManager.ConnectionState.TransportStarted
        doAnswer {
            aaConnected.set(false)
            aaConnectionState.value = CommManager.ConnectionState.Disconnected(hadPhysicalConnection = true, isUserExit = false)
            true
        }.whenever(mockComm).disconnectIfSerial(any(), any(), any(), any())
        mockComm.stub { onBlocking { awaitDisconnectComplete() } doSuspendableAnswer { disconnectDone.await() } }
        val res = controller.tryReserveAdmission(
            "aa-serial:7",
            ProjectionProtocol.ANDROID_AUTO,
            driverAa.bluetoothAddress,
            wppDeviceId = driverAa.wppDeviceId,
        )
        controller.commitReservation(
            res.reservation!!.reservationId,
            driverAa.bluetoothAddress,
            wppDeviceId = driverAa.wppDeviceId,
        )
        fakeP2p.eventLog.clear()
    }

    @Test
    fun `R10 T1 held removeGroup answer - the return creates only after the removal answered`() {
        val hs = mock<NativeAaHandshakeManager> {
            on { isStarted() } doReturn true
            on { isActive() } doReturn true
        }
        native(hs)
        val disconnectDone = CompletableDeferred<Unit>()
        var answer: (() -> Unit)? = null
        setupLiveAaForR10Proof(disconnectDone)
        fakeP2p.holdRemoveCallback = { answer = it }

        sendKswAcc(KswIgnitionTracker.ACTION_KSW_ACC_OFF)
        clock.addAndGet(8_000L)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(8))
        disconnectDone.complete(Unit)
        pump(100)
        assertNotNull("removeGroup asked", answer)
        val initsBefore = fakeP2p.initCount.get()

        clock.addAndGet(1_000L)
        sendKswAcc(KswIgnitionTracker.ACTION_KSW_ACC_ON)
        pump(200)

        assertEquals("no new channel or bring-up while removeGroup is unanswered", initsBefore, fakeP2p.initCount.get())
        verify(fakeP2p.manager, org.mockito.kotlin.times(1)).removeGroup(any(), any())
        assertTrue(wdm.isStopped)
        assertEquals("no create while removeGroup is unanswered", emptyList<String>(), fakeP2p.eventLog.toList())

        fakeP2p.holdRemoveCallback = null
        answer!!.invoke()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2))
        pump(200)
        assertEquals(listOf("remove", "create"), fakeP2p.eventLog.toList())
        assertFalse(ignitionOffFlag())
    }

    @Test
    fun `R10 T3 a disconnect that never finishes is bounded to 3 s and the pending return still runs`() {
        val hs = mock<NativeAaHandshakeManager> {
            on { isStarted() } doReturn true
            on { isActive() } doReturn true
        }
        native(hs)
        val neverFinishes = CompletableDeferred<Unit>()
        setupLiveAaForR10Proof(neverFinishes)

        sendKswAcc(KswIgnitionTracker.ACTION_KSW_ACC_OFF)
        clock.addAndGet(8_000L)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(8))
        clock.addAndGet(1_000L)
        sendKswAcc(KswIgnitionTracker.ACTION_KSW_ACC_ON)
        pump(200)
        assertEquals(emptyList<String>(), fakeP2p.eventLog.toList())

        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(3_200))
        pump(300)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2))
        pump(200)
        assertEquals(listOf("remove", "create"), fakeP2p.eventLog.toList())
        assertFalse(ignitionOffFlag())
    }

    @Test
    fun `R10 T9 tap on CarPlay tile while removeGroup is unanswered - CarPlay starts only after it`() {
        val hs = mock<NativeAaHandshakeManager> {
            on { isStarted() } doReturn true
            on { isActive() } doReturn true
        }
        native(hs)
        val disconnectDone = CompletableDeferred<Unit>()
        var answer: (() -> Unit)? = null
        setupLiveAaForR10Proof(disconnectDone)
        fakeP2p.holdRemoveCallback = { answer = it }

        sendKswAcc(KswIgnitionTracker.ACTION_KSW_ACC_OFF)
        clock.addAndGet(8_000L)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(8))
        disconnectDone.complete(Unit)
        pump(100)
        assertNotNull(answer)
        val gen = cpMgr.currentStartGeneration

        clock.addAndGet(500L)
        controller.onUserTapProfile(driverCp.id)
        pump(400)
        assertEquals("CarPlay must not start over the pending removal", gen, cpMgr.currentStartGeneration)
        assertFalse(cpMgr.isListening)

        fakeP2p.holdRemoveCallback = null
        answer!!.invoke()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2))
        pump(500)
        assertTrue("CarPlay starts afterwards", cpMgr.isListening || cpMgr.currentStartGeneration > gen)
        assertFalse(ignitionOffFlag())
    }
}
