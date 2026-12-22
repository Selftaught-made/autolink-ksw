// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.executive

import android.app.Application
import android.content.Context
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.andrerinas.openheadunit.App
import com.andrerinas.openheadunit.AppComponent
import com.andrerinas.openheadunit.R
import com.andrerinas.openheadunit.aap.AapService
import com.andrerinas.openheadunit.connection.CommManager
import com.andrerinas.openheadunit.connection.ConnectionArbiter
import com.andrerinas.openheadunit.connection.wifi.modes.WifiLauncherNative
import com.andrerinas.openheadunit.connection.wifi.modes.nativeaa.ExternalModuleCarrier
import com.andrerinas.openheadunit.connection.wifi.modes.nativeaa.NativeAaHandshakeManager
import com.andrerinas.openheadunit.connection.wifi.modes.nativeaa.NativeStrategy
import com.andrerinas.openheadunit.main.MainActivity
import com.andrerinas.openheadunit.utils.AppLog
import com.andrerinas.openheadunit.utils.Settings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.AdditionalAnswers
import org.mockito.Mockito.mock as javaMock
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.io.path.createTempDirectory

/**
 * Deterministic regression tests for Executive state, arbitration, persistence, navigation, layout, and strings:
 * - Finding 06 (P1): Async config persistence failure reconciles config without clobbering newer live
 *   runtime ownership (attempts, manualHold), and explicitly tears down attempts whose profile rolled back.
 * - Finding 07 (P1): CarPlay arbitration pause fences wakes until exact owner releases via ConnectionArbiter,
 *   resumes once when allowed, never overrides explicit user cancel, and generation-fences manualPokeInFlight.
 * - Finding 13 (P2): MainActivity.syncExecutiveLauncherDestination reconciles restored homeFragment <->
 *   executiveLauncherFragment irrespective of graph.startDestination while preserving nested Settings.
 * - Finding 14 (P2): upsertProfileDurable / removeProfileDurable report result only after durable commit,
 *   and deletePhotoIfUnreferenced protects queued/durable photos.
 * - Finding 21 (P3): Full measured/laid-out Executive launcher at 1920x720@240dpi (1280x480dp) with
 *   1.0x and 1.3x font scale + 24dp system bar inset + paging buttons has zero status-text clipping.
 * - Finding 22 (P3): Dynamic Executive boot warning strings live in localized string resources.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [29])
class AuditRemediationExecutiveAndUiTest {

    private val app: Application = RuntimeEnvironment.getApplication()
    private val previousLogger = AppLog.LOGGER

    @Before
    fun setUp() {
        AppLog.LOGGER = object : AppLog.Logger {
            override fun println(priority: Int, tag: String, msg: String) = Unit
        }
        ConnectionArbiter.reset()
    }

    @After
    fun tearDown() {
        ConnectionArbiter.reset()
        AppLog.LOGGER = previousLogger
    }

    // -------------------------------------------------------------------------
    // Finding 06 (P1): Async rollback preserves newer live runtime ownership
    // -------------------------------------------------------------------------

    @Test
    fun `F06 failed async config persist preserves newer activeAttempt and tears down attempt on invalidated new profile`() {
        val backing = HashMap<String, String>()
        val writerEntered = CountDownLatch(1)
        val releaseWriter = CountDownLatch(1)
        val allowWrite = AtomicBoolean(true)
        val blockNextWrite = AtomicBoolean(false)
        val exec = Executors.newSingleThreadExecutor { r -> Thread(r, "test-f06-writer").apply { isDaemon = true } }
        val store = ExecutiveProfileStore(
            readRaw = { backing[it] },
            writeRawDurable = { k, v ->
                if (blockNextWrite.compareAndSet(true, false)) {
                    writerEntered.countDown()
                    releaseWriter.await(3, TimeUnit.SECONDS)
                }
                if (!allowWrite.get()) false else {
                    backing[k] = v
                    true
                }
            },
            persistExecutor = exec,
        )
        val profileA = DriverProfile(
            id = "p-a",
            driverName = "Driver A",
            deviceLabel = "Android Auto",
            protocol = ProjectionProtocol.ANDROID_AUTO,
            bluetoothAddress = "02:AA:00:00:00:01",
            enrollmentState = EnrollmentState.ENROLLED,
        )
        store.upsertProfile(profileA)

        val settings = Settings(app).apply { executiveLauncherEnabled = true }
        val started = CopyOnWriteArrayList<Long>()
        val tornDownOps = CopyOnWriteArrayList<Long>()
        val fakeClock = AtomicLong(10_000L)
        val controller = ExecutiveLauncherController(
            context = app,
            settings = settings,
            store = store,
            clockMs = { fakeClock.get() },
            wallClockMs = { 1_700_000_000_000L },
            bootCountProvider = { 1 },
            activeCallProvider = { false },
        )
        val bridge = object : ExecutiveLauncherController.TransportBridge {
            override fun startAndroidAutoForProfile(profile: DriverProfile, attemptId: Long) {
                started += attemptId
            }
            override fun startCarPlayForProfile(profile: DriverProfile, attemptId: Long) = Unit
            override fun cancelPendingBringUp(operationId: Long, protocol: ProjectionProtocol) {
                tornDownOps += operationId
                controller.onTeardownCompleted(operationId)
            }
            override fun releasePendingReservation(operationId: Long, transportToken: String, protocol: ProjectionProtocol) = Unit
            override fun disconnectAndroidAuto(operationId: Long, reason: DisconnectReason) = Unit
            override fun disconnectCarPlay(operationId: Long, reason: DisconnectReason) = Unit
        }
        controller.attachBridge(bridge)

        try {
            // Case 1: Save connection settings while writer is blocked, then tap profile A -> StartConnect fires -> commit fails!
            blockNextWrite.set(true)
            allowWrite.set(false)
            controller.saveConnectionSettings(ConnectionMode.PREFERRED, profileA.id)
            assertTrue("blocked writer must have entered commit", writerEntered.await(2, TimeUnit.SECONDS))

            // While config persist is stalled, user taps profile A!
            controller.onUserTapProfile(profileA.id)
            assertEquals("StartConnect must fire for profile A", 1, started.size)
            val attemptIdA = controller.snapshot.value.activeAttempt?.attemptId
            assertNotNull("activeAttempt must be present before commit fails", attemptIdA)

            // Now fail the stalled config write.
            releaseWriter.countDown()
            assertTrue(store.awaitPersistenceIdle(2_000L))

            // Mode rolls back to LAST_CONNECTED, while profile A's live activeAttempt is PRESERVED (never orphaned)!
            assertEquals(ConnectionMode.LAST_CONNECTED, controller.snapshot.value.mode)
            assertEquals(
                "live activeAttempt for existing profile A must survive failed settings write",
                attemptIdA,
                controller.snapshot.value.activeAttempt?.attemptId,
            )
            assertTrue("existing profile A attempt must NOT be spuriously torn down", tornDownOps.isEmpty())

            // Cancel attempt A cleanly (manualHold = true).
            allowWrite.set(true)
            controller.onUserCancel()
            assertTrue(store.awaitPersistenceIdle(2_000L))
            assertTrue(controller.snapshot.value.manualHold)

            // Case 2: Create a brand-new profile C whose upsert commit fails AFTER tapping C -> MUST emit TearDownAttempt!
            val writer2Entered = CountDownLatch(1)
            val releaseWriter2 = CountDownLatch(1)
            val profileC = DriverProfile(
                id = "p-c",
                driverName = "Guest",
                deviceLabel = "Android Auto",
                protocol = ProjectionProtocol.ANDROID_AUTO,
                bluetoothAddress = "02:66:77:88:99:AA",
                enrollmentState = EnrollmentState.ENROLLED,
            )
            val exec2 = Executors.newSingleThreadExecutor { r -> Thread(r, "test-f06-writer2").apply { isDaemon = true } }
            val store2 = ExecutiveProfileStore(
                readRaw = { backing[it] },
                writeRawDurable = { _, _ ->
                    writer2Entered.countDown()
                    releaseWriter2.await(3, TimeUnit.SECONDS)
                    false
                },
                persistExecutor = exec2,
            )
            val tornDown2 = CopyOnWriteArrayList<Long>()
            val ctrl2 = ExecutiveLauncherController(
                context = app,
                settings = settings,
                store = store2,
                clockMs = { fakeClock.get() },
                wallClockMs = { 1_700_000_000_000L },
                bootCountProvider = { 1 },
                activeCallProvider = { false },
            )
            ctrl2.attachBridge(object : ExecutiveLauncherController.TransportBridge {
                override fun startAndroidAutoForProfile(profile: DriverProfile, attemptId: Long) = Unit
                override fun startCarPlayForProfile(profile: DriverProfile, attemptId: Long) = Unit
                override fun cancelPendingBringUp(operationId: Long, protocol: ProjectionProtocol) {
                    tornDown2 += operationId
                    ctrl2.onTeardownCompleted(operationId)
                }
                override fun releasePendingReservation(operationId: Long, transportToken: String, protocol: ProjectionProtocol) = Unit
                override fun disconnectAndroidAuto(operationId: Long, reason: DisconnectReason) = Unit
                override fun disconnectCarPlay(operationId: Long, reason: DisconnectReason) = Unit
            })
            try {
                ctrl2.upsertProfile(profileC)
                assertTrue(writer2Entered.await(2, TimeUnit.SECONDS))
                ctrl2.onUserTapProfile(profileC.id)
                val attemptIdC = ctrl2.snapshot.value.activeAttempt?.attemptId
                assertNotNull(attemptIdC)

                releaseWriter2.countDown()
                assertTrue(store2.awaitPersistenceIdle(2_000L))

                assertNull("invalidated profile C must be rolled back", ctrl2.snapshot.value.tiles.firstOrNull { it.profile.id == profileC.id })
                assertEquals("attempt on rolled-back profile C must be explicitly torn down once", 1, tornDown2.size)
                assertNull(ctrl2.snapshot.value.activeAttempt)
            } finally {
                releaseWriter2.countDown()
                exec2.shutdownNow()
            }
        } finally {
            releaseWriter.countDown()
            exec.shutdownNow()
        }
    }

    // -------------------------------------------------------------------------
    // Finding 07 (P1): Owner-scoped CarPlay arbitration pause fence & resume
    // -------------------------------------------------------------------------

    @Test
    fun `F07 arbitration pause fences wakes until exact CarPlay owner ends and preserves explicit user cancel`() {
        val mockApp = javaMock(App::class.java, AdditionalAnswers.delegatesTo<Any>(app))
        doReturn(mockApp).whenever(mockApp).applicationContext
        val settings = Settings(app)
        val commManager = mock<CommManager> {
            on { isConnected } doReturn false
            on { connectionState } doReturn MutableStateFlow<CommManager.ConnectionState>(
                CommManager.ConnectionState.Disconnected(),
            )
        }
        val component = mock<AppComponent> {
            on { this.settings } doReturn settings
            on { this.commManager } doReturn commManager
        }
        App::class.java.getDeclaredField("component\$delegate").apply {
            isAccessible = true
            set(mockApp, lazyOf(component))
        }
        val service = javaMock(AapService::class.java, AdditionalAnswers.delegatesTo<Any>(app))
        doReturn(mockApp).whenever(service).applicationContext
        doReturn(false).whenever(service).userExitedAA
        val launcher = mock<WifiLauncherNative> {
            on { strategy } doReturn NativeStrategy.WIFI_DIRECT
            on { isWirelessServerListening() } doReturn true
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val manager = NativeAaHandshakeManager(service, launcher, scope).apply {
            setRunningForTest(true)
        }
        val wakeRequests = AtomicInteger(0)
        val fakeCarrier = object : ExternalModuleCarrier {
            override val sendsWake: Boolean = true
            override fun requestWake(userAsked: Boolean) { wakeRequests.incrementAndGet() }
            override fun close() = Unit
        }
        NativeAaHandshakeManager::class.java.getDeclaredField("moduleCarrier").apply {
            isAccessible = true
            set(manager, fakeCarrier)
        }

        val resumedOwners = CopyOnWriteArrayList<String>()
        ConnectionArbiter.actions = object : ConnectionArbiter.Actions {
            override fun preempt(loser: ConnectionArbiter.Claim) = Unit
            override fun standDownWireless(by: ConnectionArbiter.Claim): Boolean {
                manager.pausePokeForArbiter(by.what)
                return false // preserve shared Wi-Fi Direct group!
            }
            override fun giveBack(wireless: Boolean, usb: Boolean) = Unit
            override fun resumeWirelessAfterStandDown(owner: String) {
                resumedOwners += owner
                manager.resumePokeFromArbiter(owner, allowTrigger = true)
            }
            override fun schedule(delayMs: Long, block: () -> Unit) = Unit
        }

        try {
            // 1. Wireless CarPlay claims box session -> pauses AA without user cancel and keeps group up.
            assertTrue(ConnectionArbiter.beginBoxSession("wireless CarPlay", aaSessionLive = false))
            assertTrue("arbitration pause fence must be installed", manager.isPausedForArbiter())
            assertFalse("wakesPhone must be false while arbitration pause stands", manager.wakesPhone())
            assertFalse("pausePokeForArbiter must NOT set isSelectionCanceled", manager.isSelectionCanceled)

            // Credential redelivery / ResumePoke during CarPlay MUST NOT invoke requestWake().
            manager.triggerPoke()
            assertEquals("zero wake requests allowed while CarPlay claim stands", 0, wakeRequests.get())

            // Wrong owner release must be ignored.
            manager.resumePokeFromArbiter("other owner", allowTrigger = true)
            assertTrue("wrong owner must not lift pause fence", manager.isPausedForArbiter())
            assertEquals(0, wakeRequests.get())

            // Ending CarPlay session releases the matching owner and resumes AA wake ONCE!
            ConnectionArbiter.endBoxSession()
            assertEquals(listOf("wireless CarPlay"), resumedOwners)
            assertFalse("pause fence must be cleared on matching end", manager.isPausedForArbiter())
            assertTrue("wakesPhone must restore after CarPlay ends", manager.wakesPhone())
            assertEquals("recorded wake obligation must resume once", 1, wakeRequests.get())

            // 2. Explicit user cancel BEFORE CarPlay -> CarPlay pause+resume must preserve cancel and NOT wake!
            manager.cancelPoke()
            assertTrue(manager.isSelectionCanceled)
            assertTrue(ConnectionArbiter.beginBoxSession("wireless CarPlay", aaSessionLive = false))
            manager.triggerPoke()
            ConnectionArbiter.endBoxSession()
            assertTrue("explicit user cancel must survive CarPlay cycle", manager.isSelectionCanceled)
            assertEquals("must NOT resume wake after explicit user cancel", 1, wakeRequests.get())
        } finally {
            manager.stop()
            scope.cancel()
        }
    }

    // -------------------------------------------------------------------------
    // Finding 14 (P2): Durable editor persistence & queued-photo deletion safety
    // -------------------------------------------------------------------------

    @Test
    fun `F14 upsertProfileDurable waits for commit result and deletePhotoIfUnreferenced protects queued and durable photos`() {
        val backing = HashMap<String, String>()
        val photoDir = createTempDirectory("f14_photos").toFile()
        val writerEntered = CountDownLatch(1)
        val releaseWriter = CountDownLatch(1)
        val allowWrite = AtomicBoolean(true)
        val blockWrite = AtomicBoolean(false)
        val exec = Executors.newSingleThreadExecutor { r -> Thread(r, "test-f14-writer").apply { isDaemon = true } }
        try {
            val oldPhoto = File(photoDir, "avatar_old.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }
            val newPhoto = File(photoDir, "avatar_new.jpg").apply { writeBytes(byteArrayOf(4, 5, 6)) }
            val store = ExecutiveProfileStore(
                readRaw = { backing[it] },
                writeRawDurable = { k, v ->
                    if (blockWrite.compareAndSet(true, false)) {
                        writerEntered.countDown()
                        releaseWriter.await(3, TimeUnit.SECONDS)
                    }
                    if (!allowWrite.get()) false else {
                        backing[k] = v
                        true
                    }
                },
                photoDirProvider = { photoDir },
                persistExecutor = exec,
            )
            val base = DriverProfile(
                id = "p-1",
                driverName = "Driver B",
                deviceLabel = "CarPlay",
                protocol = ProjectionProtocol.CARPLAY,
                bluetoothAddress = "02:DD:00:00:00:03",
                photoFileName = "avatar_old.jpg",
            )
            store.upsertProfile(base)

            val settings = Settings(app).apply { executiveLauncherEnabled = true }
            val controller = ExecutiveLauncherController(
                context = app,
                settings = settings,
                store = store,
                activeCallProvider = { false },
            )

            // Block commit of avatar change to avatar_new.jpg, then fail it!
            blockWrite.set(true)
            allowWrite.set(false)
            val callbackLatch = CountDownLatch(1)
            val callbackResult = AtomicReference<Result<ExecutiveConfig>?>(null)
            controller.upsertProfileDurable(base.copy(photoFileName = "avatar_new.jpg")) { res ->
                callbackResult.set(res)
                callbackLatch.countDown()
            }
            assertTrue(writerEntered.await(2, TimeUnit.SECONDS))
            // Callback must NOT have fired before commit finished!
            assertEquals("editor callback must wait for durable writer result", 1L, callbackLatch.count)
            // Concurrent cleanup attempt while write is queued must protect BOTH old durable photo AND queued new photo!
            store.deletePhotoIfUnreferenced("avatar_old.jpg")
            store.deletePhotoIfUnreferenced("avatar_new.jpg")
            assertTrue("durable old photo must stay protected while write is queued", oldPhoto.exists())
            assertTrue("queued new photo must stay protected while write is queued", newPhoto.exists())

            // Fail commit -> callback receives failure, old photo survives, and abandoning draft cleans orphan newPhoto!
            releaseWriter.countDown()
            assertTrue("editor callback must fire after durable commit finishes", callbackLatch.await(2, TimeUnit.SECONDS))
            assertTrue("durable failure must be reported to editor", callbackResult.get()?.isFailure == true)
            assertTrue("old durable avatar must survive commit failure", oldPhoto.exists())
            store.deletePhotoIfUnreferenced("avatar_new.jpg")
            assertFalse("abandoned unreferenced draft avatar must clean up safely after rollback", newPhoto.exists())
        } finally {
            releaseWriter.countDown()
            exec.shutdownNow()
            photoDir.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // Finding 13 (P2): Restored wrong home destination reconciles regardless of graph.startDestination
    // -------------------------------------------------------------------------

    class F13HostActivity : androidx.appcompat.app.AppCompatActivity() {
        override fun getApplicationContext(): android.content.Context = overrideApp ?: super.getApplicationContext()
        companion object {
            @JvmStatic var overrideApp: android.content.Context? = null
        }
    }

    @Test
    fun `F13 syncExecutiveLauncherDestination reconciles restored home root after Executive flag flip in both directions`() {
        val settings = Settings(app)
        val origFlag = settings.executiveLauncherEnabled
        val mockApp = javaMock(App::class.java, AdditionalAnswers.delegatesTo<Any>(app))
        doReturn(mockApp).whenever(mockApp).applicationContext
        val commManager = mock<CommManager> {
            on { isConnected } doReturn false
            on { connectionState } doReturn MutableStateFlow<CommManager.ConnectionState>(
                CommManager.ConnectionState.Disconnected(),
            )
        }
        val execCtrl = ExecutiveLauncherController(context = app, settings = settings)
        val component = mock<AppComponent> {
            on { this.settings } doReturn settings
            on { this.commManager } doReturn commManager
            on { this.executiveLauncher } doReturn execCtrl
        }
        App::class.java.getDeclaredField("component\$delegate").apply {
            isAccessible = true
            set(mockApp, lazyOf(component))
        }
        F13HostActivity.overrideApp = mockApp
        val hostAc = Robolectric.buildActivity(F13HostActivity::class.java)
        hostAc.get().setTheme(R.style.AppTheme)
        val host = hostAc.setup().get()
        try {
            val container = androidx.fragment.app.FragmentContainerView(host).apply { id = R.id.main_content }
            host.setContentView(container)
            val navHost = androidx.navigation.fragment.NavHostFragment()
            host.supportFragmentManager.beginTransaction()
                .replace(R.id.main_content, navHost)
                .setPrimaryNavigationFragment(navHost)
                .commitNow()
            val nav = navHost.navController
            val navGraphNav = nav.navigatorProvider.getNavigator(androidx.navigation.NavGraphNavigator::class.java)
            val fragNav = nav.navigatorProvider.getNavigator(androidx.navigation.fragment.FragmentNavigator::class.java)
            fun graphWithStart(startId: Int) = androidx.navigation.NavGraph(navGraphNav).apply {
                id = R.id.nav_graph
                addDestination(fragNav.createDestination().apply {
                    id = R.id.homeFragment
                    className = androidx.fragment.app.Fragment::class.java.name
                })
                addDestination(fragNav.createDestination().apply {
                    id = R.id.executiveLauncherFragment
                    className = androidx.fragment.app.Fragment::class.java.name
                })
                addDestination(fragNav.createDestination().apply {
                    id = R.id.settingsFragment
                    className = androidx.fragment.app.Fragment::class.java.name
                })
                setStartDestination(startId)
            }

            val fakeMain = Robolectric.buildActivity(MainActivity::class.java).get()
            androidx.fragment.app.FragmentActivity::class.java.getDeclaredField("mFragments").apply {
                isAccessible = true
                set(fakeMain, get(host))
            }

            // Case 1: Flag ON, graph.startDestination is ALREADY executiveLauncherFragment, but restored destination is homeFragment!
            settings.executiveLauncherEnabled = true
            nav.graph = graphWithStart(R.id.executiveLauncherFragment)
            nav.navigate(R.id.homeFragment)
            assertEquals(R.id.homeFragment, nav.currentDestination?.id)
            fakeMain.syncExecutiveLauncherDestination(nav, R.id.homeFragment)
            shadowOf(host.mainLooper).idle()
            assertEquals(
                "restored homeFragment under flag=ON must reconcile to executiveLauncherFragment even when graph start matches",
                R.id.executiveLauncherFragment,
                nav.currentDestination?.id,
            )

            // Case 2: Flag OFF, graph.startDestination is ALREADY homeFragment, but restored destination is executiveLauncherFragment!
            settings.executiveLauncherEnabled = false
            nav.graph = graphWithStart(R.id.homeFragment)
            nav.navigate(R.id.executiveLauncherFragment)
            assertEquals(R.id.executiveLauncherFragment, nav.currentDestination?.id)
            fakeMain.syncExecutiveLauncherDestination(nav, R.id.executiveLauncherFragment)
            shadowOf(host.mainLooper).idle()
            assertEquals(
                "restored executiveLauncherFragment under flag=OFF must reconcile to homeFragment even when graph start matches",
                R.id.homeFragment,
                nav.currentDestination?.id,
            )

            // Case 3: Nested Settings destination must NOT be clobbered while on Settings.
            nav.graph = graphWithStart(R.id.homeFragment)
            nav.navigate(R.id.settingsFragment)
            shadowOf(host.mainLooper).idle()
            assertEquals(R.id.settingsFragment, nav.currentDestination?.id)
            settings.executiveLauncherEnabled = true
            fakeMain.syncExecutiveLauncherDestination(nav, R.id.settingsFragment)
            shadowOf(host.mainLooper).idle()
            assertEquals("nested Settings destination must stay intact until returning to root", R.id.settingsFragment, nav.currentDestination?.id)
        } finally {
            settings.executiveLauncherEnabled = origFlag
            if (!host.isDestroyed) hostAc.pause().stop().destroy()
            F13HostActivity.overrideApp = null
        }
    }

    // -------------------------------------------------------------------------
    // Finding 21 (P3): Measured 1920x720@240dpi (1280x480dp) tile layout bounds (zero clipping)
    // -------------------------------------------------------------------------

    @Test
    @Config(qualifiers = "w1280dp-h480dp-hdpi")
    fun `F21 measured Executive launcher at 1920x720 240dpi fits status label inside tile clip at 1_0x and 1_3x font scale`() {
        app.setTheme(R.style.AppTheme)
        val density = app.resources.displayMetrics.density
        val widthPx = (1280 * density).toInt()
        val heightPx = (480 * density).toInt()

        fun measureLauncher(insetTopDp: Int, fontScale: Float, showPaging: Boolean): Triple<Int, Int, String> {
            val dm = app.resources.displayMetrics
            val origScaled = dm.scaledDensity
            dm.scaledDensity = dm.density * fontScale
            try {
                val root = LayoutInflater.from(app).inflate(R.layout.fragment_executive_launcher, null) as FrameLayout
                if (insetTopDp > 0) {
                    root.setPadding(
                        root.paddingLeft,
                        root.paddingTop + (insetTopDp * density).toInt(),
                        root.paddingRight,
                        root.paddingBottom,
                    )
                }
                if (showPaging) {
                    root.findViewById<View>(R.id.exec_btn_prev_page).visibility = View.VISIBLE
                    root.findViewById<View>(R.id.exec_btn_next_page).visibility = View.VISIBLE
                    root.findViewById<TextView>(R.id.exec_page_indicator).text = "Page 1 / 2"
                }
                val tilesRow = root.findViewById<LinearLayout>(R.id.exec_tiles_row)
                val inflater = LayoutInflater.from(app)
                repeat(2) { idx ->
                    val card = inflater.inflate(R.layout.item_executive_profile_tile, tilesRow, false) as FrameLayout
                    card.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
                    card.findViewById<TextView>(R.id.exec_tile_driver_name).text =
                        if (idx == 0) "Driver A Longdrivername" else "Driver B"
                    card.findViewById<TextView>(R.id.exec_tile_device_label).text =
                        if (idx == 0) "Android Phone Wireless Android Auto" else "iPhone 16 Pro CarPlay"
                    card.findViewById<TextView>(R.id.exec_tile_status_text).text =
                        if (idx == 0) "Tap to connect · Pending enrollment" else "Ready · Enrolled"
                    tilesRow.addView(card)
                }
                val wSpec = View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY)
                val hSpec = View.MeasureSpec.makeMeasureSpec(heightPx, View.MeasureSpec.EXACTLY)
                root.measure(wSpec, hSpec)
                root.layout(0, 0, widthPx, heightPx)

                // Run ExecutiveLauncherFragment's production compaction guard (as OnLayoutChangeListener does
                // until settled, capped at 3 passes) and re-measure if adjusted.
                val firstTile = tilesRow.getChildAt(0) as FrameLayout
                val contentCol = firstTile.getChildAt(0) as LinearLayout
                val avatarRing = contentCol.getChildAt(0)
                val statusRow = contentCol.getChildAt(contentCol.childCount - 1)
                fun childSummary() = (0 until contentCol.childCount).joinToString(",") { i ->
                    val c = contentCol.getChildAt(i)
                    val mt = (c.layoutParams as? ViewGroup.MarginLayoutParams)?.topMargin ?: 0
                    "c$i[${c.top}..${c.bottom} h=${c.height} mt=$mt]"
                }
                val beforeDiag = "before(colH=${contentCol.height},pad=${contentCol.paddingTop}/${contentCol.paddingBottom},${childSummary()})"
                var passes = 0
                while (passes < 3 && ExecutiveLauncherFragment.compactTileIfOverflowing(firstTile)) {
                    passes++
                    root.measure(wSpec, hSpec)
                    root.layout(0, 0, widthPx, heightPx)
                }
                val afterDiag = "passes=$passes after(colH=${contentCol.height},pad=${contentCol.paddingTop}/${contentCol.paddingBottom},avLp=${avatarRing.layoutParams.height},${childSummary()})"
                val finalVisibleBottom = contentCol.height - contentCol.paddingBottom
                return Triple(statusRow.bottom, finalVisibleBottom, "$beforeDiag -> $afterDiag")
            } finally {
                dm.scaledDensity = origScaled
            }
        }

        val (statusBottomNormal, clipBottomNormal, diagNormal) = measureLauncher(insetTopDp = 0, fontScale = 1.0f, showPaging = false)
        assertTrue(
            "1.0x font scale status row ($statusBottomNormal) must fit inside visible tile bottom ($clipBottomNormal) [$diagNormal]",
            statusBottomNormal <= clipBottomNormal,
        )

        val (statusBottomLarge, clipBottomLarge, diagLarge) = measureLauncher(insetTopDp = 24, fontScale = 1.3f, showPaging = true)
        assertTrue(
            "1.3x font scale + 24dp inset + paging status row ($statusBottomLarge) must fit inside visible tile bottom ($clipBottomLarge) [$diagLarge]",
            statusBottomLarge <= clipBottomLarge,
        )
    }

    // -------------------------------------------------------------------------
    // Finding 22 (P3): Localized Executive boot warning string resources
    // -------------------------------------------------------------------------

    @Test
    fun `F22 dynamic Executive boot warning descriptions resolve from string resources`() {
        val bgWarning = app.getString(R.string.executive_launcher_setting_active_bg_boot_warning)
        val activeDesc = app.getString(R.string.executive_launcher_setting_active_desc)
        assertTrue(bgWarning.isNotBlank())
        assertTrue(activeDesc.isNotBlank())
        assertTrue("background boot warning must mention Wait in the background", "Wait in the background" in bgWarning)
        assertTrue("active description must mention Executive Connection Settings", "Executive Connection Settings" in activeDesc)
    }
}
