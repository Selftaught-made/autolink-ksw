// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.executive

import android.app.Application
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.view.KeyEvent
import android.widget.LinearLayout
import androidx.appcompat.app.AppCompatActivity
import androidx.fragment.app.FragmentContainerView
import com.andrerinas.openheadunit.App
import com.andrerinas.openheadunit.AppComponent
import com.andrerinas.openheadunit.R
import com.andrerinas.openheadunit.connection.carplaynative.CarPlayNativeInfo
import com.andrerinas.openheadunit.connection.carplaynative.CarPlayNativeOptions
import com.andrerinas.openheadunit.connection.carplaynative.CarPlayNativeProduct
import com.andrerinas.openheadunit.connection.carplaynative.airplay.InfoPlist
import com.andrerinas.openheadunit.connection.carplaynative.codec.BinaryPlist
import com.andrerinas.openheadunit.connection.carplaynative.codec.PlistValue
import com.andrerinas.openheadunit.utils.Settings
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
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
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import java.io.File
import java.time.Duration
import kotlin.io.path.createTempDirectory

/**
 * CR7-15 tests:
 * - FocusMaskDrawable strips state_focused only while hidden (never calls clearFocus())
 * - After 8 s idle, focus highlight hides visually while keeping exact focused view/index
 * - First press (DOWN, repeat DOWN, UP) on hidden highlight restores highlight & connects NOBODY;
 *   second press connects; first turn restores highlight at same index; unrelated keys pass through
 * - Touch click acts immediately while focus highlight is hidden
 * - Accessibility service ON never hides highlight; onPause cancels timer
 * - CarPlay primaryInputTouch is OFF by default, default /info is byte-for-byte identical,
 *   and enabling it sends primaryInputDevice=1 while keeping knob features declared.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [Build.VERSION_CODES.Q])
class Cr715IdriveHighlightAndTouchTest {

    internal class TestHostActivity : AppCompatActivity() {
        override fun getApplicationContext(): Context = testApp ?: super.getApplicationContext()

        override fun onCreate(savedInstanceState: Bundle?) {
            setTheme(R.style.AppTheme)
            super.onCreate(savedInstanceState)
            val container = FragmentContainerView(this).apply { id = CONTAINER_ID }
            setContentView(container)
            if (savedInstanceState == null) {
                supportFragmentManager.beginTransaction()
                    .replace(CONTAINER_ID, ExecutiveLauncherFragment(), FRAGMENT_TAG)
                    .commitNow()
            }
        }

        companion object {
            const val CONTAINER_ID = 0x55443399
            const val FRAGMENT_TAG = "exec_cr715"
            var testApp: App? = null
        }
    }

    private lateinit var realApp: Application
    private lateinit var app: App
    private lateinit var settings: Settings
    private lateinit var store: ExecutiveProfileStore
    private lateinit var controller: ExecutiveLauncherController
    private lateinit var photoDir: File
    private var activityController: ActivityController<TestHostActivity>? = null
    private val backing = mutableMapOf<String, String>()
    private val startedProfiles = mutableListOf<String>()

    private val driverA = DriverProfile(
        id = "driver-a",
        driverName = "Alex",
        deviceLabel = "Android Phone",
        protocol = ProjectionProtocol.ANDROID_AUTO,
        bluetoothAddress = "02:11:22:33:44:55",
        wppDeviceId = "wpp-a",
        sortOrder = 0,
    )

    private val driverB = DriverProfile(
        id = "driver-b",
        driverName = "Sam",
        deviceLabel = "iPhone",
        protocol = ProjectionProtocol.CARPLAY,
        bluetoothAddress = "02:AA:BB:CC:DD:EE",
        carPlayPairingId = "cp-b",
        sortOrder = 1,
    )

    @Before
    fun setUp() {
        realApp = RuntimeEnvironment.getApplication()
        app = mock(defaultAnswer = AdditionalAnswers.delegatesTo<Any>(realApp))
        doReturn(app).whenever(app).applicationContext
        settings = Settings(realApp).apply {
            executiveLauncherEnabled = true
            carPlayTouchPrimaryInput = false
        }
        photoDir = createTempDirectory("cr715_test").toFile()
        backing.clear()
        startedProfiles.clear()
        store = ExecutiveProfileStore(
            readRaw = { backing[it] },
            writeRawDurable = { k, v -> backing[k] = v; true },
            photoDirProvider = { photoDir },
        )
        store.upsertProfile(driverA)
        store.upsertProfile(driverB)
        store.updateConnectionSettings(ConnectionMode.MANUAL, null)

        controller = ExecutiveLauncherController(
            context = app,
            settings = settings,
            store = store,
            clockMs = { 1_000L },
            wallClockMs = { 1_000_000L },
            bootCountProvider = { 1 },
            activeCallProvider = { false },
        )
        controller.attachBridge(object : ExecutiveLauncherController.TransportBridge {
            override fun startAndroidAutoForProfile(profile: DriverProfile, attemptId: Long) {
                startedProfiles += profile.id
            }
            override fun startCarPlayForProfile(profile: DriverProfile, attemptId: Long) {
                startedProfiles += profile.id
            }
            override fun disconnectAndroidAuto(operationId: Long, reason: DisconnectReason) {}
            override fun disconnectCarPlay(operationId: Long, reason: DisconnectReason) {}
            override fun cancelPendingBringUp(operationId: Long, protocol: ProjectionProtocol) {}
            override fun releasePendingReservation(operationId: Long, transportToken: String, protocol: ProjectionProtocol) {}
        })

        val component = mock<AppComponent> {
            on { this.settings } doReturn settings
            on { this.executiveLauncher } doReturn controller
        }
        App::class.java.getDeclaredField("component\$delegate").apply {
            isAccessible = true
            set(app, lazyOf(component))
        }
        TestHostActivity.testApp = app
    }

    @After
    fun tearDown() {
        activityController?.let { ac ->
            if (!ac.get().isDestroyed) ac.pause().stop().destroy()
        }
        activityController = null
        TestHostActivity.testApp = null
        runCatching { photoDir.deleteRecursively() }
    }

    private fun launchFragment(): ExecutiveLauncherFragment {
        val ac = Robolectric.buildActivity(TestHostActivity::class.java).setup()
        activityController = ac
        shadowOf(Looper.getMainLooper()).idle()
        return ac.get().supportFragmentManager.findFragmentByTag(TestHostActivity.FRAGMENT_TAG) as ExecutiveLauncherFragment
    }

    @Test
    fun `FocusMaskDrawable strips state_focused only when hidden`() {
        var hidden = false
        val inner = object : ColorDrawable(Color.BLACK) {
            var lastStates: IntArray = intArrayOf()
            override fun onStateChange(stateSet: IntArray): Boolean {
                lastStates = stateSet.copyOf()
                return true
            }
            override fun isStateful(): Boolean = true
        }
        val masked = FocusMaskDrawable(inner) { hidden }
        masked.setState(intArrayOf(android.R.attr.state_enabled, android.R.attr.state_focused))
        assertTrue(android.R.attr.state_focused in inner.lastStates)

        hidden = true
        masked.setState(intArrayOf(android.R.attr.state_enabled, android.R.attr.state_focused))
        assertFalse("state_focused must be stripped when hidden", android.R.attr.state_focused in inner.lastStates)
        assertTrue("other states like state_enabled must remain intact", android.R.attr.state_enabled in inner.lastStates)
    }

    @Test
    fun `8s idle hides highlight without clearFocus, first press or turn wakes same tile without connecting, next press connects`() {
        val frag = launchFragment()
        frag.accessibilityEnabledProvider = { false }
        val root = frag.requireView()
        val tilesRow = root.findViewById<LinearLayout>(R.id.exec_tiles_row)
        assertEquals(2, tilesRow.childCount)
        val tile0 = tilesRow.getChildAt(0)
        val tile1 = tilesRow.getChildAt(1)

        // Move focus to tile 0 via knob and arm fresh 8 s timer cleanly
        tile0.requestFocusFromTouch()
        frag.showFocusHighlightAndRestartTimer()
        shadowOf(Looper.getMainLooper()).idle()
        assertSame(tile0, root.findFocus())
        assertFalse(frag.focusHighlightHidden)

        // Advance 7.9 s -> STILL visible
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(7_900L))
        assertFalse("must stay visible before 8 s", frag.focusHighlightHidden)

        // Advance 200 ms (total 8.1 s) -> hidden visually, WITHOUT calling clearFocus()!
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200L))
        assertTrue("must hide visually after 8 s", frag.focusHighlightHidden)
        assertSame("clearFocus() must NEVER be called", tile0, root.findFocus())
        assertEquals(1f, tile0.scaleX, 0.001f)

        // Unrelated key (VOLUME_UP) while hidden is NOT swallowed and stays hidden
        assertFalse(frag.onKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_VOLUME_UP)))
        assertTrue(frag.focusHighlightHidden)

        // First PRESS (DOWN + repeat DOWN + UP) on hidden highlight: restores highlight, keeps index, connects NOBODY!
        assertTrue(frag.onKeyEvent(KeyEvent(0L, 0L, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_CENTER, 0)))
        assertFalse("first press must restore highlight", frag.focusHighlightHidden)
        assertSame("index must be kept on wake", tile0, root.findFocus())
        assertTrue("repeat DOWN of wake press must be consumed", frag.onKeyEvent(KeyEvent(0L, 0L, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_CENTER, 1)))
        assertTrue("UP of wake press must be consumed so performClick does not fire", frag.onKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_CENTER)))
        assertTrue("first press on hidden highlight must connect NOBODY", startedProfiles.isEmpty())

        // Second PRESS while visible -> NOT consumed by fragment (returns false so Android fires tile click!)
        assertFalse(
            "second press while highlight visible must pass through to click",
            frag.onKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_CENTER)),
        )
        tile0.performClick()
        assertEquals(listOf(driverA.id), startedProfiles)

        // Let highlight hide again after 8 s, then test FIRST TURN restores highlight at SAME index (tile0, NOT tile1)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(8_100L))
        assertTrue(frag.focusHighlightHidden)
        assertTrue(frag.onKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_NAVIGATE_NEXT)))
        assertTrue(frag.onKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_NAVIGATE_NEXT)))
        assertFalse(frag.focusHighlightHidden)
        assertSame("first turn on hidden highlight must keep same tile index", tile0, root.findFocus())

        // Touch click acts immediately even while hidden!
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(8_100L))
        assertTrue(frag.focusHighlightHidden)
        tile1.performClick()
        assertTrue("touch click while hidden must still act immediately", controller.snapshot.value.activeAttempt?.profileId == driverB.id || controller.snapshot.value.retiringOperation != null)
    }

    @Test
    fun `accessibility service enabled prevents hiding and onPause cancels 8s timer`() {
        val frag = launchFragment()
        frag.accessibilityEnabledProvider = { true }
        val root = frag.requireView()
        val tile0 = root.findViewById<LinearLayout>(R.id.exec_tiles_row).getChildAt(0)
        tile0.requestFocusFromTouch()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10_000L))
        assertFalse("highlight must NEVER hide when an accessibility service is on", frag.focusHighlightHidden)

        // Turn accessibility off, then pause activity -> timer must be cancelled
        frag.accessibilityEnabledProvider = { false }
        frag.showFocusHighlightAndRestartTimer()
        activityController!!.pause()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10_000L))
        assertFalse("onPause must cancel the 8 s hide timer", frag.focusHighlightHidden)

        // O9: default AccessibilityManager path (no override, no rotary knob / touch-only unit) never throws
        activityController!!.resume()
        frag.accessibilityEnabledProvider = null
        frag.showFocusHighlightAndRestartTimer()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(8_100L))
        assertTrue("default AccessibilityManager path must hide cleanly when no service is on", frag.focusHighlightHidden)
    }

    @Test
    fun `CarPlay primaryInputTouch is off by default, default info is byte-for-byte identical, and enabled sends 1 keeping knob features`() {
        assertFalse("CarPlay touch primary input test setting must be OFF by default", settings.carPlayTouchPrimaryInput)
        val product = CarPlayNativeProduct("AutoLink", "OpenHeadunit1,1", "AutoLink", "4.2.0", "1.0")

        val defaultCfg = CarPlayNativeInfo.config(product, "02:AA:00:00:00:01", 1280, 720, 160, CarPlayNativeOptions())
        val explicitFalseCfg = CarPlayNativeInfo.config(product, "02:AA:00:00:00:01", 1280, 720, 160, CarPlayNativeOptions(primaryInputTouch = false))
        assertArrayEquals(
            "default /info with primaryInputTouch=false must be byte-for-byte identical",
            InfoPlist.encode(defaultCfg),
            InfoPlist.encode(explicitFalseCfg),
        )
        val defaultPlist = BinaryPlist.decode(InfoPlist.encode(defaultCfg)) as PlistValue.Dict
        val defaultDisplay = (defaultPlist["displays"]!!.asItems!!.first()) as PlistValue.Dict
        assertEquals(3L, defaultDisplay["primaryInputDevice"]?.asLong)
        assertEquals(0x0AL, defaultDisplay["features"]?.asLong) // 0x08 touch | 0x02 knobs

        // Enabled: primaryInputDevice = 1, knob bit STILL declared in features!
        val touchCfg = CarPlayNativeInfo.config(product, "02:AA:00:00:00:01", 1280, 720, 160, CarPlayNativeOptions(primaryInputTouch = true))
        val touchPlist = BinaryPlist.decode(InfoPlist.encode(touchCfg)) as PlistValue.Dict
        val touchDisplay = (touchPlist["displays"]!!.asItems!!.first()) as PlistValue.Dict
        assertEquals(1L, touchDisplay["primaryInputDevice"]?.asLong)
        assertEquals("knob must stay declared in features", 0x0AL, touchDisplay["features"]?.asLong)
    }
}
