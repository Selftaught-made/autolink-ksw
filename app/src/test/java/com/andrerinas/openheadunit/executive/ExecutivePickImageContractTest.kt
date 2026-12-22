// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.executive

import android.Manifest
import android.app.Activity
import android.app.Application
import android.content.ContentResolver
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.database.MatrixCursor
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import com.andrerinas.openheadunit.executive.ExecutivePickImageContract.Companion.FallbackEntry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.util.UUID
import kotlin.io.path.createTempDirectory

/**
 * Unit tests for [ExecutivePickImageContract] covering picker intent resolution priority,
 * safe handling of missing/throwing resolvers, result parsing, and local fallback discovery.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [29])
class ExecutivePickImageContractTest {

    private lateinit var app: Application
    private lateinit var contract: ExecutivePickImageContract
    private val cleanupTargets = mutableListOf<File>()

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication()
        contract = ExecutivePickImageContract()
    }

    @After
    fun tearDown() {
        cleanupTargets.asReversed().forEach { target ->
            target.deleteRecursively()
        }
        cleanupTargets.clear()
    }

    private fun registerResolver(intent: Intent, pkg: String, cls: String) {
        val resolveInfo = ResolveInfo().apply {
            activityInfo = ActivityInfo().apply {
                packageName = pkg
                name = cls
            }
        }
        shadowOf(app.packageManager).addResolveInfoForIntent(intent, resolveInfo)
    }

    private fun getContentIntent(): Intent =
        Intent(Intent.ACTION_GET_CONTENT).apply {
            type = "image/*"
            addCategory(Intent.CATEGORY_OPENABLE)
        }

    private fun openDocumentIntent(): Intent =
        Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            type = "image/*"
            addCategory(Intent.CATEGORY_OPENABLE)
        }

    private fun pickIntent(): Intent =
        Intent(Intent.ACTION_PICK, MediaStore.Images.Media.EXTERNAL_CONTENT_URI)

    @Test
    fun resolveBestPickerIntent_prefersActionGetContentOverOpenDocumentAndPick() {
        registerResolver(getContentIntent(), "com.example.getcontent", "com.example.getcontent.Picker")
        registerResolver(openDocumentIntent(), "com.example.docs", "com.example.docs.Picker")
        registerResolver(pickIntent(), "com.example.gallery", "com.example.gallery.Picker")

        val resolved = ExecutivePickImageContract.resolveBestPickerIntent(app)
        assertNotNull(resolved)
        assertEquals(Intent.ACTION_GET_CONTENT, resolved!!.action)
        assertEquals("image/*", resolved.type)
        assertTrue(resolved.hasCategory(Intent.CATEGORY_OPENABLE))

        val created = contract.createIntent(app, Unit)
        assertEquals(Intent.ACTION_GET_CONTENT, created.action)
    }

    @Test
    fun resolveBestPickerIntent_fallsBackToActionOpenDocumentWhenGetContentMissing() {
        registerResolver(openDocumentIntent(), "com.example.docs", "com.example.docs.Picker")
        registerResolver(pickIntent(), "com.example.gallery", "com.example.gallery.Picker")

        val resolved = ExecutivePickImageContract.resolveBestPickerIntent(app)
        assertNotNull(resolved)
        assertEquals(Intent.ACTION_OPEN_DOCUMENT, resolved!!.action)
        assertEquals("image/*", resolved.type)
        assertTrue(resolved.hasCategory(Intent.CATEGORY_OPENABLE))
    }

    @Test
    fun resolveBestPickerIntent_fallsBackToActionPickWhenGetContentAndOpenDocumentMissing() {
        registerResolver(pickIntent(), "com.example.gallery", "com.example.gallery.Picker")

        val resolved = ExecutivePickImageContract.resolveBestPickerIntent(app)
        assertNotNull(resolved)
        assertEquals(Intent.ACTION_PICK, resolved!!.action)
        assertEquals(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, resolved.data)
    }

    @Test
    fun resolveBestPickerIntent_returnsNullWhenNoPickerResolves_andCreateIntentStillReturnsFallback() {
        val resolved = ExecutivePickImageContract.resolveBestPickerIntent(app)
        assertNull(resolved)

        val fallback = contract.createIntent(app, Unit)
        assertEquals(Intent.ACTION_GET_CONTENT, fallback.action)
        assertEquals("image/*", fallback.type)
        assertTrue(fallback.hasCategory(Intent.CATEGORY_OPENABLE))
    }

    @Test
    fun resolveBestPickerIntent_handlesSecurityExceptionSafely() {
        val throwingPm = mock<PackageManager>()
        whenever(throwingPm.resolveActivity(any(), any<Int>())).doThrow(SecurityException("denied"))
        val ctx: Context = object : ContextWrapper(app) {
            override fun getPackageManager(): PackageManager = throwingPm
        }

        assertNull(ExecutivePickImageContract.resolveBestPickerIntent(ctx))
    }

    @Test
    fun parseResult_handlesOkWithUri_okWithNullData_andCanceled() {
        val expected = Uri.parse("content://com.example.provider/images/42")

        assertEquals(expected, contract.parseResult(Activity.RESULT_OK, Intent().apply { data = expected }))
        assertNull(contract.parseResult(Activity.RESULT_OK, Intent()))
        assertNull(contract.parseResult(Activity.RESULT_OK, null))
        assertNull(contract.parseResult(Activity.RESULT_CANCELED, Intent().apply { data = expected }))
    }

    @Test
    fun findLocalFallbackImages_discoversSupportedExtensions_ignoresOthers_sortsNewestFirst_andCapsMaxCount() {
        val root = createTempDirectory("exec_picker_fallback").toFile().also { cleanupTargets.add(it) }
        val otherRoot = createTempDirectory("exec_picker_fallback_2").toFile().also { cleanupTargets.add(it) }

        val jpg = File(root, "alpha.jpg").apply { writeBytes(byteArrayOf(1)); setLastModified(1_000L) }
        val jpeg = File(root, "bravo.JPEG").apply { writeBytes(byteArrayOf(2)); setLastModified(3_000L) }
        val subDir = File(root, "nested").apply { mkdirs() }
        val png = File(subDir, "charlie.png").apply { writeBytes(byteArrayOf(3)); setLastModified(4_000L) }
        val webp = File(otherRoot, "delta.WeBp").apply { writeBytes(byteArrayOf(4)); setLastModified(2_000L) }
        val deepDir = File(root, "d1/d2/d3").apply { mkdirs() }
        File(deepDir, "too_deep.jpg").apply { writeBytes(byteArrayOf(5)); setLastModified(9_000L) }

        // Ignored non-image files
        File(root, "notes.txt").writeText("ignore me")
        File(root, "doc.pdf").writeBytes(byteArrayOf(9))
        File(root, "anim.gif").writeBytes(byteArrayOf(9))
        File(root, "noext").writeBytes(byteArrayOf(9))

        val all = ExecutivePickImageContract.scanDirectoriesForImages(
            roots = listOf(root, root, otherRoot),
            maxCount = 50,
        )
        assertEquals(
            listOf(png.canonicalPath, jpeg.canonicalPath, webp.canonicalPath, jpg.canonicalPath),
            all.map { it.canonicalPath },
        )

        val capped = ExecutivePickImageContract.scanDirectoriesForImages(
            roots = listOf(root, otherRoot),
            maxCount = 2,
        )
        assertEquals(
            listOf(png.canonicalPath, jpeg.canonicalPath),
            capped.map { it.canonicalPath },
        )

        assertTrue(ExecutivePickImageContract.scanDirectoriesForImages(listOf(root), maxCount = 0).isEmpty())
    }

    @Test
    @Suppress("DEPRECATION")
    fun findLocalFallbackImages_publicApiScansAvatarsPicturesAndDownloads() {
        val tag = "exec_picker_${UUID.randomUUID()}"
        val avatarsDir = app.getExternalFilesDir("avatars")
        val picturesDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES)
        val downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)

        assertNotNull(avatarsDir)
        avatarsDir!!.mkdirs()
        picturesDir.mkdirs()
        downloadsDir.mkdirs()

        val avatarImg = File(avatarsDir, "$tag-a.png").also {
            it.writeBytes(byteArrayOf(1))
            it.setLastModified(3_000L)
            cleanupTargets.add(it)
        }
        val picDir = File(picturesDir, tag).also {
            it.mkdirs()
            cleanupTargets.add(it)
        }
        val picImg = File(picDir, "p.jpg").also {
            it.writeBytes(byteArrayOf(2))
            it.setLastModified(2_000L)
        }
        val dlDir = File(downloadsDir, tag).also {
            it.mkdirs()
            cleanupTargets.add(it)
        }
        val dlImg = File(dlDir, "d.webp").also {
            it.writeBytes(byteArrayOf(3))
            it.setLastModified(1_000L)
        }
        File(dlDir, "skip.txt").writeText("skip")

        val found = ExecutivePickImageContract.findLocalFallbackImages(app, maxCount = 50)
            .filter { it.canonicalPath in setOf(avatarImg.canonicalPath, picImg.canonicalPath, dlImg.canonicalPath) }

        assertEquals(
            listOf(avatarImg.canonicalPath, picImg.canonicalPath, dlImg.canonicalPath),
            found.map { it.canonicalPath },
        )
    }

    @Test
    @Suppress("DEPRECATION")
    fun mergeFallbackChoices_prefersMediaStoreOverDuplicateFile_sortsNewestFirst_andCapsMaxCount() {
        val dupPath = "/sdcard/Pictures/alex.jpg"
        val mediaUri = Uri.parse("content://media/external/images/media/42")
        val dupFileUri = Uri.fromFile(File(dupPath))
        val uniqueMedia = FallbackEntry(
            choice = LocalImageChoice("Camera/newest.jpg", Uri.parse("content://media/external/images/media/99")),
            modifiedMs = 5_000L,
            dedupPath = "/sdcard/DCIM/Camera/newest.jpg",
        )
        val dupMedia = FallbackEntry(
            choice = LocalImageChoice("Pictures/alex.jpg", mediaUri),
            modifiedMs = 3_000L,
            dedupPath = dupPath,
        )
        val dupFile = FallbackEntry(
            choice = LocalImageChoice("Pictures/alex.jpg", dupFileUri),
            modifiedMs = 3_000L,
            dedupPath = dupPath,
        )
        val avatarFile = FallbackEntry(
            choice = LocalImageChoice("avatars/saved.png", Uri.parse("file:///avatars/saved.png")),
            modifiedMs = 4_000L,
            dedupPath = "/avatars/saved.png",
        )

        val merged = ExecutivePickImageContract.mergeFallbackChoices(
            mediaEntries = listOf(uniqueMedia, dupMedia),
            fileEntries = listOf(dupFile, avatarFile),
            maxCount = 10,
        )
        assertEquals(
            listOf(
                LocalImageChoice("Camera/newest.jpg", Uri.parse("content://media/external/images/media/99")),
                LocalImageChoice("avatars/saved.png", Uri.parse("file:///avatars/saved.png")),
                LocalImageChoice("Pictures/alex.jpg", mediaUri),
            ),
            merged,
        )

        val capped = ExecutivePickImageContract.mergeFallbackChoices(
            mediaEntries = listOf(uniqueMedia, dupMedia),
            fileEntries = listOf(dupFile, avatarFile),
            maxCount = 2,
        )
        assertEquals(2, capped.size)
        assertEquals("Camera/newest.jpg", capped[0].label)
    }

    @Test
    @Suppress("DEPRECATION")
    fun findLocalFallbackImageChoices_queriesMediaStoreAndHandlesSecurityException() {
        val cursor = MatrixCursor(
            arrayOf(
                MediaStore.Images.Media._ID,
                MediaStore.Images.Media.DISPLAY_NAME,
                MediaStore.Images.Media.DATE_MODIFIED,
                MediaStore.Images.Media.MIME_TYPE,
                MediaStore.Images.Media.BUCKET_DISPLAY_NAME,
                MediaStore.Images.Media.DATA,
            )
        ).apply {
            addRow(arrayOf<Any?>(11L, "driver.jpg", 200L, "image/jpeg", "Pictures", "/sdcard/Pictures/driver.jpg"))
            addRow(arrayOf<Any?>(12L, "ignore.gif", 300L, "image/gif", "Pictures", "/sdcard/Pictures/ignore.gif"))
        }

        val resolver = mock<ContentResolver>()
        whenever(
            resolver.query(
                any<Uri>(),
                anyOrNull<Array<String>>(),
                anyOrNull<String>(),
                anyOrNull<Array<String>>(),
                anyOrNull<String>(),
            )
        ).thenReturn(cursor)
        val mediaCtx: Context = object : ContextWrapper(app) {
            override fun getContentResolver(): ContentResolver = resolver
        }

        val choices = ExecutivePickImageContract.findLocalFallbackImageChoices(mediaCtx, maxCount = 50)
        assertTrue(
            "expected MediaStore content URI for driver.jpg",
            choices.any { it.uri == Uri.parse("content://media/external/images/media/11") && it.label == "Pictures/driver.jpg" },
        )
        assertTrue(
            "unsupported GIF should be skipped",
            choices.none { it.label.contains("ignore.gif") },
        )

        // SecurityException must not crash and must return empty for MediaStore portion safely.
        val throwingResolver = mock<ContentResolver>()
        whenever(
            throwingResolver.query(
                any<Uri>(),
                anyOrNull<Array<String>>(),
                anyOrNull<String>(),
                anyOrNull<Array<String>>(),
                anyOrNull<String>(),
            )
        ).doThrow(SecurityException("denied"))
        val throwingCtx: Context = object : ContextWrapper(app) {
            override fun getContentResolver(): ContentResolver = throwingResolver
        }
        assertNotNull(ExecutivePickImageContract.findLocalFallbackImageChoices(throwingCtx, maxCount = 10))
    }

    @Test
    fun missingPublicPhotoPermission_api29TracksReadExternalStorageGrantState() {
        shadowOf(app).denyPermissions(Manifest.permission.READ_EXTERNAL_STORAGE)
        assertEquals(
            Manifest.permission.READ_EXTERNAL_STORAGE,
            ExecutivePickImageContract.missingPublicPhotoPermission(app),
        )

        shadowOf(app).grantPermissions(Manifest.permission.READ_EXTERNAL_STORAGE)
        assertNull(ExecutivePickImageContract.missingPublicPhotoPermission(app))
    }

    @Test
    @Config(sdk = [33])
    @Suppress("DEPRECATION")
    fun missingPublicPhotoPermission_api33ChecksDeclaredReadMediaImagesPermission() {
        // Manifest does not declare READ_MEDIA_IMAGES by default -> no ungrantable request returned.
        shadowOf(app).denyPermissions(Manifest.permission.READ_MEDIA_IMAGES)
        assertNull(ExecutivePickImageContract.missingPublicPhotoPermission(app))

        // When declared in PackageInfo and denied, READ_MEDIA_IMAGES is reported as missing.
        val pkgInfo = app.packageManager.getPackageInfo(app.packageName, PackageManager.GET_PERMISSIONS)
        val existingPerms = pkgInfo.requestedPermissions?.toMutableList() ?: mutableListOf()
        if (Manifest.permission.READ_MEDIA_IMAGES !in existingPerms) {
            existingPerms.add(Manifest.permission.READ_MEDIA_IMAGES)
        }
        pkgInfo.requestedPermissions = existingPerms.toTypedArray()
        shadowOf(app.packageManager).installPackage(pkgInfo)

        assertEquals(
            Manifest.permission.READ_MEDIA_IMAGES,
            ExecutivePickImageContract.missingPublicPhotoPermission(app),
        )

        shadowOf(app).grantPermissions(Manifest.permission.READ_MEDIA_IMAGES)
        assertNull(ExecutivePickImageContract.missingPublicPhotoPermission(app))
    }

    @Test
    @Suppress("DEPRECATION")
    fun findLocalFallbackImageChoices_includePublicStorageGatesPublicDirsAndMediaStore() {
        val tag = "exec_r411_${UUID.randomUUID()}"
        val avatarsDir = app.getExternalFilesDir("avatars")!!
        val picturesDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES)
        avatarsDir.mkdirs()
        picturesDir.mkdirs()

        val privateImg = File(avatarsDir, "$tag-private.png").also {
            it.writeBytes(byteArrayOf(1))
            it.setLastModified(2_000L)
            cleanupTargets.add(it)
        }
        val publicDir = File(picturesDir, tag).also {
            it.mkdirs()
            cleanupTargets.add(it)
        }
        val publicImg = File(publicDir, "public.jpg").also {
            it.writeBytes(byteArrayOf(2))
            it.setLastModified(3_000L)
        }

        val cursor = MatrixCursor(
            arrayOf(
                MediaStore.Images.Media._ID,
                MediaStore.Images.Media.DISPLAY_NAME,
                MediaStore.Images.Media.DATE_MODIFIED,
                MediaStore.Images.Media.MIME_TYPE,
                MediaStore.Images.Media.BUCKET_DISPLAY_NAME,
                MediaStore.Images.Media.DATA,
            )
        ).apply {
            addRow(arrayOf<Any?>(77L, "$tag-media.jpg", 400L, "image/jpeg", "Pictures", "/sdcard/Pictures/$tag-media.jpg"))
        }
        val resolver = mock<ContentResolver>()
        whenever(
            resolver.query(
                any<Uri>(),
                anyOrNull<Array<String>>(),
                anyOrNull<String>(),
                anyOrNull<Array<String>>(),
                anyOrNull<String>(),
            )
        ).thenReturn(cursor)
        val mediaCtx: Context = object : ContextWrapper(app) {
            override fun getContentResolver(): ContentResolver = resolver
        }

        val privateOnly = ExecutivePickImageContract.findLocalFallbackImageChoices(
            context = mediaCtx,
            maxCount = 50,
            includePublicStorage = false,
        )
        assertTrue(
            "private avatar must be included when includePublicStorage=false",
            privateOnly.any { it.label.endsWith(privateImg.name) },
        )
        assertFalse(
            "public Pictures photo must be excluded when includePublicStorage=false",
            privateOnly.any { it.label.endsWith(publicImg.name) },
        )
        assertFalse(
            "MediaStore item must be excluded when includePublicStorage=false",
            privateOnly.any { it.label.contains("$tag-media.jpg") },
        )

        val withPublic = ExecutivePickImageContract.findLocalFallbackImageChoices(
            context = mediaCtx,
            maxCount = 50,
            includePublicStorage = true,
        )
        assertTrue("private avatar must remain included", withPublic.any { it.label.endsWith(privateImg.name) })
        assertTrue("public Pictures photo must be included", withPublic.any { it.label.endsWith(publicImg.name) })
        assertTrue("MediaStore item must be included", withPublic.any { it.label.contains("$tag-media.jpg") })
    }
}
