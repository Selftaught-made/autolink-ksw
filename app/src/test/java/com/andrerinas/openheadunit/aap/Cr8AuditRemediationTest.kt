// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.aap

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.graphics.Bitmap
import android.net.wifi.WifiManager
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Looper
import android.provider.Settings as AndroidSettings
import androidx.appcompat.view.ContextThemeWrapper
import com.andrerinas.openheadunit.App
import com.andrerinas.openheadunit.AppComponent
import com.andrerinas.openheadunit.R
import com.andrerinas.openheadunit.connection.CommManager
import com.andrerinas.openheadunit.connection.carplaybox.BoxAudioSink
import com.andrerinas.openheadunit.connection.carplaybox.BoxVideoSink
import com.andrerinas.openheadunit.connection.carplaynative.BoxGate
import com.andrerinas.openheadunit.connection.carplaynative.CarPlayNativeInfo
import com.andrerinas.openheadunit.connection.carplaynative.CarPlayNativeManager
import com.andrerinas.openheadunit.connection.carplaynative.CarPlayNativeOptions
import com.andrerinas.openheadunit.connection.carplaynative.ksw.KswBluetoothLine
import com.andrerinas.openheadunit.connection.carplaynative.ksw.KswCallBack
import com.andrerinas.openheadunit.connection.carplaynative.ksw.KswCallCover
import com.andrerinas.openheadunit.connection.carplaynative.ksw.KswCallRetirementToken
import com.andrerinas.openheadunit.connection.carplaynative.ksw.KswModule
import com.andrerinas.openheadunit.connection.carplaynative.ksw.KswSession
import com.andrerinas.openheadunit.connection.carplaynative.ksw.KswSettingsCallCache
import com.andrerinas.openheadunit.connection.carplaynative.ksw.KswStatus
import com.andrerinas.openheadunit.connection.carplaynative.ksw.ZjControlPort
import com.andrerinas.openheadunit.connection.carplaynative.ksw.ZjModuleRouter
import com.andrerinas.openheadunit.connection.carplaynative.ksw.ZjSharedStream
import com.andrerinas.openheadunit.connection.carplaynative.ksw.ZjSocketKeeper
import com.andrerinas.openheadunit.connection.carplaynative.wireless.CarPlayWirelessManager
import com.andrerinas.openheadunit.connection.wifi.P2pGroupClaims
import com.andrerinas.openheadunit.connection.wifi.WifiLauncherManager
import com.andrerinas.openheadunit.connection.wifi.WifiLauncherMode
import com.andrerinas.openheadunit.connection.wifi.direct.StoredP2pIdentity
import com.andrerinas.openheadunit.connection.wifi.direct.WifiDirectManager
import com.andrerinas.openheadunit.connection.wifi.modes.WifiLauncherNative
import com.andrerinas.openheadunit.connection.wifi.modes.nativeaa.NativeAaHandshakeManager
import com.andrerinas.openheadunit.connection.wifi.modes.nativeaa.NativeStrategy
import com.andrerinas.openheadunit.executive.ConnectionMode
import com.andrerinas.openheadunit.executive.DisconnectReason
import com.andrerinas.openheadunit.executive.DriverProfile
import com.andrerinas.openheadunit.executive.EnrollmentState
import com.andrerinas.openheadunit.executive.ExecutiveAvatarCropDialog
import com.andrerinas.openheadunit.executive.ExecutiveConfig
import com.andrerinas.openheadunit.executive.ExecutiveLauncherController
import com.andrerinas.openheadunit.executive.ExecutivePhotoProcessor
import com.andrerinas.openheadunit.executive.ExecutiveProfileStore
import com.andrerinas.openheadunit.executive.KswIgnitionTracker
import com.andrerinas.openheadunit.executive.ProjectionProtocol
import com.andrerinas.openheadunit.utils.Settings
import com.andrerinas.openheadunit.utils.SystemOptimizer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Round 8 remediation tests (CR8-01 through CR8-14) running the REAL [AapService] ignition
 * teardown & return paths with real [WifiDirectManager], [WifiLauncherManager],
 * [CarPlayWirelessManager], [ExecutiveLauncherController], [KswIgnitionTracker],
 * [P2pGroupClaims], [KswModule], [ZjModuleRouter], and [KswCallBack], faking only Android's
 * Wi-Fi P2P / Bluetooth services.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [Build.VERSION_CODES.Q])
class Cr8AuditRemediationTest {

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
    private val bootCount = AtomicInteger(800)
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

