// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.executive

import android.Manifest
import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.DialogInterface
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.graphics.Bitmap
import android.os.Bundle
import android.os.Environment
import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextClock
import androidx.activity.result.ActivityResultLauncher
import androidx.appcompat.app.AppCompatActivity
import androidx.fragment.app.FragmentContainerView
import androidx.lifecycle.ViewModelProvider
import androidx.navigation.fragment.NavHostFragment
import com.andrerinas.openheadunit.App
import com.andrerinas.openheadunit.AppComponent
import com.andrerinas.openheadunit.R
import com.andrerinas.openheadunit.connection.wifi.modes.nativeaa.IdentityProvenance
import com.andrerinas.openheadunit.main.MainActivity
import com.andrerinas.openheadunit.main.MainViewModel
import com.andrerinas.openheadunit.utils.AppPermissions
import com.andrerinas.openheadunit.utils.Settings
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
import org.robolectric.shadows.ShadowToast
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import kotlin.io.path.createTempDirectory

/**
 * Robolectric lifecycle, clipping, focus, and CarPlay retirement ordering tests for RC10.6 audit
 * findings AUD-01, AUD-06, and AUD-07.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [29])
class ExecutiveLauncherFragmentFocusTest {

    private lateinit var realApp: Application
    private lateinit var app: App
    private lateinit var settings: Settings
    private lateinit var store: ExecutiveProfileStore
    private lateinit var controller: ExecutiveLauncherController
    private lateinit var photoDir: File
    private var activityController: ActivityController<HostActivity>? = null
    private var recreatingController: ActivityController<RecreatingHostActivity>? = null
    private val backing = mutableMapOf<String, String>()

    private val driverA = DriverProfile(
        id = "driver-a",
        driverName = "Driver A",
        deviceLabel = "Android Phone",
        protocol = ProjectionProtocol.ANDROID_AUTO,
        bluetoothAddress = "02:11:22:33:44:55",
        wppDeviceId = "wpp-a",
        sortOrder = 0,
    )

    private val driverB = DriverProfile(
        id = "driver-b",
        driverName = "Driver B",
        deviceLabel = "iPhone",
        protocol = ProjectionProtocol.CARPLAY,
        bluetoothAddress = "02:AA:BB:CC:DD:EE",
        sortOrder = 1,
    )

    private class HostActivity : AppCompatActivity() {
        var showRationaleFor: Set<String> = emptySet()

        override fun getApplicationContext(): Context = testApp ?: super.getApplicationContext()

        override fun shouldShowRequestPermissionRationale(permission: String): Boolean =
            permission in showRationaleFor || super.shouldShowRequestPermissionRationale(permission)

        companion object {
            var testApp: App? = null
        }
    }

    internal class RecreatingHostActivity : AppCompatActivity() {
        override fun getApplicationContext(): Context = HostActivity.testApp ?: super.getApplicationContext()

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
            const val CONTAINER_ID = 0x55443322
            const val FRAGMENT_TAG = "exec"
        }
    }

    @Before
    fun setUp() {
        realApp = RuntimeEnvironment.getApplication()
        app = mock(defaultAnswer = AdditionalAnswers.delegatesTo<Any>(realApp))
        doReturn(app).whenever(app).applicationContext
        settings = Settings(realApp).apply {
            executiveLauncherEnabled = true
        }
        photoDir = createTempDirectory("exec_frag_test").toFile()
        backing.clear()
        store = ExecutiveProfileStore(
            readRaw = { backing[it] },
            writeRawDurable = { k, v -> backing[k] = v; true },
            photoDirProvider = { photoDir },
        )
        store.upsertProfile(driverA)
        store.upsertProfile(driverB)
        store.updateConnectionSettings(ConnectionMode.PREFERRED, driverA.id)

        controller = ExecutiveLauncherController(
            context = app,
            settings = settings,
            store = store,
            clockMs = { 1_000L },
            wallClockMs = { 1_000_000L },
            bootCountProvider = { 1 },
            activeCallProvider = { false },
        )

        val component = mock<AppComponent> {
            on { this.settings } doReturn settings
            on { this.executiveLauncher } doReturn controller
        }
        App::class.java.getDeclaredField("component\$delegate").apply {
            isAccessible = true
            set(app, lazyOf(component))
        }
        HostActivity.testApp = app
    }

    @After
    fun tearDown() {
        activityController?.let { ac ->
            val act = ac.get()
            if (!act.isDestroyed) {
                ac.pause().stop().destroy()
            }
        }
        activityController = null
        recreatingController?.let { ac ->
            val act = ac.get()
            if (!act.isDestroyed) {
                ac.pause().stop().destroy()
            }
        }
        recreatingController = null
        HostActivity.testApp = null
        if (::photoDir.isInitialized) photoDir.deleteRecursively()
    }

    private fun attachFragment(): Pair<HostActivity, ExecutiveLauncherFragment> {
        activityController?.let { prev ->
            if (!prev.get().isDestroyed) prev.pause().stop().destroy()
        }
        val ac = Robolectric.buildActivity(HostActivity::class.java)
        activityController = ac
        ac.get().setTheme(R.style.AppTheme)
        val activity = ac.setup().get()
        val container = FragmentContainerView(activity).apply { id = View.generateViewId() }
        activity.setContentView(container)
        val fragment = ExecutiveLauncherFragment()
        activity.supportFragmentManager.beginTransaction()
            .replace(container.id, fragment, "exec")
            .commitNow()
        shadowOf(activity.mainLooper).idle()
        return activity to fragment
    }

    private fun attachRecreatingFragment(): Pair<ActivityController<RecreatingHostActivity>, ExecutiveLauncherFragment> {
        recreatingController?.let { prev ->
            if (!prev.get().isDestroyed) prev.pause().stop().destroy()
        }
        val ac = Robolectric.buildActivity(RecreatingHostActivity::class.java)
        recreatingController = ac
        val activity = ac.setup().get()
        shadowOf(activity.mainLooper).idle()
        val fragment = activity.supportFragmentManager.findFragmentByTag(RecreatingHostActivity.FRAGMENT_TAG) as ExecutiveLauncherFragment
        return ac to fragment
    }

    private fun writeValidTestPng(file: File) {
        file.parentFile?.mkdirs()
        val bmp = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)
        try {
            FileOutputStream(file).use { out ->
                assertTrue("failed to encode test PNG", bmp.compress(Bitmap.CompressFormat.PNG, 100, out))
            }
        } finally {
            bmp.recycle()
        }
        file.setLastModified(System.currentTimeMillis())
    }

    private fun waitForLocalPhotoDialog(
        activity: Activity,
        fragment: ExecutiveLauncherFragment,
        excluding: androidx.appcompat.app.AlertDialog? = null,
    ): androidx.appcompat.app.AlertDialog? {
        val dialogField = ExecutiveLauncherFragment::class.java.getDeclaredField("localPhotoDialog").apply {
            isAccessible = true
        }
        val deadline = System.currentTimeMillis() + ASYNC_WAIT_TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            shadowOf(activity.mainLooper).idle()
            val shown = dialogField.get(fragment) as? androidx.appcompat.app.AlertDialog
            if (shown != null && shown !== excluding && shown.isShowing) return shown
            Thread.sleep(15)
        }
        return null
    }

    private fun waitForPermissionRequest(
        activity: Activity,
        excluding: org.robolectric.shadows.ShadowActivity.PermissionsRequest? = null,
    ): org.robolectric.shadows.ShadowActivity.PermissionsRequest? {
        val deadline = System.currentTimeMillis() + ASYNC_WAIT_TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            shadowOf(activity.mainLooper).idle()
            val req = shadowOf(activity).lastRequestedPermission
            if (req != null && req !== excluding) return req
            Thread.sleep(15)
        }
        return null
    }

    private fun dialogItemLabels(dialog: androidx.appcompat.app.AlertDialog): List<String> {
        val adapter = dialog.listView?.adapter ?: return emptyList()
        return (0 until adapter.count).map { adapter.getItem(it)?.toString().orEmpty() }
    }

    @Test
    fun `AUD-01 returning from view destruction resets activePanel to LAUNCHER and disables back callback`() {
        val (activity, fragment) = attachFragment()
        val fm = activity.supportFragmentManager
        val containerId = (fragment.requireView().parent as View).id

        // Open Executive Connection Settings panel.
        fragment.requireView().findViewById<View>(R.id.exec_btn_settings).performClick()
        shadowOf(activity.mainLooper).idle()
        assertEquals(View.VISIBLE, fragment.requireView().findViewById<View>(R.id.exec_panel_settings).visibility)
        assertTrue(activity.onBackPressedDispatcher.hasEnabledCallbacks())

        // Simulate navigating to OpenHU Settings (destroys fragment view, keeps instance on back stack).
        fm.beginTransaction().detach(fragment).commitNow()
        shadowOf(activity.mainLooper).idle()
        assertFalse("back callback must be disabled when view is destroyed", activity.onBackPressedDispatcher.hasEnabledCallbacks())

        // Return from OpenHU Settings (recreates fragment view).
        fm.beginTransaction().attach(fragment).commitNow()
        shadowOf(activity.mainLooper).idle()

        val root = fragment.requireView()
        assertEquals(View.VISIBLE, root.findViewById<View>(R.id.exec_panel_launcher).visibility)
        assertEquals(View.GONE, root.findViewById<View>(R.id.exec_panel_settings).visibility)
        assertFalse("panelBackCallback must be disabled on LAUNCHER", activity.onBackPressedDispatcher.hasEnabledCallbacks())

        // Force KSW knob mode so KEYCODE_DPAD_DOWN maps to NEXT (rotary forward).
        ExecutiveLauncherFragment::class.java.getDeclaredField("isKswKnob\$delegate").apply {
            isAccessible = true
            set(fragment, lazyOf(true))
        }
        val handled = fragment.onKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_DOWN))
        assertTrue("rotary key event must be handled on LAUNCHER after view recreation", handled)
        val tilesRow = root.findViewById<LinearLayout>(R.id.exec_tiles_row)
        assertTrue("first/default driver tile should be created", tilesRow.childCount > 0)
        assertTrue("focused view must be inside launcher panel", root.findViewById<View>(R.id.exec_panel_launcher).findFocus() != null)
        assertEquals(containerId, (root.parent as View).id)
    }

    @Test
    fun `homeShowsBringUp tracks fragment onStart and onStop`() {
        val (activity, fragment) = attachFragment()
        val vm = ViewModelProvider(activity)[MainViewModel::class.java]
        assertEquals(true, vm.homeShowsBringUp.value)

        activity.supportFragmentManager.beginTransaction()
            .setMaxLifecycle(fragment, androidx.lifecycle.Lifecycle.State.CREATED)
            .commitNow()
        shadowOf(activity.mainLooper).idle()
        assertEquals(false, vm.homeShowsBringUp.value)
    }

    @Test
    fun `settings Cancel followed by reopen restores saved Preferred driver selection`() {
        val (activity, fragment) = attachFragment()
        val root = fragment.requireView()

        root.findViewById<View>(R.id.exec_btn_settings).performClick()
        shadowOf(activity.mainLooper).idle()
        val spinner = root.findViewById<Spinner>(R.id.exec_preferred_spinner)
        val initialPos = spinner.selectedItemPosition
        assertTrue("driverA should be preselected", initialPos > 0)

        // Change selection temporarily and press Cancel.
        spinner.setSelection(0)
        root.findViewById<View>(R.id.exec_settings_cancel).performClick()
        shadowOf(activity.mainLooper).idle()

        // Reopen Settings and confirm saved selection is restored.
        root.findViewById<View>(R.id.exec_btn_settings).performClick()
        shadowOf(activity.mainLooper).idle()
        assertEquals(initialPos, spinner.selectedItemPosition)
    }

    @Test
    fun `AUD-06 launcher root and panel do not clip focus rings`() {
        val (_, fragment) = attachFragment()
        val root = fragment.requireView() as android.view.ViewGroup
        val panel = root.findViewById<LinearLayout>(R.id.exec_panel_launcher)
        assertFalse("root must have clipChildren=false", root.clipChildren)
        assertFalse("root must have clipToPadding=false", root.clipToPadding)
        assertFalse("exec_panel_launcher must have clipChildren=false", panel.clipChildren)
        assertFalse("exec_panel_launcher must have clipToPadding=false", panel.clipToPadding)
    }

    @Test
    fun `AUD-07 onTransportRetired defers CarPlay attempt retirement until onTeardownCompleted`() {
        store.updateConnectionSettings(ConnectionMode.MANUAL, null)
        val localController = ExecutiveLauncherController(
            context = app,
            settings = settings,
            store = store,
            clockMs = { 1_000L },
            wallClockMs = { 1_000_000L },
            bootCountProvider = { 1 },
            activeCallProvider = { false },
        )
        val startedProfiles = ArrayList<String>()
        val bridge = object : ExecutiveLauncherController.TransportBridge {
            override fun startAndroidAutoForProfile(profile: DriverProfile, attemptId: Long) {
                startedProfiles += profile.id
            }
            override fun startCarPlayForProfile(profile: DriverProfile, attemptId: Long) {
                startedProfiles += profile.id
            }
            override fun disconnectAndroidAuto(operationId: Long, reason: DisconnectReason) = Unit
            override fun disconnectCarPlay(operationId: Long, reason: DisconnectReason) = Unit
            override fun cancelPendingBringUp(operationId: Long, protocol: ProjectionProtocol) = Unit
            override fun releasePendingReservation(operationId: Long, transportToken: String, protocol: ProjectionProtocol) = Unit
        }
        localController.attachBridge(bridge)
        localController.onServiceReady()

        // Start CarPlay attempt for driverB.
        localController.onUserTapProfile(driverB.id)
        val attempt = localController.policy.currentAttempt()
        assertNotNull(attempt)
        assertEquals(driverB.id, attempt!!.profileId)

        // Open an uncommitted CarPlay reservation for that attempt.
        val res = localController.tryReserveAdmission(
            transportToken = "cp:1:1",
            protocol = ProjectionProtocol.CARPLAY,
            verifiedAddress = driverB.bluetoothAddress,
            provenance = IdentityProvenance.CORROBORATED_MODULE_LEASE,
        )
        assertEquals(ExecutiveLauncherPolicy.AdmissionDecision.ALLOW, res.decision)

        // User switches to driverA while driverB CarPlay bring-up is in flight.
        startedProfiles.clear()
        localController.onUserTapProfile(driverA.id)
        val retiring = localController.policy.currentRetiring()
        assertNotNull("should be retiring driverB CarPlay attempt", retiring)
        assertNotNull("retiring attemptId must be set", retiring!!.attemptId)
        assertEquals(ProjectionProtocol.CARPLAY, retiring.protocol)

        // Early onTransportRetired callback from stopSessionIfKey MUST NOT dispatch driverA yet.
        localController.onTransportRetired("cp:1:1")
        assertNotNull("CarPlay attempt retirement must remain active until post-join completion", localController.policy.currentRetiring())
        assertTrue("driverA must not start before job.join completes", startedProfiles.isEmpty())

        // Final post-join onTeardownCompleted advances the switch to driverA.
        localController.onTeardownCompleted(retiring.operationId)
        assertNull(localController.policy.currentRetiring())
        assertEquals(listOf(driverA.id), startedProfiles)
    }

    @Test
    fun `AUD-07 onTransportRetired still completes passive CarPlay reservation without attemptId`() {
        store.updateConnectionSettings(ConnectionMode.FIRST_AVAILABLE, null)
        val localController = ExecutiveLauncherController(
            context = app,
            settings = settings,
            store = store,
            clockMs = { 1_000L },
            wallClockMs = { 1_000_000L },
            bootCountProvider = { 1 },
            activeCallProvider = { false },
        )
        val bridge = object : ExecutiveLauncherController.TransportBridge {
            override fun startAndroidAutoForProfile(profile: DriverProfile, attemptId: Long) = Unit
            override fun startCarPlayForProfile(profile: DriverProfile, attemptId: Long) = Unit
            override fun disconnectAndroidAuto(operationId: Long, reason: DisconnectReason) = Unit
            override fun disconnectCarPlay(operationId: Long, reason: DisconnectReason) = Unit
            override fun cancelPendingBringUp(operationId: Long, protocol: ProjectionProtocol) = Unit
            override fun releasePendingReservation(operationId: Long, transportToken: String, protocol: ProjectionProtocol) = Unit
        }
        localController.attachBridge(bridge)
        localController.onServiceReady()

        // Passive CarPlay reservation (no active attempt).
        val res = localController.tryReserveAdmission(
            transportToken = "cp:2:1",
            protocol = ProjectionProtocol.CARPLAY,
            verifiedAddress = driverB.bluetoothAddress,
            provenance = IdentityProvenance.CORROBORATED_MODULE_LEASE,
        )
        assertEquals(ExecutiveLauncherPolicy.AdmissionDecision.ALLOW, res.decision)

        localController.onUserTapProfile(driverA.id)
        val retiring = localController.policy.currentRetiring()
        assertNotNull(retiring)
        assertNull("passive reservation must have null attemptId", retiring!!.attemptId)

        localController.onTransportRetired("cp:2:1")
        assertNull("passive CarPlay reservation should complete via onTransportRetired", localController.policy.currentRetiring())
    }

    @Test
    fun `WS-5 exec_clock forces 12-hour AM PM format in both 12h and 24h modes`() {
        val (_, fragment) = attachFragment()
        val clock = fragment.requireView().findViewById<TextClock>(R.id.exec_clock)
        assertNotNull(clock)
        assertEquals("h:mm a", clock.format12Hour?.toString())
        assertEquals("h:mm a", clock.format24Hour?.toString())
    }

    @Test
    fun `WS-3 exec_btn_exit_home is visible, focusable, rotary-reachable, and falls back safely`() {
        val (activity, fragment) = attachFragment()
        val root = fragment.requireView()
        val exitHomeBtn = root.findViewById<View>(R.id.exec_btn_exit_home)
        val settingsBtn = root.findViewById<View>(R.id.exec_btn_settings)
        assertEquals(View.VISIBLE, exitHomeBtn.visibility)
        assertTrue(exitHomeBtn.isFocusable)

        // Force KSW knob mode and verify LEFT/RIGHT between Settings and KSW Home buttons.
        ExecutiveLauncherFragment::class.java.getDeclaredField("isKswKnob\$delegate").apply {
            isAccessible = true
            set(fragment, lazyOf(true))
        }
        assertTrue(settingsBtn.requestFocus())
        assertTrue(fragment.onKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_LEFT)))
        assertEquals("LEFT from settings must focus exit home button", exitHomeBtn, root.findFocus())
        assertTrue(fragment.onKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT)))
        assertEquals("RIGHT from exit home must focus settings button", settingsBtn, root.findFocus())

        // Verify clicking exit home with no com.wits.ksw installed falls back without crashing.
        exitHomeBtn.performClick()
        shadowOf(activity.mainLooper).idle()
        assertFalse(activity.isFinishing)
    }

    @Test
    fun `WS-2 choosing photo with no picker installed does not crash and resets pickerInFlight`() {
        val (activity, fragment) = attachFragment()
        val root = fragment.requireView()

        // Open editor via Add device.
        root.findViewById<View>(R.id.exec_btn_add_device).performClick()
        shadowOf(activity.mainLooper).idle()
        assertEquals(View.VISIBLE, root.findViewById<View>(R.id.exec_panel_editor).visibility)

        // Click Choose photo when Robolectric has no system image picker registered.
        root.findViewById<View>(R.id.exec_editor_choose_photo).performClick()
        shadowOf(activity.mainLooper).idle()

        val pickerField = ExecutiveLauncherFragment::class.java.getDeclaredField("pickerInFlight").apply {
            isAccessible = true
        }
        assertFalse("pickerInFlight must reset when no system picker resolves", pickerField.getBoolean(fragment))
    }

    @Test
    fun `WS-2 picker round-trip preserves editor panel and draft fields across view recreation`() {
        val (activity, fragment) = attachFragment()
        val fm = activity.supportFragmentManager
        val root = fragment.requireView()

        // Open editor and populate draft fields.
        root.findViewById<View>(R.id.exec_btn_add_device).performClick()
        shadowOf(activity.mainLooper).idle()
        root.findViewById<android.widget.EditText>(R.id.exec_editor_driver_name).setText("Alex")
        root.findViewById<android.widget.EditText>(R.id.exec_editor_device_label).setText("Pixel 9")

        // Simulate external picker launched and in flight when Android destroys/recreates view.
        val pickerField = ExecutiveLauncherFragment::class.java.getDeclaredField("pickerInFlight").apply {
            isAccessible = true
            setBoolean(fragment, true)
        }
        val genField = ExecutiveLauncherFragment::class.java.getDeclaredField("editorPhotoRequestGen").apply {
            isAccessible = true
            setLong(fragment, 7L)
        }
        val pendingGenField = ExecutiveLauncherFragment::class.java.getDeclaredField("pendingPickerLaunchGen").apply {
            isAccessible = true
            setLong(fragment, 7L)
        }

        fm.beginTransaction().detach(fragment).commitNow()
        shadowOf(activity.mainLooper).idle()
        fm.beginTransaction().attach(fragment).commitNow()
        shadowOf(activity.mainLooper).idle()

        val restoredRoot = fragment.requireView()
        assertEquals(View.VISIBLE, restoredRoot.findViewById<View>(R.id.exec_panel_editor).visibility)
        assertEquals(View.GONE, restoredRoot.findViewById<View>(R.id.exec_panel_launcher).visibility)
        assertEquals("Alex", restoredRoot.findViewById<android.widget.EditText>(R.id.exec_editor_driver_name).text.toString())
        assertEquals("Pixel 9", restoredRoot.findViewById<android.widget.EditText>(R.id.exec_editor_device_label).text.toString())
        assertTrue(pickerField.getBoolean(fragment))
        assertEquals(7L, genField.getLong(fragment))
        assertEquals(7L, pendingGenField.getLong(fragment))
        assertTrue(activity.onBackPressedDispatcher.hasEnabledCallbacks())
    }

    @Test
    fun `H-02 immediate stub picker cancel triggers off-Main local fallback dialog without leaving editor`() {
        val avatarsDir = app.getExternalFilesDir("avatars")!!
        avatarsDir.mkdirs()
        val testImg = File(avatarsDir, "stub_fallback_driver.png").apply {
            writeBytes(byteArrayOf(1, 2, 3, 4))
            setLastModified(System.currentTimeMillis())
        }
        try {
            val (activity, fragment) = attachFragment()
            val root = fragment.requireView()

            // Register a fake system picker intent so Choose photo launches pickPhotoLauncher.
            val getContent = Intent(Intent.ACTION_GET_CONTENT).apply {
                type = "image/*"
                addCategory(Intent.CATEGORY_OPENABLE)
            }
            val resolveInfo = ResolveInfo().apply {
                activityInfo = ActivityInfo().apply {
                    packageName = "com.fake.ksw.stubpicker"
                    name = "com.fake.ksw.stubpicker.StubDocsActivity"
                }
            }
            shadowOf(activity.packageManager).addResolveInfoForIntent(getContent, resolveInfo)

            root.findViewById<View>(R.id.exec_btn_add_device).performClick()
            shadowOf(activity.mainLooper).idle()
            assertEquals(View.VISIBLE, root.findViewById<View>(R.id.exec_panel_editor).visibility)

            // Replace picker launch with immediate RESULT_CANCELED (< 500 ms) simulation.
            val genField = ExecutiveLauncherFragment::class.java.getDeclaredField("editorPhotoRequestGen").apply {
                isAccessible = true
            }
            val pendingGenField = ExecutiveLauncherFragment::class.java.getDeclaredField("pendingPickerLaunchGen").apply {
                isAccessible = true
            }
            val pickerField = ExecutiveLauncherFragment::class.java.getDeclaredField("pickerInFlight").apply {
                isAccessible = true
            }
            val launchedAtField = ExecutiveLauncherFragment::class.java.getDeclaredField("pickerLaunchedAtMs").apply {
                isAccessible = true
            }
            val launcherField = ExecutiveLauncherFragment::class.java.getDeclaredField("pickPhotoLauncher").apply {
                isAccessible = true
            }

            // Simulate picker launched just now via contract registry.
            @Suppress("UNCHECKED_CAST")
            val launcher = launcherField.get(fragment) as ActivityResultLauncher<Unit>
            val launchedGen = genField.getLong(fragment) + 1L
            genField.setLong(fragment, launchedGen)
            pendingGenField.setLong(fragment, launchedGen)
            pickerField.setBoolean(fragment, true)
            launchedAtField.setLong(fragment, SystemClock.elapsedRealtime())
            launcher.launch(Unit)
            shadowOf(activity.mainLooper).idle()

            // Dispatch immediate RESULT_CANCELED from the stub picker.
            val nextStarted = shadowOf(activity).nextStartedActivityForResult
            assertNotNull("picker intent should have been launched", nextStarted)
            shadowOf(activity).receiveResult(nextStarted.intent, Activity.RESULT_CANCELED, null)

            // Wait for Dispatchers.IO fallback scan to deliver dialog on Main.
            val shown = waitForLocalPhotoDialog(activity, fragment)

            assertNotNull("localPhotoDialog must open on immediate stub RESULT_CANCELED", shown)
            assertTrue("localPhotoDialog must be showing", shown!!.isShowing)
            assertFalse("pickerInFlight must be reset", pickerField.getBoolean(fragment))
            assertEquals("must remain on EDITOR panel", View.VISIBLE, root.findViewById<View>(R.id.exec_panel_editor).visibility)
        } finally {
            testImg.delete()
        }
    }

    @Test
    fun `H-13 non-picker editor draft state survives savedInstanceState recreation`() {
        val (activity, fragment) = attachFragment()
        val root = fragment.requireView()

        // Open editor without launching picker (pickerInFlight == false).
        root.findViewById<View>(R.id.exec_btn_add_device).performClick()
        shadowOf(activity.mainLooper).idle()
        root.findViewById<EditText>(R.id.exec_editor_driver_name).setText("Sam")
        root.findViewById<EditText>(R.id.exec_editor_device_label).setText("iPhone 16")

        val savedState = Bundle()
        fragment.onSaveInstanceState(savedState)

        // Mount a fresh fragment instance with the saved state (simulating non-picker config recreation).
        val containerId = (root.parent as View).id
        val recreated = ExecutiveLauncherFragment()
        val ac2 = Robolectric.buildActivity(HostActivity::class.java)
        ac2.get().setTheme(R.style.AppTheme)
        val activity2 = ac2.setup().get()
        try {
            val container2 = FragmentContainerView(activity2).apply { id = containerId }
            activity2.setContentView(container2)
            recreated.arguments = null
            // Restore savedInstanceState via Fragment lifecycle helper.
            activity2.supportFragmentManager.beginTransaction()
                .replace(containerId, recreated, "exec2")
                .commitNow()
            recreated.onCreate(savedState)
            recreated.onViewCreated(recreated.requireView(), savedState)
            shadowOf(activity2.mainLooper).idle()

            val restoredRoot = recreated.requireView()
            assertEquals(View.VISIBLE, restoredRoot.findViewById<View>(R.id.exec_panel_editor).visibility)
            assertEquals(View.GONE, restoredRoot.findViewById<View>(R.id.exec_panel_launcher).visibility)
            assertEquals("Sam", restoredRoot.findViewById<EditText>(R.id.exec_editor_driver_name).text.toString())
            assertEquals("iPhone 16", restoredRoot.findViewById<EditText>(R.id.exec_editor_device_label).text.toString())
            val pickerField = ExecutiveLauncherFragment::class.java.getDeclaredField("pickerInFlight").apply {
                isAccessible = true
            }
            assertFalse("pickerInFlight must remain false for non-picker recreation", pickerField.getBoolean(recreated))
        } finally {
            if (!activity2.isDestroyed) ac2.pause().stop().destroy()
        }
    }

    @Test
    fun `H-08 MainActivity returnToHomeRoot pops to graph startDestinationId for both Executive ON and OFF`() {
        val returnToHomeRoot = MainActivity::class.java.getDeclaredMethod("returnToHomeRoot").apply {
            isAccessible = true
        }
        val mainAc = Robolectric.buildActivity(HostActivity::class.java)
        mainAc.get().setTheme(R.style.AppTheme)
        val mainActivity = mainAc.setup().get()
        try {
            // Test with Executive ON start destination (executiveLauncherFragment).
            val container = FragmentContainerView(mainActivity).apply { id = R.id.main_content }
            mainActivity.setContentView(container)
            val navHost = NavHostFragment()
            mainActivity.supportFragmentManager.beginTransaction()
                .replace(R.id.main_content, navHost)
                .setPrimaryNavigationFragment(navHost)
                .commitNow()
            val navController = navHost.navController
            val navGraphNav = navController.navigatorProvider.getNavigator(androidx.navigation.NavGraphNavigator::class.java)
            val fragNav = navController.navigatorProvider.getNavigator(androidx.navigation.fragment.FragmentNavigator::class.java)
            fun graphWithStart(startId: Int) = androidx.navigation.NavGraph(navGraphNav).apply {
                id = R.id.nav_graph
                addDestination(fragNav.createDestination().apply {
                    id = startId
                    className = androidx.fragment.app.Fragment::class.java.name
                })
                addDestination(fragNav.createDestination().apply {
                    id = R.id.settingsFragment
                    className = androidx.fragment.app.Fragment::class.java.name
                })
                setStartDestination(startId)
            }

            // Test with Executive ON start destination (executiveLauncherFragment).
            navController.graph = graphWithStart(R.id.executiveLauncherFragment)
            navController.navigate(R.id.settingsFragment)
            assertEquals(R.id.settingsFragment, navController.currentDestination?.id)

            // Invoke returnToHomeRoot logic on a MainActivity instance wired to the same NavHostFragment.
            val fakeMain = Robolectric.buildActivity(MainActivity::class.java).get()
            val field = androidx.fragment.app.FragmentActivity::class.java.getDeclaredField("mFragments").apply {
                isAccessible = true
            }
            field.set(fakeMain, field.get(mainActivity))
            returnToHomeRoot.invoke(fakeMain)
            assertEquals(
                "Home key must pop back to executiveLauncherFragment startDestinationId",
                R.id.executiveLauncherFragment,
                navController.currentDestination?.id,
            )

            // Test with Executive OFF start destination (homeFragment).
            navController.graph = graphWithStart(R.id.homeFragment)
            navController.navigate(R.id.settingsFragment)
            assertEquals(R.id.settingsFragment, navController.currentDestination?.id)
            returnToHomeRoot.invoke(fakeMain)
            assertEquals(
                "Home key must pop back to homeFragment when Executive is OFF",
                R.id.homeFragment,
                navController.currentDestination?.id,
            )
        } finally {
            if (!mainActivity.isDestroyed) mainAc.pause().stop().destroy()
        }
    }

    @Test
    fun `R3-02 empty local photo fallback requests READ_EXTERNAL_STORAGE once and rescans on grant without leaving editor`() {
        val storageEntry = AppPermissions.ALL.first { it.id == "storage" }
        assertTrue(
            "AppPermissions storage entry must include READ_EXTERNAL_STORAGE",
            Manifest.permission.READ_EXTERNAL_STORAGE in storageEntry.permissions,
        )

        val avatarsDir = app.getExternalFilesDir("avatars")!!
        avatarsDir.mkdirs()
        avatarsDir.listFiles()?.forEach { it.delete() }
        shadowOf(realApp).denyPermissions(Manifest.permission.READ_EXTERNAL_STORAGE)

        val testImg = File(avatarsDir, "granted_storage_avatar.png")
        try {
            val (activity, fragment) = attachFragment()
            val root = fragment.requireView()

            root.findViewById<View>(R.id.exec_btn_add_device).performClick()
            shadowOf(activity.mainLooper).idle()
            assertEquals(View.VISIBLE, root.findViewById<View>(R.id.exec_panel_editor).visibility)

            // Click Choose photo with no system picker and no accessible local images yet.
            root.findViewById<View>(R.id.exec_editor_choose_photo).performClick()

            val permReq = waitForPermissionRequest(activity)
            assertNotNull("empty fallback on API 29 without permission must request READ_EXTERNAL_STORAGE", permReq)
            assertTrue(
                "permission request must ask for READ_EXTERNAL_STORAGE",
                permReq!!.requestedPermissions?.contains(Manifest.permission.READ_EXTERNAL_STORAGE) == true,
            )
            assertEquals("must remain on EDITOR panel while requesting storage permission", View.VISIBLE, root.findViewById<View>(R.id.exec_panel_editor).visibility)

            // Simulate user granting READ_EXTERNAL_STORAGE and an image now being readable on re-scan.
            testImg.writeBytes(byteArrayOf(1, 2, 3, 4))
            testImg.setLastModified(System.currentTimeMillis())
            shadowOf(realApp).grantPermissions(Manifest.permission.READ_EXTERNAL_STORAGE)
            activity.onRequestPermissionsResult(
                permReq.requestCode,
                arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE),
                intArrayOf(PackageManager.PERMISSION_GRANTED),
            )

            val shown = waitForLocalPhotoDialog(activity, fragment)

            assertNotNull("granting READ_EXTERNAL_STORAGE must re-scan and open localPhotoDialog", shown)
            assertTrue("localPhotoDialog must be showing after grant re-scan", shown!!.isShowing)
            assertEquals("must remain on EDITOR panel after permission grant", View.VISIBLE, root.findViewById<View>(R.id.exec_panel_editor).visibility)
        } finally {
            testImg.delete()
        }
    }

    @Test
    fun `R4-10 editing enrolled profile and selecting pending-pairing survives Activity recreation and clears anchor on Save`() {
        val (ac, fragment) = attachRecreatingFragment()
        val activity = ac.get()
        val root = fragment.requireView()

        // Open editor for enrolled driverA (bound to 02:11:22:33:44:55).
        val tilesRow = root.findViewById<LinearLayout>(R.id.exec_tiles_row)
        val driverACard = (0 until tilesRow.childCount).map { tilesRow.getChildAt(it) }
            .first { it.tag == driverA.id }
        driverACard.findViewById<View>(R.id.exec_tile_edit_btn).performClick()
        shadowOf(activity.mainLooper).idle()

        assertEquals(View.VISIBLE, root.findViewById<View>(R.id.exec_panel_editor).visibility)
        val spinner = root.findViewById<Spinner>(R.id.exec_editor_bt_spinner)
        assertTrue("enrolled driverA anchor must initially be selected", spinner.selectedItemPosition > 0)

        // Explicitly select the pending-pairing sentinel (index 0, null MAC), then recreate Activity.
        spinner.setSelection(0)
        shadowOf(activity.mainLooper).idle()
        assertEquals(0, spinner.selectedItemPosition)

        ac.recreate()
        val recreatedActivity = ac.get()
        shadowOf(recreatedActivity.mainLooper).idle()
        val recreatedFragment = recreatedActivity.supportFragmentManager
            .findFragmentByTag(RecreatingHostActivity.FRAGMENT_TAG) as ExecutiveLauncherFragment
        val recreatedRoot = recreatedFragment.requireView()

        assertEquals(View.VISIBLE, recreatedRoot.findViewById<View>(R.id.exec_panel_editor).visibility)
        val recreatedSpinner = recreatedRoot.findViewById<Spinner>(R.id.exec_editor_bt_spinner)
        assertEquals(
            "explicit pending-pairing sentinel (index 0) must be preserved across recreation",
            0,
            recreatedSpinner.selectedItemPosition,
        )

        // Press Save and verify the stored profile's Bluetooth anchor is cleared to null.
        recreatedRoot.findViewById<View>(R.id.exec_editor_save).performClick()
        shadowOf(recreatedActivity.mainLooper).idle()

        val updated = store.load().profiles.first { it.id == driverA.id }
        assertNull("Bluetooth anchor must be cleared after saving pending-pairing selection", updated.bluetoothAddress)
        assertNull("stale WPP device id must be cleared when anchor is cleared", updated.wppDeviceId)
        assertEquals(EnrollmentState.PENDING_PAIRING, updated.enrollmentState)
    }

    @Test
    fun `R4-10 editing enrolled profile without changing anchor survives Activity recreation and preserves original anchor`() {
        val (ac, fragment) = attachRecreatingFragment()
        val activity = ac.get()
        val root = fragment.requireView()

        // Open editor for enrolled driverA and leave anchor untouched.
        val tilesRow = root.findViewById<LinearLayout>(R.id.exec_tiles_row)
        val driverACard = (0 until tilesRow.childCount).map { tilesRow.getChildAt(it) }
            .first { it.tag == driverA.id }
        driverACard.findViewById<View>(R.id.exec_tile_edit_btn).performClick()
        shadowOf(activity.mainLooper).idle()

        val spinner = root.findViewById<Spinner>(R.id.exec_editor_bt_spinner)
        assertTrue("enrolled driverA anchor must initially be selected", spinner.selectedItemPosition > 0)
        root.findViewById<EditText>(R.id.exec_editor_driver_name).setText("Driver A Updated")

        ac.recreate()
        val recreatedActivity = ac.get()
        shadowOf(recreatedActivity.mainLooper).idle()
        val recreatedFragment = recreatedActivity.supportFragmentManager
            .findFragmentByTag(RecreatingHostActivity.FRAGMENT_TAG) as ExecutiveLauncherFragment
        val recreatedRoot = recreatedFragment.requireView()

        assertEquals(View.VISIBLE, recreatedRoot.findViewById<View>(R.id.exec_panel_editor).visibility)
        assertEquals("Driver A Updated", recreatedRoot.findViewById<EditText>(R.id.exec_editor_driver_name).text.toString())
        val recreatedSpinner = recreatedRoot.findViewById<Spinner>(R.id.exec_editor_bt_spinner)
        assertTrue(
            "original anchor must remain selected after recreation",
            recreatedSpinner.selectedItemPosition > 0,
        )

        recreatedRoot.findViewById<View>(R.id.exec_editor_save).performClick()
        shadowOf(recreatedActivity.mainLooper).idle()

        val updated = store.load().profiles.first { it.id == driverA.id }
        assertEquals("Driver A Updated", updated.driverName)
        assertEquals(driverA.bluetoothAddress, updated.bluetoothAddress)
        assertEquals(driverA.wppDeviceId, updated.wppDeviceId)
        assertEquals(EnrollmentState.ENROLLED, updated.enrollmentState)
    }

    @Test
    @Suppress("DEPRECATION")
    fun `R4-11 mixed private and public photos with permission denied offers grant route and rescans public photo`() {
        val tag = "r411_mixed_${UUID.randomUUID()}"
        val avatarsDir = app.getExternalFilesDir("avatars")!!.apply { mkdirs() }
        avatarsDir.listFiles()?.forEach { it.delete() }
        val picturesDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES).apply { mkdirs() }
        val privateImg = File(avatarsDir, "$tag-private.png")
        val publicSubDir = File(picturesDir, tag).apply { mkdirs() }
        val publicImg = File(publicSubDir, "public_driver.jpg")
        writeValidTestPng(privateImg)
        writeValidTestPng(publicImg)
        shadowOf(realApp).denyPermissions(Manifest.permission.READ_EXTERNAL_STORAGE)

        try {
            val (activity, fragment) = attachFragment()
            val root = fragment.requireView()

            root.findViewById<View>(R.id.exec_btn_add_device).performClick()
            shadowOf(activity.mainLooper).idle()
            root.findViewById<View>(R.id.exec_editor_choose_photo).performClick()

            val initialDialog = waitForLocalPhotoDialog(activity, fragment)
            assertNotNull("chooser dialog must open with private avatar when permission is denied", initialDialog)
            val initialLabels = dialogItemLabels(initialDialog!!)
            assertTrue("private avatar must be listed initially", initialLabels.any { it.contains(privateImg.name) })
            assertFalse("public photo must not be listed before storage permission is granted", initialLabels.any { it.contains(publicImg.name) })

            val allowBtn = initialDialog.getButton(DialogInterface.BUTTON_POSITIVE)
            assertNotNull("chooser dialog must provide a route to request storage permission", allowBtn)
            assertEquals(View.VISIBLE, allowBtn.visibility)
            assertEquals(activity.getString(R.string.executive_allow_public_photos), allowBtn.text.toString())

            // Click the explicit permission button inside the chooser dialog.
            allowBtn.performClick()
            val permReq = waitForPermissionRequest(activity)
            assertNotNull("clicking Allow device photos must request READ_EXTERNAL_STORAGE", permReq)
            assertTrue(permReq!!.requestedPermissions?.contains(Manifest.permission.READ_EXTERNAL_STORAGE) == true)

            // Grant permission and deliver result -> rescan must show the public photo.
            shadowOf(realApp).grantPermissions(Manifest.permission.READ_EXTERNAL_STORAGE)
            activity.onRequestPermissionsResult(
                permReq.requestCode,
                arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE),
                intArrayOf(PackageManager.PERMISSION_GRANTED),
            )

            val refreshedDialog = waitForLocalPhotoDialog(activity, fragment, excluding = initialDialog)
            assertNotNull("granting storage permission must rescan and reopen chooser dialog", refreshedDialog)
            val refreshedLabels = dialogItemLabels(refreshedDialog!!)
            assertTrue("private avatar must remain listed after grant", refreshedLabels.any { it.contains(privateImg.name) })
            assertTrue("public photo must appear after granting storage permission", refreshedLabels.any { it.contains(publicImg.name) })
            assertEquals(
                "permission action button must be hidden once permission is granted",
                View.GONE,
                refreshedDialog.getButton(DialogInterface.BUTTON_POSITIVE).visibility,
            )
        } finally {
            privateImg.delete()
            publicSubDir.deleteRecursively()
        }
    }

    @Test
    @Suppress("DEPRECATION")
    fun `R4-11 denial and dont-ask-again do not auto-reprompt and keep private photos selectable`() {
        val tag = "r411_deny_${UUID.randomUUID()}"
        val avatarsDir = app.getExternalFilesDir("avatars")!!.apply { mkdirs() }
        avatarsDir.listFiles()?.forEach { it.delete() }
        val picturesDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES).apply { mkdirs() }
        val privateImg = File(avatarsDir, "$tag-private.png")
        val publicSubDir = File(picturesDir, tag).apply { mkdirs() }
        val publicImg = File(publicSubDir, "blocked_public.jpg")
        writeValidTestPng(privateImg)
        writeValidTestPng(publicImg)
        shadowOf(realApp).denyPermissions(Manifest.permission.READ_EXTERNAL_STORAGE)

        try {
            val (activity, fragment) = attachFragment()
            val root = fragment.requireView()

            root.findViewById<View>(R.id.exec_btn_add_device).performClick()
            shadowOf(activity.mainLooper).idle()
            root.findViewById<View>(R.id.exec_editor_choose_photo).performClick()

            val initialDialog = waitForLocalPhotoDialog(activity, fragment)
            assertNotNull(initialDialog)

            // 1) Normal denial (shouldShowRequestPermissionRationale == true): no automatic re-prompt.
            activity.showRationaleFor = setOf(Manifest.permission.READ_EXTERNAL_STORAGE)
            initialDialog!!.getButton(DialogInterface.BUTTON_POSITIVE).performClick()

            val firstReq = waitForPermissionRequest(activity)
            assertNotNull("explicit permission route must launch request once", firstReq)

            activity.onRequestPermissionsResult(
                firstReq!!.requestCode,
                arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE),
                intArrayOf(PackageManager.PERMISSION_DENIED),
            )

            val afterNormalDenyDialog = waitForLocalPhotoDialog(activity, fragment, excluding = initialDialog)
            assertNotNull("chooser dialog must reopen after denial so private photos remain selectable", afterNormalDenyDialog)
            assertSame(
                "normal denial must not trigger an automatic re-prompt loop",
                firstReq,
                shadowOf(activity).lastRequestedPermission,
            )
            assertEquals(
                "user may still explicitly retry after a non-permanent denial",
                View.VISIBLE,
                afterNormalDenyDialog!!.getButton(DialogInterface.BUTTON_POSITIVE).visibility,
            )

            // 2) Denial with "Don't ask again" (shouldShowRequestPermissionRationale == false):
            // no automatic re-prompt, request button hidden, and reopening chooser never re-prompts.
            activity.showRationaleFor = emptySet()
            afterNormalDenyDialog.getButton(DialogInterface.BUTTON_POSITIVE).performClick()

            val secondReq = waitForPermissionRequest(activity, excluding = firstReq)
            assertNotNull("explicit retry after non-permanent denial must launch request", secondReq)

            activity.onRequestPermissionsResult(
                secondReq!!.requestCode,
                arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE),
                intArrayOf(PackageManager.PERMISSION_DENIED),
            )

            val reopenedDialog = waitForLocalPhotoDialog(activity, fragment, excluding = afterNormalDenyDialog)
            assertNotNull("chooser dialog must reopen after Don't ask again so private photos remain selectable", reopenedDialog)
            assertSame(
                "Don't ask again denial must not trigger an automatic re-prompt loop",
                secondReq,
                shadowOf(activity).lastRequestedPermission,
            )
            assertEquals(
                "permanently denied permission must hide the request button",
                View.GONE,
                reopenedDialog!!.getButton(DialogInterface.BUTTON_POSITIVE).visibility,
            )

            // Dismissing and tapping Choose photo again must also not auto-reprompt.
            reopenedDialog.dismiss()
            shadowOf(activity.mainLooper).idle()
            root.findViewById<View>(R.id.exec_editor_choose_photo).performClick()
            val secondOpen = waitForLocalPhotoDialog(activity, fragment, excluding = reopenedDialog)
            assertNotNull("private photo chooser must still open after permanent denial", secondOpen)
            assertSame(
                "reopening chooser after Don't ask again must not re-request permission",
                secondReq,
                shadowOf(activity).lastRequestedPermission,
            )

            // Verify private photo can actually be selected and imported into the editor.
            val labels = dialogItemLabels(secondOpen!!)
            val privateIdx = labels.indexOfFirst { it.contains(privateImg.name) }
            assertTrue("private avatar must be selectable after denial", privateIdx >= 0)
            secondOpen.listView.performItemClick(
                secondOpen.listView.getChildAt(privateIdx),
                privateIdx,
                secondOpen.listView.adapter.getItemId(privateIdx),
            )

            val photoField = ExecutiveLauncherFragment::class.java.getDeclaredField("editorPhotoFileName").apply {
                isAccessible = true
            }
            var importedName: String? = null
            val importDeadline = System.currentTimeMillis() + ASYNC_WAIT_TIMEOUT_MS
            while (System.currentTimeMillis() < importDeadline) {
                shadowOf(activity.mainLooper).idle()
                importedName = photoField.get(fragment) as? String
                if (importedName != null) break
                Thread.sleep(15)
            }
            assertNotNull("selecting private avatar after storage denial must import photo", importedName)
        } finally {
            privateImg.delete()
            publicSubDir.deleteRecursively()
        }
    }

    @Test
    @Suppress("DEPRECATION")
    fun `R4-11 storage permission grant with zero local photos shows toast cleanly without dialog or reprompt`() {
        val avatarsDir = app.getExternalFilesDir("avatars")!!.apply { mkdirs() }
        val picturesDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES).apply { mkdirs() }
        val downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS).apply { mkdirs() }
        avatarsDir.listFiles()?.forEach { it.deleteRecursively() }
        picturesDir.listFiles()?.forEach { it.deleteRecursively() }
        downloadsDir.listFiles()?.forEach { it.deleteRecursively() }
        shadowOf(realApp).denyPermissions(Manifest.permission.READ_EXTERNAL_STORAGE)
        ShadowToast.reset()

        val (activity, fragment) = attachFragment()
        val root = fragment.requireView()

        root.findViewById<View>(R.id.exec_btn_add_device).performClick()
        shadowOf(activity.mainLooper).idle()
        root.findViewById<View>(R.id.exec_editor_choose_photo).performClick()

        val firstReq = waitForPermissionRequest(activity)
        assertNotNull("empty fallback must request READ_EXTERNAL_STORAGE", firstReq)

        shadowOf(realApp).grantPermissions(Manifest.permission.READ_EXTERNAL_STORAGE)
        activity.onRequestPermissionsResult(
            firstReq!!.requestCode,
            arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE),
            intArrayOf(PackageManager.PERMISSION_GRANTED),
        )

        val expectedToast = activity.getString(R.string.executive_no_local_photos)
        val deadline = System.currentTimeMillis() + ASYNC_WAIT_TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            shadowOf(activity.mainLooper).idle()
            if (ShadowToast.getTextOfLatestToast() == expectedToast) break
            Thread.sleep(15)
        }
        assertEquals(expectedToast, ShadowToast.getTextOfLatestToast())
        val dialogField = ExecutiveLauncherFragment::class.java.getDeclaredField("localPhotoDialog").apply {
            isAccessible = true
        }
        assertNull("no dialog should open when rescan finds zero images", dialogField.get(fragment))
        assertSame("grant with zero results must not re-prompt permission", firstReq, shadowOf(activity).lastRequestedPermission)
        assertEquals(View.VISIBLE, root.findViewById<View>(R.id.exec_panel_editor).visibility)
    }

    @Test
    @Suppress("DEPRECATION")
    fun `R4-11 same-instance view recreation while storage permission is in flight preserves draft and delivers result`() {
        val tag = "r411_view_${UUID.randomUUID()}"
        val avatarsDir = app.getExternalFilesDir("avatars")!!.apply { mkdirs() }
        avatarsDir.listFiles()?.forEach { it.delete() }
        val picturesDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES).apply { mkdirs() }
        val publicSubDir = File(picturesDir, tag).apply { mkdirs() }
        val publicImg = File(publicSubDir, "view_recreate_public.jpg")
        writeValidTestPng(publicImg)
        shadowOf(realApp).denyPermissions(Manifest.permission.READ_EXTERNAL_STORAGE)

        try {
            val (activity, fragment) = attachFragment()
            val fm = activity.supportFragmentManager
            val root = fragment.requireView()

            root.findViewById<View>(R.id.exec_btn_add_device).performClick()
            shadowOf(activity.mainLooper).idle()
            root.findViewById<EditText>(R.id.exec_editor_driver_name).setText("Taylor")
            root.findViewById<EditText>(R.id.exec_editor_device_label).setText("Pixel 8")
            root.findViewById<View>(R.id.exec_editor_choose_photo).performClick()

            val permReq = waitForPermissionRequest(activity)
            assertNotNull("storage permission must be in flight", permReq)

            // Destroy and recreate fragment view without a configuration change.
            fm.beginTransaction().detach(fragment).commitNow()
            shadowOf(activity.mainLooper).idle()
            fm.beginTransaction().attach(fragment).commitNow()
            shadowOf(activity.mainLooper).idle()

            val restoredRoot = fragment.requireView()
            assertEquals(View.VISIBLE, restoredRoot.findViewById<View>(R.id.exec_panel_editor).visibility)
            assertEquals("Taylor", restoredRoot.findViewById<EditText>(R.id.exec_editor_driver_name).text.toString())
            assertEquals("Pixel 8", restoredRoot.findViewById<EditText>(R.id.exec_editor_device_label).text.toString())

            // Now deliver permission grant -> callback must still handle it and open chooser with public photo.
            shadowOf(realApp).grantPermissions(Manifest.permission.READ_EXTERNAL_STORAGE)
            activity.onRequestPermissionsResult(
                permReq!!.requestCode,
                arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE),
                intArrayOf(PackageManager.PERMISSION_GRANTED),
            )

            val dialog = waitForLocalPhotoDialog(activity, fragment)
            assertNotNull("permission result after onDestroyView/onViewCreated must still open chooser dialog", dialog)
            val labels = dialogItemLabels(dialog!!)
            assertTrue("public photo must be listed after view-recreated permission grant", labels.any { it.contains(publicImg.name) })
        } finally {
            publicSubDir.deleteRecursively()
        }
    }

    @Test
    @Suppress("DEPRECATION")
    fun `R4-11 Activity recreation while storage permission is in flight preserves editor and handles permission result`() {
        val tag = "r411_act_${UUID.randomUUID()}"
        val avatarsDir = app.getExternalFilesDir("avatars")!!.apply { mkdirs() }
        avatarsDir.listFiles()?.forEach { it.delete() }
        val picturesDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES).apply { mkdirs() }
        val publicSubDir = File(picturesDir, tag).apply { mkdirs() }
        val publicImg = File(publicSubDir, "activity_recreate_public.jpg")
        writeValidTestPng(publicImg)
        shadowOf(realApp).denyPermissions(Manifest.permission.READ_EXTERNAL_STORAGE)

        try {
            val (ac, fragment) = attachRecreatingFragment()
            val activity = ac.get()
            val root = fragment.requireView()

            root.findViewById<View>(R.id.exec_btn_add_device).performClick()
            shadowOf(activity.mainLooper).idle()
            root.findViewById<EditText>(R.id.exec_editor_driver_name).setText("Jordan")
            root.findViewById<EditText>(R.id.exec_editor_device_label).setText("Galaxy S25")
            root.findViewById<View>(R.id.exec_editor_choose_photo).performClick()

            val permReq = waitForPermissionRequest(activity)
            assertNotNull("storage permission must be in flight", permReq)

            // Recreate the full Activity + Fragment while the permission request is in flight.
            ac.recreate()
            val recreatedActivity = ac.get()
            shadowOf(recreatedActivity.mainLooper).idle()
            val recreatedFragment = recreatedActivity.supportFragmentManager
                .findFragmentByTag(RecreatingHostActivity.FRAGMENT_TAG) as ExecutiveLauncherFragment
            val recreatedRoot = recreatedFragment.requireView()

            assertEquals(View.VISIBLE, recreatedRoot.findViewById<View>(R.id.exec_panel_editor).visibility)
            assertEquals("Jordan", recreatedRoot.findViewById<EditText>(R.id.exec_editor_driver_name).text.toString())
            assertEquals("Galaxy S25", recreatedRoot.findViewById<EditText>(R.id.exec_editor_device_label).text.toString())

            // Deliver the permission result to the recreated Activity.
            shadowOf(realApp).grantPermissions(Manifest.permission.READ_EXTERNAL_STORAGE)
            recreatedActivity.onRequestPermissionsResult(
                permReq!!.requestCode,
                arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE),
                intArrayOf(PackageManager.PERMISSION_GRANTED),
            )

            val dialog = waitForLocalPhotoDialog(recreatedActivity, recreatedFragment)
            assertNotNull("permission result delivered after Activity recreation must still open chooser dialog", dialog)
            val labels = dialogItemLabels(dialog!!)
            assertTrue("public photo must be listed after Activity-recreated permission grant", labels.any { it.contains(publicImg.name) })
        } finally {
            publicSubDir.deleteRecursively()
        }
    }

    companion object {
        private const val ASYNC_WAIT_TIMEOUT_MS = 10_000L
    }
}
