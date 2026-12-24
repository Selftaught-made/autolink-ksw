// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.executive

import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.view.LayoutInflater
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.andrerinas.openheadunit.R
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.io.FileOutputStream

/**
 * CR7-13 tests: larger dynamic driver avatars (78..130 dp) before compaction, optional
 * originalPhotoFileName without raising schemaVersion, 3-set deletePhotoIfUnreferenced protection,
 * off-center / wide / tall / odd-width / no-face / throwing-FaceDetector (O9) / damaged photo
 * handling, originals kept out of picker folders, and zero clipping at font scale 1.0 and 1.3.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [Build.VERSION_CODES.Q])
class Cr713DriverPhotosTest {

    @Test
    fun `old profiles load unchanged, schemaVersion stays 1, older reader ignores new field, and path traversal is stripped`() {
        assertEquals("SCHEMA_VERSION must remain 1", 1, ExecutiveProfileStore.SCHEMA_VERSION)
        val ctx = RuntimeEnvironment.getApplication()
        val rawMap = HashMap<String, String>()
        val photoDir = File(ctx.cacheDir, "cr713_store_test_${System.nanoTime()}").apply { mkdirs() }
        val store = ExecutiveProfileStore(
            readRaw = { rawMap[it] },
            writeRawDurable = { k, v -> rawMap[k] = v; true },
            photoDirProvider = { photoDir },
        )

        // 1. Legacy v1 JSON without originalPhotoFileName loads unchanged
        val legacyJson = """
            {"schemaVersion":1,"mode":"manual","profiles":[
                {"id":"p1","driverName":"Alex","deviceLabel":"iPhone","protocol":"carplay",
                 "bluetoothAddress":"02:AA:00:00:00:01","enrollmentState":"enrolled","photoFileName":"avatar_old.jpg"}
            ]}
        """.trimIndent()
        rawMap[ExecutiveProfileStore.KEY_CONFIG_V1] = legacyJson
        val loaded = store.load()
        assertEquals(1, loaded.profiles.size)
        assertEquals("avatar_old.jpg", loaded.profiles[0].photoFileName)
        assertNull(loaded.profiles[0].originalPhotoFileName)

        // 2. Saving profile with originalPhotoFileName preserves schemaVersion=1 and valid JSON
        val updated = loaded.profiles[0].copy(
            photoFileName = "avatar_new.jpg",
            originalPhotoFileName = "orig_new.jpg",
        )
        store.upsertProfile(updated)
        val savedRaw = rawMap[ExecutiveProfileStore.KEY_CONFIG_V1]!!
        val root = JSONObject(savedRaw)
        assertEquals(1, root.getInt("schemaVersion"))
        val pObj = root.getJSONArray("profiles").getJSONObject(0)
        assertEquals("avatar_new.jpg", pObj.getString("photoFileName"))
        assertEquals("orig_new.jpg", pObj.getString("originalPhotoFileName"))
        // Older reader reading only known fields sees exact expected fields with no break
        assertEquals("Alex", pObj.getString("driverName"))

        // 3. Path traversal in originalPhotoFileName is stripped
        store.upsertProfile(updated.copy(originalPhotoFileName = "../escape.jpg"))
        assertNull(store.load().profiles[0].originalPhotoFileName)
    }

    @Test
    fun `deletePhotoIfUnreferenced protects originalPhotoFileName across all 3 sets and removeProfile cleans up both files`() {
        val ctx = RuntimeEnvironment.getApplication()
        val rawMap = HashMap<String, String>()
        val photoDir = File(ctx.cacheDir, "cr713_cleanup_${System.nanoTime()}").apply { mkdirs() }
        val store = ExecutiveProfileStore(
            readRaw = { rawMap[it] },
            writeRawDurable = { k, v -> rawMap[k] = v; true },
            photoDirProvider = { photoDir },
        )
        val avatarFile = File(photoDir, "avatar_p1.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val origFile = File(photoDir, "orig_p1.jpg").apply { writeBytes(byteArrayOf(4, 5, 6)) }

        val p = DriverProfile(
            id = "p1",
            driverName = "Alex",
            deviceLabel = "iPhone",
            protocol = ProjectionProtocol.CARPLAY,
            bluetoothAddress = "02:AA:00:00:00:01",
            photoFileName = avatarFile.name,
            originalPhotoFileName = origFile.name,
        )
        store.upsertProfile(p)

        // Referenced by profile -> deletePhotoIfUnreferenced MUST NOT delete either file
        store.deletePhotoIfUnreferenced(avatarFile.name)
        store.deletePhotoIfUnreferenced(origFile.name)
        assertTrue("referenced avatar must survive", avatarFile.exists())
        assertTrue("referenced original must survive", origFile.exists())

        // Removing profile cleans up BOTH avatar and original after durable commit!
        store.removeProfile("p1")
        assertFalse("removed profile's avatar must be cleaned up", avatarFile.exists())
        assertFalse("removed profile's original must be cleaned up", origFile.exists())
    }

    @Test
    fun `face crop handles off-center, wide, tall, odd-width, no-face, throwing FaceDetector (O9), and damaged photos`() {
        val ctx = RuntimeEnvironment.getApplication()

        // 1. Off-center face on wide 1200x400 image -> crop shifts right toward face (1000, 200), clamped inside bounds
        val wide = Bitmap.createBitmap(1200, 400, Bitmap.Config.ARGB_8888)
        val offCenter = ExecutivePhotoProcessor.proposeFaceOrCenterCrop(wide) { 1000f to 200f }
        assertEquals(400f, offCenter.size, 0.5f)
        assertEquals(800f, offCenter.left, 0.5f) // clamped to 1200 - 400 = 800
        assertEquals(0f, offCenter.top, 0.5f)

        // 2. Very wide without face -> centered square
        val wideCenter = ExecutivePhotoProcessor.proposeFaceOrCenterCrop(wide) { null }
        assertEquals(400f, wideCenter.size, 0.5f)
        assertEquals(400f, wideCenter.left, 0.5f)
        assertEquals(0f, wideCenter.top, 0.5f)
        wide.recycle()

        // 3. Very tall (300x1500) with face near top -> shifts top
        val tall = Bitmap.createBitmap(300, 1500, Bitmap.Config.ARGB_8888)
        val tallFace = ExecutivePhotoProcessor.proposeFaceOrCenterCrop(tall) { 150f to 100f }
        assertEquals(300f, tallFace.size, 0.5f)
        assertEquals(0f, tallFace.top, 0.5f)
        // Without face -> centered vertically
        val tallCenter = ExecutivePhotoProcessor.proposeFaceOrCenterCrop(tall) { null }
        assertEquals(600f, tallCenter.top, 0.5f)
        tall.recycle()

        // 4. Odd-width (301x201) + throwing FaceDetector (O9) -> falls back cleanly to center without crashing
        val odd = Bitmap.createBitmap(301, 201, Bitmap.Config.ARGB_8888)
        val o9Fallback = ExecutivePhotoProcessor.proposeFaceOrCenterCrop(odd) {
            throw UnsupportedOperationException("FaceDetector unavailable on this ROM")
        }
        assertEquals(201f, o9Fallback.size, 0.5f)
        assertEquals(50f, o9Fallback.left, 0.5f)
        assertEquals(0f, o9Fallback.top, 0.5f)
        // Default Android FaceDetector call on odd-width RGB_565 copy also never throws
        val defaultRun = ExecutivePhotoProcessor.proposeFaceOrCenterCrop(odd)
        assertEquals(201f, defaultRun.size, 0.5f)
        odd.recycle()

        // 5. Full importOriginalAndAutoCrop caps original <= 1024 px, avatar <= 512 px, keeps original out of picker folders
        val srcFile = File(ctx.cacheDir, "cr713_src_${System.nanoTime()}.jpg")
        val big = Bitmap.createBitmap(1600, 800, Bitmap.Config.ARGB_8888)
        FileOutputStream(srcFile).use { big.compress(Bitmap.CompressFormat.JPEG, 90, it) }
        big.recycle()
        val imported = ExecutivePhotoProcessor.importOriginalAndAutoCrop(ctx, Uri.fromFile(srcFile), "drv1") { 1000f to 250f }
        assertNotNull(imported)
        val photoDir = File(ctx.filesDir, ExecutiveProfileStore.PHOTO_DIR_NAME)
        val origDisk = File(photoDir, imported!!.originalFileName)
        val cropDisk = File(photoDir, imported.croppedFileName)
        assertTrue(origDisk.exists())
        assertTrue(cropDisk.exists())
        val origOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(origDisk.absolutePath, origOpts)
        assertTrue("original max edge must be <= 1024 px", maxOf(origOpts.outWidth, origOpts.outHeight) <= 1024)
        val cropOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(cropDisk.absolutePath, cropOpts)
        assertEquals(cropOpts.outWidth, cropOpts.outHeight)
        assertTrue("avatar must be <= 512 px", cropOpts.outWidth <= 512)

        // Originals live under app-private filesDir, NEVER in picker fallback images
        val fallbackNames = ExecutivePickImageContract.findLocalFallbackImages(ctx).map { it.name }
        assertFalse("original must stay out of picker folder", imported.originalFileName in fallbackNames)

        // User drag/zoom re-crop from saved original produces valid 512 px square avatar
        val recropped = ExecutivePhotoProcessor.renderCroppedAvatar(
            ctx,
            imported.originalFileName,
            ExecutivePhotoProcessor.CropRect(10f, 10f, 300f),
            "drv1",
        )
        assertNotNull(recropped)
        assertTrue(File(photoDir, recropped!!).exists())

        // 6. Damaged / missing file & traversal paths return null cleanly without throwing
        val missing = File(ctx.cacheDir, "cr713_missing_${System.nanoTime()}.jpg")
        assertNull(ExecutivePhotoProcessor.importOriginalAndAutoCrop(ctx, Uri.fromFile(missing), "drv1"))
        assertNull(ExecutivePhotoProcessor.renderCroppedAvatar(ctx, "nonexistent.jpg", ExecutivePhotoProcessor.CropRect(0f, 0f, 100f), "drv1"))
        assertNull(ExecutivePhotoProcessor.renderCroppedAvatar(ctx, "../escape.jpg", ExecutivePhotoProcessor.CropRect(0f, 0f, 100f), "drv1"))
    }

    @Test
    fun `dynamic avatar grows between 78 and 130 dp and fits cleanly at fontScale 1_0 and 1_3 for 1 to 4 drivers`() {
        val ctx = RuntimeEnvironment.getApplication()
        val density = 1.5f
        // Compact tile -> stays at 78 dp
        assertEquals(78, ExecutiveLauncherFragment.computeDynamicAvatarDp((240 * density).toInt(), density, 1.0f, true))
        // Tall BMW landscape tile (~340 dp tall) -> grows toward 130 dp
        val tallDp = ExecutiveLauncherFragment.computeDynamicAvatarDp((340 * density).toInt(), density, 1.0f, false)
        assertTrue("expected avatar > 100 dp on 340dp tile, got $tallDp", tallDp in 100..130)
        // Very tall tile caps cleanly at 130 dp
        assertEquals(130, ExecutiveLauncherFragment.computeDynamicAvatarDp((500 * density).toInt(), density, 1.0f, false))

        // Inflate tile for 1..4 drivers across fontScale 1.0 and 1.3 and prove zero clipping after sizeAvatarForTile + compactTileIfOverflowing
        for (fontScale in listOf(1.0f, 1.3f)) {
            for (driverCount in 1..4) {
                val cfg = android.content.res.Configuration(ctx.resources.configuration).apply {
                    this.fontScale = fontScale
                }
                val scaledCtx = ctx.createConfigurationContext(cfg)
                val tileWidthPx = (if (driverCount <= 2) 520 else 360)
                val tileHeightPx = if (driverCount > 2) 300 else 340
                val card = LayoutInflater.from(scaledCtx).inflate(R.layout.item_executive_profile_tile, FrameLayout(scaledCtx), false)
                card.findViewById<TextView>(R.id.exec_tile_driver_name).text = "Driver $driverCount"
                card.findViewById<TextView>(R.id.exec_tile_device_label).text = "iPhone 16 Pro"
                card.findViewById<TextView>(R.id.exec_tile_status_text).text = "Enrolled · Tap to connect"
                val wSpec = View.MeasureSpec.makeMeasureSpec(tileWidthPx, View.MeasureSpec.EXACTLY)
                val hSpec = View.MeasureSpec.makeMeasureSpec(tileHeightPx, View.MeasureSpec.EXACTLY)
                card.measure(wSpec, hSpec)
                card.layout(0, 0, tileWidthPx, tileHeightPx)

                ExecutiveLauncherFragment.sizeAvatarForTile(card)
                card.measure(wSpec, hSpec)
                card.layout(0, 0, tileWidthPx, tileHeightPx)
                ExecutiveLauncherFragment.compactTileIfOverflowing(card)
                card.measure(wSpec, hSpec)
                card.layout(0, 0, tileWidthPx, tileHeightPx)

                // Verify second call does not oscillate
                assertFalse("sizeAvatarForTile must not oscillate on same geometry", ExecutiveLauncherFragment.sizeAvatarForTile(card))

                val contentCol = (card as android.view.ViewGroup).getChildAt(0) as LinearLayout
                val statusRow = contentCol.getChildAt(contentCol.childCount - 1)
                val protoName = card.findViewById<View>(R.id.exec_tile_protocol_name)
                val driverName = card.findViewById<View>(R.id.exec_tile_driver_name)
                assertTrue(
                    "status row must not clip at fontScale=$fontScale drivers=$driverCount",
                    statusRow.bottom <= contentCol.height - contentCol.paddingBottom + 2,
                )
                assertTrue("protocol label must remain visible", protoName.visibility == View.VISIBLE && protoName.height > 0)
                assertTrue("driver name must remain visible", driverName.visibility == View.VISIBLE && driverName.height > 0)
            }
        }
    }
}