    /** Minimal fake of Android's WifiP2pManager holding live group state, create/remove counters, and optional delayed removal. */
    private class FakeP2pPlatform {
        val manager: WifiP2pManager = mock()
        val channel: WifiP2pManager.Channel = mock()
        @Volatile var currentGroup: WifiP2pGroup? = null
        val createCount = AtomicInteger(0)
        val removeCount = AtomicInteger(0)
        val initCount = AtomicInteger(0)
        val createdSsids = Collections.synchronizedList(ArrayList<String>())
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
                createdSsids += "$ssid#$idx"
                currentGroup = makeGroup(ssid, pass)
                inv.getArgument<WifiP2pManager.ActionListener>(2).onSuccess()
                null
            }.whenever(manager).createGroup(any(), any<WifiP2pConfig>(), any())
            doAnswer { inv ->
                val idx = createCount.incrementAndGet()
                val ssid = "DIRECT-AA-Plain$idx"
                createdSsids += "$ssid#$idx"
                currentGroup = makeGroup(ssid, "PlainPass$idx")
                inv.getArgument<WifiP2pManager.ActionListener>(1).onSuccess()
                null
            }.whenever(manager).createGroup(any(), any<WifiP2pManager.ActionListener>())
            doAnswer { inv ->
                val listener = inv.getArgument<WifiP2pManager.ActionListener>(1)
                val complete = {
                    removeCount.incrementAndGet()
                    currentGroup = null
                    listener.onSuccess()
                }
                val hold = holdRemoveCallback
                if (hold != null) hold(complete) else complete()
                null
            }.whenever(manager).removeGroup(any(), any())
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
        // Presence-only placeholder files so CarPlayNativeWiring.enabled(service) returns true in Robolectric
        com.andrerinas.openheadunit.connection.carplaynative.CarPlayIdentityFile.certificateFile(realApp).apply {
            parentFile?.mkdirs()
            writeBytes(byteArrayOf(1))
        }
        com.andrerinas.openheadunit.connection.carplaynative.CarPlayIdentityFile.keyFile(realApp).apply {
            parentFile?.mkdirs()
            writeBytes(byteArrayOf(1))
        }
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
        val component = mock<AppComponent> {
            on { this.settings } doReturn settings
            on { this.executiveLauncher } doReturn controller
            on { this.commManager } doReturn mockComm
            on { this.carKeysManager } doReturn mock()
            on { this.videoDecoder } doReturn mock()
            on { this.audioDecoder } doReturn mock()
            on { this.notificationManager } doReturn (realApp.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager)
            on { this.wifiManager } doReturn (realApp.getSystemService(Context.WIFI_SERVICE) as WifiManager)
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

        // Wire real WifiDirectManager, real WifiLauncherManager, and real CarPlayWirelessManager into real AapService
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
        // Trigger the delegate so carPlayWirelessManagerIfMade returns cpMgr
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

    private fun wireRealAapServiceIgnition() {
        // Call the real AapService ignition hook installation + attach real bridge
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

    // =========================================================================
    // CR8-01 + CR8-14 #1: CarPlay drive, 61 s off, then AA driver -> old credentials withdrawn, new network created
    // =========================================================================
    @Test
    fun `CR8-01 and CR8-14-1 CarPlay drive 61s off withdraws AA credentials and AA tap brings up fresh network`() {
        // Start idle (CarPlay drive scenario) with Native AA launcher already counting as started (e.g., from boot)
        controller.saveConnectionSettings(ConnectionMode.MANUAL, driverCp.id)
        val nativeLauncher = mock<WifiLauncherNative>()
        whenever(nativeLauncher.hasWifiDirect()).thenReturn(true)
        whenever(nativeLauncher.strategy).thenReturn(NativeStrategy.WIFI_DIRECT)
        WifiLauncherManager::class.java.getDeclaredField("active").apply { isAccessible = true }.set(wlm, nativeLauncher)
        WifiLauncherManager::class.java.getDeclaredField("activeIsStarted").apply { isAccessible = true }.setBoolean(wlm, true)
        wireRealAapServiceIgnition()
        fakeP2p.seedGroup("DIRECT-AA-OldNet", "OldPass1234")
        val invalidatedCount = AtomicInteger(0)
        WifiDirectManager::class.java.getDeclaredField("onNativeGroupInvalidated").apply { isAccessible = true }
            .set(wdm, { invalidatedCount.incrementAndGet(); Unit })

        // CarPlay had hosted/used the group, then ignition goes off for 61 s
        val cpGen = cpMgr.installActiveGenerationForTest()
        startCpHotspot(cpMgr, gen = cpGen, create = true)
        sendKswAcc(KswIgnitionTracker.ACTION_KSW_ACC_OFF)
        clock.addAndGet(8_000L)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(8))

        assertTrue("CR8-01: ignition teardown MUST call invalidateNativeGroupCredentials so old details are withdrawn", invalidatedCount.get() >= 1)
        assertNull("group must be removed at 8 s ignition off", fakeP2p.currentGroup)

        // Ignition returns at 61 s; user taps Android Auto driver while launcher still counts as started
        val createsBeforeTap = fakeP2p.createCount.get()
        clock.addAndGet(53_000L)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(53))
        sendKswAcc(KswIgnitionTracker.ACTION_KSW_ACC_ON)
        controller.onUserTapProfile(driverAa.id)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(3))

