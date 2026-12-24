package com.andrerinas.openheadunit.connection.carplaynative

import android.app.Application
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ResolveInfo
import android.os.Build
import android.os.Looper
import com.andrerinas.openheadunit.R
import com.andrerinas.openheadunit.utils.AppLog
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.shadows.ShadowToast
import java.io.File
import java.util.Base64

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [Build.VERSION_CODES.Q])
@ConscryptMode(ConscryptMode.Mode.OFF)
class Up07IdentityImportFallbackTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val oldLogger = AppLog.LOGGER
    private val logs = mutableListOf<String>()

    @Before
    fun setUp() {
        logs.clear()
        AppLog.LOGGER = object : AppLog.Logger {
            override fun println(priority: Int, tag: String, msg: String) {
                logs += msg
            }
        }
    }

    @After
    fun tearDown() {
        AppLog.LOGGER = oldLogger
    }

    @Test
    fun `picker present uses system OPEN_DOCUMENT and never falls back`() {
        val openDoc = Intent(Intent.ACTION_OPEN_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType("*/*")
        val resolveInfo = ResolveInfo().apply {
            activityInfo = ActivityInfo().apply {
                packageName = "com.android.documentsui"
                name = "com.android.documentsui.picker.PickActivity"
            }
        }
        @Suppress("DEPRECATION")
        shadowOf(app.packageManager).addResolveInfoForIntent(openDoc, resolveInfo)

        val canResolve = CarPlayIdentityLocalFiles.canResolveOpenDocument(app)
        assertTrue(canResolve)
        assertEquals(
            CarPlayIdentityLocalFiles.PickerStrategy.OPEN_DOCUMENT,
            CarPlayIdentityLocalFiles.chooseStrategy(Build.VERSION.SDK_INT, canResolve),
        )
    }

    @Test
    fun `picker missing uses LOCAL_FALLBACK`() {
        // Fresh Robolectric PackageManager has no ACTION_OPEN_DOCUMENT handler registered.
        val canResolve = CarPlayIdentityLocalFiles.canResolveOpenDocument(app)
        assertFalse(canResolve)
        assertEquals(
            CarPlayIdentityLocalFiles.PickerStrategy.LOCAL_FALLBACK,
            CarPlayIdentityLocalFiles.chooseStrategy(Build.VERSION.SDK_INT, canResolve),
        )
    }

    @Test
    fun `permission denied shows a clear message, never crashes, and still invokes safe fallback`() {
        var opened = false
        CarPlayIdentityLocalPickerDialog.handleStoragePermissionResult(
            context = app,
            granted = false,
            onOpenPicker = {
                opened = true
                // Even if an unreadable folder throws SecurityException, findCandidateFiles never crashes.
                val restrictedDir = object : File(tmp.root, "restricted") {
                    override fun exists(): Boolean = true
                    override fun isDirectory(): Boolean = true
                    override fun canRead(): Boolean = true
                    override fun listFiles(): Array<File>? = throw SecurityException("permission denied")
                }
                assertTrue(CarPlayIdentityLocalFiles.findCandidateFiles(listOf(restrictedDir)).isEmpty())
            },
        )
        shadowOf(Looper.getMainLooper()).idle()

        assertTrue(opened)
        val toastText = ShadowToast.getTextOfLatestToast()
        assertNotNull(toastText)
        assertEquals(app.getString(R.string.carplay_native_import_storage_denied), toastText)
        assertTrue(toastText.contains("AutoLink"))
        assertFalse(toastText.contains("Open Headunit", ignoreCase = true))
    }

    @Test
    fun `empty folder returns no candidate files and lists pk8 and p8 when present`() {
        val emptyDir = tmp.newFolder("empty")
        assertTrue(CarPlayIdentityLocalFiles.findCandidateFiles(listOf(emptyDir)).isEmpty())

        val keyPk8 = File(emptyDir, "device.pk8").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
        val keyP8 = File(emptyDir, "device.p8").apply { writeBytes(byteArrayOf(5, 6, 7, 8)) }
        val found = CarPlayIdentityLocalFiles.findCandidateFiles(listOf(emptyDir))
        assertEquals(setOf(keyPk8.canonicalPath, keyP8.canonicalPath), found.map { it.canonicalPath }.toSet())
        // Neither full path nor file contents appear in logs.
        assertTrue(logs.none { emptyDir.absolutePath in it })
    }

    @Test
    fun `damaged file is rejected cleanly without crashing or logging contents or paths`() {
        val secretMarker = "PRIVATE_KEY_SENTINEL_DO_NOT_LOG"
        val damagedBytes = "-----BEGIN PRIVATE KEY-----\n$secretMarker\nCORRUPT".toByteArray()
        val damagedFile = File(tmp.newFolder("damaged"), "broken.pk8").apply { writeBytes(damagedBytes) }

        val result = CarPlayIdentityImport.parseFiles(
            listOf(damagedFile.readBytes()),
            base64 = { Base64.getDecoder().decode(it) },
        )
        assertTrue(
            "expected Corrupt or WrongFormat, got $result",
            result == CarPlayIdentityImport.Result.Corrupt || result == CarPlayIdentityImport.Result.WrongFormat,
        )
        assertTrue(logs.none { secretMarker in it || damagedFile.absolutePath in it })
    }
}