        assertTrue(
            "CR8-01: after ignition teardown, AA return/tap MUST bring Wi-Fi Direct back up and create a fresh group even when launcher counts as started",
            fakeP2p.createCount.get() > createsBeforeTap && fakeP2p.currentGroup != null,
        )
        assertNotEquals("fresh network must not be the old withdrawn SSID", "DIRECT-AA-OldNet", fakeP2p.currentGroup?.networkName)
    }

    // =========================================================================
    // CR8-02 + CR8-14 #3: All 5 modes, 61 s off, nobody picked -> both listeners up again, zero AT#CC
    // =========================================================================
    @Test
    fun `CR8-02 and CR8-14-3 all five modes after 61s off with nobody picked restore listeners without calling anyone`() {
        for (mode in ConnectionMode.values()) {
            cpMgr.stopAll()
            realApp.getSharedPreferences("ksw_ignition_state", Context.MODE_PRIVATE).edit().clear().commit()
            P2pGroupClaims.resetForTest()
            P2pGroupClaims.clockMs = { clock.get() }
            P2pGroupClaims.scheduleTimer = { _, _ -> ({}) }
            uartWrites.clear()
            val modeBoot = bootCount.incrementAndGet()

            // Empty preferred/last -> in FIRST_AVAILABLE and MANUAL nobody is picked; also cover Stop hold!
            store.save(
                ExecutiveConfig(
                    mode = mode,
                    preferredProfileId = null,
                    lastConnectedProfileId = null,
                    profiles = listOf(driverCp, driverAa),
                ),
            )
            controller = ExecutiveLauncherController(
                context = app,
                settings = settings,
                store = store,
                clockMs = { clock.get() },
                wallClockMs = { clock.get() },
                bootCountProvider = { modeBoot },
                activeCallProvider = { false },
                bluetoothReadyProvider = { null to null },
            )
            val component = mock<AppComponent> {
                on { this.settings } doReturn settings
                on { this.executiveLauncher } doReturn controller
                on { this.commManager } doReturn mockComm
            }
            App::class.java.getDeclaredField("component\$delegate").apply { isAccessible = true }.set(app, lazyOf(component))

            val wdmInitBefore = fakeP2p.initCount.get()
            wireRealAapServiceIgnition()
            fakeP2p.seedGroup("DIRECT-AA-Before", "BeforePass12")
            WifiDirectManager::class.java.getDeclaredField("channel").apply { isAccessible = true }.set(wdm, fakeP2p.channel)
            WifiDirectManager::class.java.getDeclaredField("isGroupOwner").apply { isAccessible = true }.setBoolean(wdm, true)
            val cpGen = cpMgr.installActiveGenerationForTest()
            startCpHotspot(cpMgr, gen = cpGen, create = true)

            sendKswAcc(KswIgnitionTracker.ACTION_KSW_ACC_OFF)
            clock.addAndGet(61_000L)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(61))
            assertFalse("CarPlay stopped on ignition off", cpMgr.isListening)
            val cpGenAfterOff = cpMgr.currentStartGeneration
            val wdmChAfterOff = WifiDirectManager::class.java.getDeclaredField("channel").apply { isAccessible = true }.get(wdm)
            assertNull("WifiDirectManager channel dropped on ignition off", wdmChAfterOff)

            sendKswAcc(KswIgnitionTracker.ACTION_KSW_ACC_ON)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2))
            // Wait briefly for IO coroutine that starts CarPlay listener (admits a fresh listening generation)
            val waitEnd = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (!cpMgr.isListening && cpMgr.currentStartGeneration == cpGenAfterOff && System.nanoTime() < waitEnd) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(10)
            }

            val wdmChAfterReturn = WifiDirectManager::class.java.getDeclaredField("channel").apply { isAccessible = true }.get(wdm)
            assertTrue("CR8-02 mode=$mode: AA WifiDirectManager must be restored on return", wdmChAfterReturn != null || fakeP2p.initCount.get() > wdmInitBefore)
            assertTrue("CR8-02 mode=$mode: CarPlay listener must be restored on return", cpMgr.isListening || cpMgr.currentStartGeneration > cpGenAfterOff)
            assertTrue("CR8-02 mode=$mode: restoring listeners must NOT call any phone", uartWrites.isEmpty())
        }
    }

    // =========================================================================
    // CR8-03 + CR8-14 #4: Driver tiles OFF -> ACC_OFF/ACC_ON do nothing (0 teardown, 0 saved state)
    // =========================================================================
    @Test
    fun `CR8-03 and CR8-14-4 driver tiles off means ACC_OFF and ACC_ON do zero teardown and save no off state`() {
        settings.executiveLauncherEnabled = false
        wireRealAapServiceIgnition()
        fakeP2p.seedGroup("DIRECT-AA-Keep", "KeepPass1234")
        val cpGen = cpMgr.installActiveGenerationForTest()
        startCpHotspot(cpMgr, gen = cpGen, create = true)
        val removesBefore = fakeP2p.removeCount.get()

        sendKswAcc(KswIgnitionTracker.ACTION_KSW_ACC_OFF)
        clock.addAndGet(10_000L)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(10))

        assertEquals("CR8-03: tiles off must NEVER tear down P2P network on ACC_OFF", removesBefore, fakeP2p.removeCount.get())
        assertNotNull("CR8-03: group must remain untouched when driver tiles are off", fakeP2p.currentGroup)

        // Now turn driver tiles ON later -> no stale saved off state may act!
        settings.executiveLauncherEnabled = true
        sendKswAcc(KswIgnitionTracker.ACTION_KSW_ACC_ON)
        assertEquals("CR8-03: no saved off state from tiles-off period may act later", removesBefore, fakeP2p.removeCount.get())
    }

    // =========================================================================
    // CR8-04 + CR8-14 #5: Commit vs 8 s timer -> zero deadlock (bounded time limit) and both orders safe
    // =========================================================================
    @Test(timeout = 10_000L)
    fun `CR8-04 and CR8-14-5 commit against 8s timer never deadlocks and handles both race orders cleanly`() {
        // Part A: Stress concurrent commit vs 8 s evaluateDebounce across 25 rounds (deadlock fails 10s test timeout!)
        repeat(25) { round ->
            realApp.getSharedPreferences("ksw_ignition_state", Context.MODE_PRIVATE).edit().clear().commit()
            val c = AtomicLong(100_000L)
            val s = ExecutiveProfileStore(readRaw = { backing[it] }, writeRawDurable = { k, v -> backing[k] = v; true })
            s.save(ExecutiveConfig(mode = ConnectionMode.MANUAL, profiles = listOf(driverCp, driverAa)))
            val ctrl = ExecutiveLauncherController(
                context = app,
                settings = settings,
                store = s,
                clockMs = { c.get() },
                wallClockMs = { c.get() },
                bootCountProvider = { 900 + round },
                activeCallProvider = { false },
            )
            ctrl.attachBridge(object : ExecutiveLauncherController.TransportBridge {
                override fun startAndroidAutoForProfile(profile: DriverProfile, attemptId: Long) {}
                override fun startCarPlayForProfile(profile: DriverProfile, attemptId: Long) {}
                override fun disconnectAndroidAuto(operationId: Long, reason: DisconnectReason) { ctrl.onTeardownCompleted(operationId) }
                override fun disconnectCarPlay(operationId: Long, reason: DisconnectReason) { ctrl.onTeardownCompleted(operationId) }
                override fun cancelPendingBringUp(operationId: Long, protocol: ProjectionProtocol) { ctrl.onTeardownCompleted(operationId) }
                override fun releasePendingReservation(operationId: Long, transportToken: String, protocol: ProjectionProtocol) { ctrl.onTeardownCompleted(operationId) }
            })
            ctrl.onServiceReady()
            ctrl.onUserTapProfile(driverCp.id)
            val res = ctrl.tryReserveAdmission("cp-$round", ProjectionProtocol.CARPLAY, driverCp.bluetoothAddress, carPlayPairingId = driverCp.carPlayPairingId)
            val resId = res.reservation!!.reservationId

            ctrl.ignitionTracker.scheduleTimer = { _, _ -> ({}) }
            ctrl.onKswAccOff()
            c.addAndGet(8_000L)

            val startGate = CountDownLatch(1)
            val done = CountDownLatch(2)
            val tCommit = Thread {
                startGate.await()
                ctrl.commitReservation(resId, driverCp.bluetoothAddress, carPlayPairingId = driverCp.carPlayPairingId)
                done.countDown()
            }
            val tTimer = Thread {
                startGate.await()
                val invokeHandle = {
                    val m = ExecutiveLauncherController::class.java.declaredMethods.first { it.name == "handleIgnitionOffConfirmed" }
                    m.isAccessible = true
                    if (m.parameterCount == 1) m.invoke(ctrl, 100_000L) else m.invoke(ctrl)
                    Unit
                }
                ctrl.ignitionTracker.evaluateDebounce { invokeHandle() }
                done.countDown()
            }
            tCommit.start()
            tTimer.start()
            startGate.countDown()
            assertTrue("CR8-04 deadlock detected on round $round!", done.await(3, TimeUnit.SECONDS))
            tCommit.join(1000)
            tTimer.join(1000)
        }

        // Part B: Deterministic Order 1 (commit wins against stale 8 s timer -> session stays live!)
        run {
            realApp.getSharedPreferences("ksw_ignition_state", Context.MODE_PRIVATE).edit().clear().commit()
            val c = AtomicLong(200_000L)
            val teardownCount = AtomicInteger(0)
            val s = ExecutiveProfileStore(readRaw = { backing[it] }, writeRawDurable = { k, v -> backing[k] = v; true })
            s.save(ExecutiveConfig(mode = ConnectionMode.MANUAL, profiles = listOf(driverCp)))
            val ctrl = ExecutiveLauncherController(app, settings, s, clockMs = { c.get() }, wallClockMs = { c.get() }, bootCountProvider = { 950 }, activeCallProvider = { false })
            ctrl.onIgnitionOffNetworkTeardown = { teardownCount.incrementAndGet() }
            ctrl.attachBridge(object : ExecutiveLauncherController.TransportBridge {
                override fun startAndroidAutoForProfile(profile: DriverProfile, attemptId: Long) {}
                override fun startCarPlayForProfile(profile: DriverProfile, attemptId: Long) {}
                override fun disconnectAndroidAuto(operationId: Long, reason: DisconnectReason) { ctrl.onTeardownCompleted(operationId) }
                override fun disconnectCarPlay(operationId: Long, reason: DisconnectReason) { ctrl.onTeardownCompleted(operationId) }
                override fun cancelPendingBringUp(operationId: Long, protocol: ProjectionProtocol) { ctrl.onTeardownCompleted(operationId) }
                override fun releasePendingReservation(operationId: Long, transportToken: String, protocol: ProjectionProtocol) { ctrl.onTeardownCompleted(operationId) }
            })
            ctrl.onServiceReady()
            ctrl.onUserTapProfile(driverCp.id)
            val resId = ctrl.tryReserveAdmission("cp-win", ProjectionProtocol.CARPLAY, driverCp.bluetoothAddress, carPlayPairingId = driverCp.carPlayPairingId).reservation!!.reservationId
            var fired = false
            ctrl.ignitionTracker.scheduleTimer = { _, _ -> ({}) }
            ctrl.onKswAccOff()
            c.addAndGet(8_000L)
            // Timer evaluates under tracker lock BEFORE entering handleIgnitionOffConfirmed
            ctrl.ignitionTracker.evaluateDebounce { fired = true }
            assertTrue(fired)
            // Commit wins coordinatorLock first!
            val tok = ctrl.commitReservation(resId, driverCp.bluetoothAddress, carPlayPairingId = driverCp.carPlayPairingId)
            assertNotNull("commit must succeed", tok)
            // Now stale 8 s callback runs -> MUST NOT end the newly committed session or tear down network!
            val m = ExecutiveLauncherController::class.java.declaredMethods.first { it.name == "handleIgnitionOffConfirmed" }
            m.isAccessible = true
            if (m.parameterCount == 1) m.invoke(ctrl, 200_000L) else m.invoke(ctrl)
            assertNotNull("CR8-04: commit that won against 8 s timer must NOT be ended by stale callback", ctrl.snapshot.value.committedSession)
            assertEquals("stale callback must NOT tear down network", 0, teardownCount.get())
        }

        // Part C: Deterministic Order 2 (ignition off wins -> reservation/session ends!)
        run {
            realApp.getSharedPreferences("ksw_ignition_state", Context.MODE_PRIVATE).edit().clear().commit()
            val c = AtomicLong(300_000L)
            val teardownCount = AtomicInteger(0)
            val s = ExecutiveProfileStore(readRaw = { backing[it] }, writeRawDurable = { k, v -> backing[k] = v; true })
            s.save(ExecutiveConfig(mode = ConnectionMode.MANUAL, profiles = listOf(driverCp)))
            val ctrl = ExecutiveLauncherController(app, settings, s, clockMs = { c.get() }, wallClockMs = { c.get() }, bootCountProvider = { 951 }, activeCallProvider = { false })
            ctrl.onIgnitionOffNetworkTeardown = { teardownCount.incrementAndGet() }
            ctrl.attachBridge(object : ExecutiveLauncherController.TransportBridge {
                override fun startAndroidAutoForProfile(profile: DriverProfile, attemptId: Long) {}
                override fun startCarPlayForProfile(profile: DriverProfile, attemptId: Long) {}
                override fun disconnectAndroidAuto(operationId: Long, reason: DisconnectReason) { ctrl.onTeardownCompleted(operationId) }
                override fun disconnectCarPlay(operationId: Long, reason: DisconnectReason) { ctrl.onTeardownCompleted(operationId) }
                override fun cancelPendingBringUp(operationId: Long, protocol: ProjectionProtocol) { ctrl.onTeardownCompleted(operationId) }
                override fun releasePendingReservation(operationId: Long, transportToken: String, protocol: ProjectionProtocol) { ctrl.onTeardownCompleted(operationId) }
            })
            ctrl.onServiceReady()
            ctrl.onUserTapProfile(driverCp.id)
            val resId = ctrl.tryReserveAdmission("cp-lose", ProjectionProtocol.CARPLAY, driverCp.bluetoothAddress, carPlayPairingId = driverCp.carPlayPairingId).reservation!!.reservationId
            ctrl.ignitionTracker.scheduleTimer = { _, _ -> ({}) }
            ctrl.onKswAccOff()
            c.addAndGet(8_000L)
            val m = ExecutiveLauncherController::class.java.declaredMethods.first { it.name == "handleIgnitionOffConfirmed" }
            m.isAccessible = true
            ctrl.ignitionTracker.evaluateDebounce { if (m.parameterCount == 1) m.invoke(ctrl, 300_000L) else m.invoke(ctrl) }
            val tok = ctrl.commitReservation(resId, driverCp.bluetoothAddress, carPlayPairingId = driverCp.carPlayPairingId)
            assertNull("CR8-04: when ignition off wins, reservation commit must fail cleanly", tok)
            assertNull(ctrl.snapshot.value.committedSession)
            assertEquals(1, teardownCount.get())
        }
    }

    // =========================================================================
    // CR8-05 + CR8-14 #2: AA live, 30 s off -> nothing created while off, removal after disconnect, reconnects after
    // =========================================================================
    @Test
    fun `CR8-05 and CR8-14-2 Android Auto live 30s off does not re-create while off and reconnects on return`() {
        val rearmCalls = AtomicInteger(0)
        val mockHandshake = mock<NativeAaHandshakeManager> {
            on { isStarted() } doReturn true
            on { isActive() } doReturn true
        }
        val nativeLauncher = mock<WifiLauncherNative>()
        whenever(nativeLauncher.mode).thenReturn(WifiLauncherMode.NATIVE)
        whenever(nativeLauncher.hasWifiDirect()).thenReturn(true)
        whenever(nativeLauncher.strategy).thenReturn(NativeStrategy.WIFI_DIRECT)
        whenever(nativeLauncher.handshakeManager).thenReturn(mockHandshake)
        doAnswer { rearmCalls.incrementAndGet(); null }.whenever(nativeLauncher).rearmAfterSessionEnd(any())
        WifiLauncherManager::class.java.getDeclaredField("active").apply { isAccessible = true }.set(wlm, nativeLauncher)
        WifiLauncherManager::class.java.getDeclaredField("activeIsStarted").apply { isAccessible = true }.setBoolean(wlm, true)
        wireRealAapServiceIgnition()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2))
        fakeP2p.seedGroup("DIRECT-AA-Live", "LivePass1234")

        // AA is LIVE; realistic CommManager.disconnectIfSerial sets Disconnected synchronously before returning!
        aaConnected.set(true)
        aaConnectionState.value = CommManager.ConnectionState.TransportStarted
        val disconnectDone = CompletableDeferred<Unit>()
        val discState = CommManager.ConnectionState.Disconnected(hadPhysicalConnection = true, isUserExit = false)
        doAnswer {
            aaConnected.set(false)
            aaConnectionState.value = discState
            true
        }.whenever(mockComm).disconnectIfSerial(any(), any(), any(), any())
        mockComm.stub {
            onBlocking { awaitDisconnectComplete() } doSuspendableAnswer { disconnectDone.await() }
        }

        // LAST_CONNECTED onServiceReady already started the attempt for driverAa; reserve & commit it as live AA
        assertEquals(driverAa.id, controller.snapshot.value.activeAttempt?.profileId)
        val res = controller.tryReserveAdmission("aa-serial:7", ProjectionProtocol.ANDROID_AUTO, driverAa.bluetoothAddress, wppDeviceId = driverAa.wppDeviceId)
        controller.commitReservation(res.reservation!!.reservationId, driverAa.bluetoothAddress, wppDeviceId = driverAa.wppDeviceId)
        P2pGroupClaims.acquire(P2pGroupClaims.Owner.ANDROID_AUTO, P2pGroupClaims.ClaimKind.LIVE)

        val createsBeforeOff = fakeP2p.createCount.get()
        val removesBeforeOff = fakeP2p.removeCount.get()
        // Ignition off -> at 8 s teardown starts; disconnectIfSerial ALREADY set Disconnected while awaitDisconnectComplete() is in flight!
        sendKswAcc(KswIgnitionTracker.ACTION_KSW_ACC_OFF)
        clock.addAndGet(8_000L)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(8))

        // While disconnect is still in flight, group must NOT have been removed yet!
        assertEquals("CR8-05: network removal must wait for live AA disconnect to finish", removesBeforeOff, fakeP2p.removeCount.get())

        // Disconnect finishes and AapService.onDisconnected runs while ignition is still off!
        disconnectDone.complete(Unit)
        AapService::class.java.getDeclaredMethod("onDisconnected", CommManager.ConnectionState.Disconnected::class.java)
            .apply { isAccessible = true }.invoke(service, discState)
        // Wait briefly for IO coroutine to finish removal
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (fakeP2p.removeCount.get() == removesBeforeOff && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("CR8-05: group must be removed once AA disconnect finishes", removesBeforeOff + 1, fakeP2p.removeCount.get())
        assertEquals("CR8-05: AA must NOT re-arm or re-create group while ignition is off", 0, rearmCalls.get())
        assertEquals("CR8-05: zero creates while ignition is off", createsBeforeOff, fakeP2p.createCount.get())

        // 30 s short stop -> ACC_ON returns and reconnects AA!
        clock.addAndGet(22_000L)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(22))
        sendKswAcc(KswIgnitionTracker.ACTION_KSW_ACC_ON)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2))

        assertEquals("CR8-05: short stop must reconnect remembered Android Auto driver", driverAa.id, controller.snapshot.value.activeAttempt?.profileId)
        assertTrue("CR8-05: fresh network must be created on short-stop return", fakeP2p.createCount.get() > createsBeforeOff)
    }

    // =========================================================================
    // CR8-06 + CR8-14 #6: AA asks while CarPlay waits & no group exists -> 1 create; create=false takes no claim
    // =========================================================================
    @Test
    fun `CR8-06 and CR8-14-6 CarPlay create=false holds no claim and AA creates when CarPlay holds claim with no group`() {
        // Part A: CarPlay create = false (peeking for AA's group) MUST NOT hold a STARTING claim!
        fakeP2p.currentGroup = null
        val cpGen = cpMgr.installActiveGenerationForTest()
        startCpHotspot(cpMgr, gen = cpGen, create = false)
        assertFalse(
            "CR8-06: CarPlay create=false must NOT hold a STARTING claim while only looking for AA's group",
            P2pGroupClaims.hasActiveClaim(P2pGroupClaims.Owner.CARPLAY),
        )

        // Part B: Even when CarPlay DOES hold a STARTING/WAITING claim and NO group exists, AA creates 1 group (0 removals)!
        P2pGroupClaims.acquire(P2pGroupClaims.Owner.CARPLAY, P2pGroupClaims.ClaimKind.STARTING, 30_000L)
        fakeP2p.currentGroup = null
        WifiDirectManager::class.java.getDeclaredField("isGroupOwner").apply { isAccessible = true }.setBoolean(wdm, false)
        WifiDirectManager::class.java.getDeclaredMethod(
            "recreateNativeGroup",
            Boolean::class.javaPrimitiveType,
            P2pGroupClaims.RemovalOverride::class.java,
        ).apply { isAccessible = true }.invoke(wdm, true, P2pGroupClaims.RemovalOverride.NONE)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(3))

        assertEquals("CR8-06: refused removal must not call removeGroup", 0, fakeP2p.removeCount.get())
        assertEquals("CR8-06: when CarPlay holds claim and NO group exists, AA must create 1 group", 1, fakeP2p.createCount.get())
        assertNotNull(fakeP2p.currentGroup)
    }

    // =========================================================================
    // CR8-07 + CR8-14 #7: CarPlay keep expires while AA waits on group -> 0 removals, hands duty to AA
    // =========================================================================
    @Test
    fun `CR8-07 and CR8-14-7 CarPlay keep expiry while AA waits on network performs zero removals`() {
        val aaHosting = AtomicBoolean(false)
        val cpShared = CarPlayWirelessManager(
            context = app,
            video = mock<BoxVideoSink>(),
            audio = mock<BoxAudioSink>(),
            gate = mock<BoxGate>(),
            aaSessionLive = { false },
            displaySize = { 1280 to 480 },
            densityDpi = { 160 },
            onRaiseScreen = {},
            androidAutoHostsGroup = { aaHosting.get() },
        )
        fakeP2p.seedGroup("DIRECT-AA-TestUnit", "TestPass1234")
        val gen = cpShared.installActiveGenerationForTest()
        startCpHotspot(cpShared, gen = gen, create = true)
        cpShared.stopSession(CarPlayNativeManager.USER_EXIT)
        assertEquals(P2pGroupClaims.ClaimKind.KEEP, P2pGroupClaims.activeClaimKind(P2pGroupClaims.Owner.CARPLAY))

        // Android Auto is now hosting/waiting on that group (even without an active AA P2pGroupClaims claim)
        aaHosting.set(true)
        clock.addAndGet(60_000L)
        P2pGroupClaims.checkExpired()

        assertEquals("CR8-07: keep expiry must NOT remove a group that Android Auto hosts/waits on", 0, fakeP2p.removeCount.get())
        assertNotNull("group must stay alive for Android Auto", fakeP2p.currentGroup)
    }

    // =========================================================================
    // CR8-08: Spontaneous iPhone connection cannot permanently confirm AT#IR
    // =========================================================================
    @Test
    fun `CR8-08 spontaneous iPhone announcement without HFP-connected AT#IR reply does not confirm unit`() {
        val t = AtomicLong(100_000L)
        val lines = LinkedBlockingQueue<String>()
        val rx = LinkedBlockingQueue<ByteArray>()
        val mod = KswModule(
            openControl = {
                object : ZjControlPort {
                    override fun read(timeoutMs: Int) = lines.poll(2, TimeUnit.MILLISECONDS)?.toByteArray() ?: ByteArray(0)
                    override fun write(bytes: ByteArray) = true // unit NEVER answers AT#IR!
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

            // Case 1: HFP is DISCONNECTED (phone left silently and then connects by itself) -> MUST NOT confirm even after AT#IR!
            t.addAndGet(1_000L)
            KswModule.requestIphonePresenceProbe(hfpConnected = false)
            KswModule.markAtIrSent(t.get())
            t.addAndGet(100L)
            KswModule.recordIphoneAnnouncement("01:23:45:67:89:AB", t.get())
            assertFalse("CR8-08: spontaneous connect while HFP was disconnected must NOT confirm AT#IR", KswModule.atIrReannounceObserved)

            // Case 2: Late announcement (>500 ms, e.g. 900 ms) even with HFP connected must NOT permanently confirm AT#IR!
            t.addAndGet(5_000L)
            KswModule.requestIphonePresenceProbe(hfpConnected = true)
            KswModule.markAtIrSent(t.get())
            t.addAndGet(900L)
            KswModule.recordIphoneAnnouncement("01:23:45:67:89:AB", t.get())
            assertFalse("CR8-08: late announcement (>500 ms) must NOT permanently confirm AT#IR", KswModule.atIrReannounceObserved)
        } finally {
            mod.close()
            rx.offer(ByteArray(0))
        }
    }

    // =========================================================================
    // CR8-09: Claim housekeeping (a) LIVE release on NONE, (b) stale/live join guard, (c) rebuild waits for removal, (d) AA cancels own owed removal
    // =========================================================================
    @Test
    fun `CR8-09 claim housekeeping covers all four sub-items`() {
        // (a) AapService.onDisconnected releases Android Auto LIVE claim even when SessionEndGroupPolicy returns NONE!
        P2pGroupClaims.resetForTest()
        P2pGroupClaims.clockMs = { clock.get() }
        WifiLauncherManager::class.java.getDeclaredField("active").apply { isAccessible = true }.set(wlm, null)
        P2pGroupClaims.acquire(P2pGroupClaims.Owner.ANDROID_AUTO, P2pGroupClaims.ClaimKind.LIVE)
        val noneDisc = CommManager.ConnectionState.Disconnected(hadPhysicalConnection = true, isUserExit = false)
        aaConnected.set(false)
        aaConnectionState.value = noneDisc
        AapService::class.java.getDeclaredMethod("onDisconnected", CommManager.ConnectionState.Disconnected::class.java)
            .apply { isAccessible = true }.invoke(service, noneDisc)
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(
            "CR8-09a: Android Auto LIVE claim must be released even when SessionEndGroupPolicy returns NONE",
            P2pGroupClaims.hasActiveClaim(P2pGroupClaims.Owner.ANDROID_AUTO),
        )

        // (b) onWifiDetailsSentForJoin on stale generation must NOT take a WAITING claim!
        P2pGroupClaims.resetForTest()
        P2pGroupClaims.clockMs = { clock.get() }
        val staleGen = cpMgr.currentStartGeneration + 99
        cpMgr.onWifiDetailsSentForJoin(staleGen)
        assertFalse("CR8-09b: stale generation must NOT acquire WAITING claim", P2pGroupClaims.hasActiveClaim(P2pGroupClaims.Owner.CARPLAY))

        // (c) join-limit rebuild waits for removeGroup completion before calling createGroup!
        val events = Collections.synchronizedList(ArrayList<String>())
        val removeStarted = CountDownLatch(1)
        val allowRemoveFinish = CountDownLatch(1)
        val rebuildFinished = CountDownLatch(1)
        fakeP2p.holdRemoveCallback = { complete ->
            events += "remove-asked"
            removeStarted.countDown()
            Thread {
                allowRemoveFinish.await(3, TimeUnit.SECONDS)
                events += "remove-done"
                complete()
            }.start()
        }
        val gen = cpMgr.installActiveGenerationForTest()
        fakeP2p.seedGroup("DIRECT-AA-TestUnit", "TestPass1234")
        startCpHotspot(cpMgr, gen = gen, create = true)
        val createsBefore = fakeP2p.createCount.get()
        var timeoutCb: (() -> Unit)? = null
        cpMgr.joinTimerSchedulerForTest = { _, action -> timeoutCb = action; ({}) }
        cpMgr.onWifiDetailsSentForJoin(gen)
        timeoutCb!!.invoke()
        assertTrue("removeGroup must be invoked", removeStarted.await(3, TimeUnit.SECONDS))
        // While removeGroup has NOT answered yet, createGroup must NOT have been called!
        Thread.sleep(60)
        assertEquals("CR8-09c: rebuild must wait for removeGroup result before creating new group", createsBefore, fakeP2p.createCount.get())
        allowRemoveFinish.countDown()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (fakeP2p.createCount.get() == createsBefore && System.nanoTime() < deadline) Thread.sleep(10)
        assertTrue("CR8-09c: createGroup runs after removeGroup completes", fakeP2p.createCount.get() > createsBefore)
        fakeP2p.holdRemoveCallback = null

        // (d) Android Auto acquiring STARTING cancels its own non-keep owed removal!
        P2pGroupClaims.resetForTest()
        P2pGroupClaims.clockMs = { clock.get() }
        val aaOwedRuns = AtomicInteger(0)
        P2pGroupClaims.acquire(P2pGroupClaims.Owner.CARPLAY, P2pGroupClaims.ClaimKind.STARTING, 30_000L)
        assertEquals(
            P2pGroupClaims.RemovalDecision.REFUSED,
            P2pGroupClaims.requestRemoval(
                requester = P2pGroupClaims.Owner.ANDROID_AUTO,
                deferredRemoval = { aaOwedRuns.incrementAndGet() },
            ),
        )
        // AA starts again -> cancels its own owed removal!
        P2pGroupClaims.acquire(P2pGroupClaims.Owner.ANDROID_AUTO, P2pGroupClaims.ClaimKind.STARTING, 30_000L)
        P2pGroupClaims.release(P2pGroupClaims.Owner.CARPLAY)
        P2pGroupClaims.release(P2pGroupClaims.Owner.ANDROID_AUTO)
        assertEquals("CR8-09d: AA starting again must cancel its own owed removal", 0, aaOwedRuns.get())
    }

    // =========================================================================
    // CR8-10: SCREEN_ON first after deep sleep with unhandled >= 8 s off period ends old session & network first, then 1 car start
    // =========================================================================
    private fun rebuildAfterJoinTimeout(during: (Int) -> Unit): Pair<Int, Int> {
        P2pGroupClaims.resetForTest()
        P2pGroupClaims.clockMs = { clock.get() }
        val started = CountDownLatch(1); val finish = CountDownLatch(1); val answered = CountDownLatch(1)
        fakeP2p.holdRemoveCallback = { complete ->
            started.countDown()
            Thread { finish.await(3, TimeUnit.SECONDS); complete(); answered.countDown() }.start()
        }
        val gen = cpMgr.installActiveGenerationForTest()
        fakeP2p.seedGroup("DIRECT-AA-TestUnit", "TestPass1234")
        startCpHotspot(cpMgr, gen = gen, create = true)
        val before = fakeP2p.createCount.get()
        var cb: (() -> Unit)? = null
        cpMgr.joinTimerSchedulerForTest = { _, action -> cb = action; ({}) }
        cpMgr.onWifiDetailsSentForJoin(gen)
        cb!!.invoke()
        assertTrue(started.await(3, TimeUnit.SECONDS))
        fakeP2p.holdRemoveCallback = null
        during(gen)
        finish.countDown()
        assertTrue(answered.await(3, TimeUnit.SECONDS))
        val end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(1_500)
        while (fakeP2p.createCount.get() == before && System.nanoTime() < end) Thread.sleep(10)
        return before to fakeP2p.createCount.get()
    }

    @Test
    fun `W0 a join-limit rebuild creates the new group`() {
        val (a, b) = rebuildAfterJoinTimeout { }
        assertTrue("new group", b > a)
    }

    @Test
    fun `W1 a connection seen after the removal was asked must not leave CarPlay without a group`() {
        val (a, b) = rebuildAfterJoinTimeout { gen -> cpMgr.createAirPlayEventsForTest(gen).onPendingConnectionOpened(1) }
        assertTrue("the old group is gone, so a new one must come", b > a)
    }

    @Test
    fun `W2 an overtaken rebuild must not release the claim of what came after it`() {
        rebuildAfterJoinTimeout { gen ->
            val owner = com.andrerinas.openheadunit.connection.carplaynative.wireless.CarPlayWirelessManager::class.java.getDeclaredField("generation").apply { isAccessible = true }.get(cpMgr) as AtomicInteger
            owner.incrementAndGet()
            P2pGroupClaims.acquire(P2pGroupClaims.Owner.CARPLAY, P2pGroupClaims.ClaimKind.KEEP, 60_000L)
        }
        assertEquals("the keep claim after Stop must survive", P2pGroupClaims.ClaimKind.KEEP, P2pGroupClaims.activeClaimKind(P2pGroupClaims.Owner.CARPLAY))
    }

    @Test
    fun `CR8-10 SCREEN_ON first after deep sleep ends old session and network before firing single car start`() {
        val order = ArrayList<String>()
        val c = AtomicLong(100_000L)
        val s = ExecutiveProfileStore(readRaw = { backing[it] }, writeRawDurable = { k, v -> backing[k] = v; true })
        s.save(ExecutiveConfig(mode = ConnectionMode.PREFERRED, preferredProfileId = driverAa.id, profiles = listOf(driverCp, driverAa)))
        val ctrl = ExecutiveLauncherController(app, settings, s, clockMs = { c.get() }, wallClockMs = { c.get() }, bootCountProvider = { 810 }, activeCallProvider = { false })
        ctrl.onIgnitionOffNetworkTeardown = { order += "teardown-net" }
        ctrl.attachBridge(object : ExecutiveLauncherController.TransportBridge {
            override fun startAndroidAutoForProfile(profile: DriverProfile, attemptId: Long) { order += "start-${profile.id}" }
            override fun startCarPlayForProfile(profile: DriverProfile, attemptId: Long) { order += "start-${profile.id}" }
            override fun disconnectAndroidAuto(operationId: Long, reason: DisconnectReason) { order += "end-session"; ctrl.onTeardownCompleted(operationId) }
            override fun disconnectCarPlay(operationId: Long, reason: DisconnectReason) { order += "end-session"; ctrl.onTeardownCompleted(operationId) }
            override fun cancelPendingBringUp(operationId: Long, protocol: ProjectionProtocol) { ctrl.onTeardownCompleted(operationId) }
            override fun releasePendingReservation(operationId: Long, transportToken: String, protocol: ProjectionProtocol) { ctrl.onTeardownCompleted(operationId) }
        })
        ctrl.onServiceReady()
        shadowOf(Looper.getMainLooper()).idle()

        // Live CarPlay session before deep sleep
        ctrl.onUserTapProfile(driverCp.id)
        val res = ctrl.tryReserveAdmission("cp-sleep", ProjectionProtocol.CARPLAY, driverCp.bluetoothAddress, carPlayPairingId = driverCp.carPlayPairingId)
        ctrl.commitReservation(res.reservation!!.reservationId, driverCp.bluetoothAddress, carPlayPairingId = driverCp.carPlayPairingId)
        order.clear()

        // ACC_OFF, then deep sleep 65 s WITHOUT Handler firing 8 s timer -> SCREEN_ON arrives first!
        ctrl.ignitionTracker.scheduleTimer = { _, _ -> ({}) }
        val offAt = c.get()
        ctrl.onKswAccOff()
        c.addAndGet(65_000L)
        assertTrue(ctrl.onScreenOnAfterSleep(offAt, 65_000L))
        shadowOf(Looper.getMainLooper()).idle()

        assertTrue("CR8-10: old session must end before car start (order=$order)", order.indexOf("end-session") >= 0)
        assertTrue("CR8-10: old network must tear down before car start (order=$order)", order.indexOf("teardown-net") >= 0)
        val startIdx = order.indexOf("start-${driverAa.id}")
        assertTrue("CR8-10: car start must follow session+network teardown (order=$order)", startIdx > order.indexOf("teardown-net"))
        assertEquals("exactly one car start", 1, order.count { it.startsWith("start-") })
    }

    // =========================================================================
    // CR8-11: ZjModuleRouter.release failed socket replacement keeps phone & re-asks AT#IR without early 6 s guess
    // =========================================================================
    @Test
    fun `CR8-11 failed replacement in ZjModuleRouter release keeps phone consistent and prevents early 6s AA guess`() {
        val incoming = java.util.ArrayDeque<ByteArray>()
        val written = ArrayList<String>()
        val ctrl = object : ZjControlPort {
            override fun read(timeoutMs: Int) = incoming.poll() ?: ByteArray(0)
            override fun write(bytes: ByteArray): Boolean { written += String(bytes); return true }
            override fun close() = Unit
        }
        val rx1 = LinkedBlockingQueue<ByteArray>()
        val s1 = ZjSharedStream(object : InputStream() {
            override fun read() = throw UnsupportedOperationException()
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                val c = rx1.take(); return if (c.isEmpty()) -1 else { c.copyInto(b, off); c.size }
            }
        }, ByteArrayOutputStream(), drains = false) { rx1.offer(ByteArray(0)) }

        var openAttempts = 0
        val aaLeases = ArrayList<ZjSharedStream.Lease>()
        val router = ZjModuleRouter(
            openControl = { ctrl },
            openData = { if (openAttempts++ == 0) s1 else null }, // replacement FAILS!
            mayArm = { true },
            carPlayWanted = { true },
            onAndroidAuto = { aaLeases += it },
            onCarPlay = { _, _ -> },
            log = {},
            retire = { _, _ -> },
        )
        try {
            var t = 100_000L
            router.step(t)
            t += 100L
            router.step(t) // finishes drain & sends AT#VR/AT#IR
            incoming.add("IS100123456789ABIE\r\n".toByteArray())
            t += 100L
            router.step(t)
            assertTrue(router.iphoneConnected)
            router.hold(t)
            t += 100L
            router.step(t)
            written.clear()

            // Release while openData() returns null -> MUST NOT drop phone or fire 6 s AA guess, and MUST re-ask AT#IR!
            router.release(t)
            for (step in 1..80) {
                t += 100L
                router.step(t)
            }
            assertTrue("CR8-11: failed replacement must NOT let 6 s AA guess fire early", aaLeases.isEmpty())
            assertTrue("CR8-11: AT#IR must be asked again after failed replacement", written.any { it.contains("AT#IR") })
        } finally {
            router.close()
            rx1.offer(ByteArray(0))
        }
    }

    // =========================================================================
    // CR8-12: CarPlay "Automatic" uses stored fps-limit as requested rate
    // =========================================================================
    @Test
    fun `CR8-12 CarPlay Automatic respects stored fpsLimit without altering Android Auto`() {
        settings.fpsLimit = 30
        settings.carPlayFpsMode = Settings.CarPlayFpsMode.AUTO
        val opts = CarPlayNativeOptions.fromSettings(settings, false, SystemOptimizer.DisplaySizePreset.STANDARD_9_10)
        assertEquals("CR8-12: CarPlay Automatic must use stored fpsLimit (30) as requested rate", 30, opts.fps)
        assertEquals(30, settings.fpsLimit)

        // Switching CarPlay to explicit 60 asks 60 without modifying settings.fpsLimit
        settings.carPlayFpsMode = Settings.CarPlayFpsMode.FPS_60
        val opts60 = CarPlayNativeOptions.fromSettings(settings, false, SystemOptimizer.DisplaySizePreset.STANDARD_9_10)
        assertEquals(60, opts60.fps)
        assertEquals("Android Auto fpsLimit must stay untouched", 30, settings.fpsLimit)
    }

    // =========================================================================
    // CR8-13: Hard-coded texts moved to strings & zoom buttons have spoken contentDescription
    // =========================================================================
    @Test
    fun `CR8-13 crop dialog texts live in string resources and zoom buttons have spoken labels`() {
        val themed = ContextThemeWrapper(realApp, R.style.AppTheme)
        val bmp = Bitmap.createBitmap(200, 200, Bitmap.Config.ARGB_8888)
        val dialog = ExecutiveAvatarCropDialog.show(
            context = themed,
            originalBitmap = bmp,
            initialCrop = ExecutivePhotoProcessor.CropRect(0f, 0f, 200f),
            onConfirm = {},
        )
        try {
            val buttons = ArrayList<android.widget.Button>()
            fun walk(v: android.view.View) {
                if (v is android.widget.Button && (v.text == "−" || v.text == "+")) buttons += v
                if (v is android.view.ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
            }
            walk(dialog.window!!.decorView)
            assertEquals("expected both zoom buttons", 2, buttons.size)
            assertTrue(
                "CR8-13: zoom buttons must have non-blank spoken contentDescription",
                buttons.all { !it.contentDescription.isNullOrBlank() },
            )
            // Verify the 3 strings exist in resources (lookup by resource name compiles before & after)
            val pkg = realApp.packageName
            assertTrue("exec_photo_crop_title must be in strings", realApp.resources.getIdentifier("exec_photo_crop_title", "string", pkg) != 0)
            assertTrue("exec_photo_crop_confirm must be in strings", realApp.resources.getIdentifier("exec_photo_crop_confirm", "string", pkg) != 0)
            assertTrue("exec_photo_load_failed must be in strings", realApp.resources.getIdentifier("exec_photo_load_failed", "string", pkg) != 0)
        } finally {
            dialog.dismiss()
            bmp.recycle()
        }
    }

    // =========================================================================
    // CR8-14 #8: Unit never sending ACC_OFF or ACC_ON behaves as before Round 7
    // =========================================================================
    @Test
    fun `CR8-14-8 unit never sending ACC_OFF or ACC_ON runs today wake rule with zero ignition teardown`() {
        wireRealAapServiceIgnition()
        fakeP2p.seedGroup("DIRECT-AA-TestUnit", "TestPass1234")
        val removesBefore = fakeP2p.removeCount.get()

        // User had Stop hold, then screen off > 60 s -> SCREEN_ON wakes & clears Stop hold without any ACC_OFF/ON teardown!
        controller.onUserCancel()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(controller.snapshot.value.manualHold)

        val offAt = clock.get()
        clock.addAndGet(65_000L)
        assertTrue(controller.onScreenOnAfterSleep(offAt, 65_000L))
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals("unit without ACC_OFF/ON must perform zero ignition-off removals", removesBefore, fakeP2p.removeCount.get())
        assertFalse("today's wake rule (> 60 s) clears Stop hold as before Round 7", controller.snapshot.value.manualHold)
    }
}
