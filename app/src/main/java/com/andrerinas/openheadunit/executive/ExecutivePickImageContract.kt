// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.executive

import android.Manifest
import android.app.Activity
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.activity.result.contract.ActivityResultContract
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import java.io.File
import java.io.IOException
import java.util.Locale

/** Unified local/MediaStore avatar option returned by [ExecutivePickImageContract.findLocalFallbackImageChoices]. */
data class LocalImageChoice(
    val label: String,
    val uri: Uri,
)

/**
 * KSW-resilient image picker contract for Executive Launcher driver avatars.
 *
 * Some KSW/Android headunit ROMs omit or restrict `ACTION_OPEN_DOCUMENT` (`DocumentsUI`),
 * causing `ActivityResultContracts.OpenDocument` to throw `ActivityNotFoundException`.
 * Callers should check [resolveBestPickerIntent] before launching and fall back to
 * [findLocalFallbackImages] when no picker activity resolves or launching fails.
 */
class ExecutivePickImageContract : ActivityResultContract<Unit, Uri?>() {

    override fun createIntent(context: Context, input: Unit): Intent =
        resolveBestPickerIntent(context) ?: actionGetContentIntent()

    override fun parseResult(resultCode: Int, intent: Intent?): Uri? =
        if (resultCode == Activity.RESULT_OK) intent?.data else null

    companion object {
        const val DEFAULT_MAX_FALLBACK_IMAGES: Int = 50
        private const val FALLBACK_SCAN_MAX_DEPTH: Int = 2
        private val IMAGE_EXTENSIONS: Set<String> = setOf("jpg", "jpeg", "png", "webp")

        /**
         * Returns the highest-priority image picker intent that resolves to an activity on this
         * device, or `null` if none resolve.
         *
         * Priority order:
         * 1. [Intent.ACTION_GET_CONTENT] (MIME type for images, `CATEGORY_OPENABLE`)
         * 2. [Intent.ACTION_OPEN_DOCUMENT] (MIME type for images, `CATEGORY_OPENABLE`, API 19+)
         * 3. [Intent.ACTION_PICK] ([MediaStore.Images.Media.EXTERNAL_CONTENT_URI])
         */
        fun resolveBestPickerIntent(context: Context): Intent? {
            val pm = context.packageManager ?: return null
            val candidates = ArrayList<Intent>(3)
            candidates.add(actionGetContentIntent())
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT) {
                candidates.add(actionOpenDocumentIntent())
            }
            candidates.add(actionPickIntent())

            for (intent in candidates) {
                val resolved = try {
                    intent.resolveActivity(pm) != null
                } catch (_: SecurityException) {
                    false
                } catch (_: RuntimeException) {
                    false
                }
                if (resolved) return intent
            }
            return null
        }

        /**
         * Returns the runtime permission currently missing for reading public device photos
         * (`MediaStore`, `DIRECTORY_PICTURES`, `DIRECTORY_DOWNLOADS`), or `null` when public photo
         * access is already granted or not runtime-gated on this SDK/manifest.
         */
        fun missingPublicPhotoPermission(context: Context): String? {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return null
            val permission = when {
                Build.VERSION.SDK_INT <= Build.VERSION_CODES.S_V2 -> Manifest.permission.READ_EXTERNAL_STORAGE
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> {
                    if (!isPermissionDeclared(context, Manifest.permission.READ_MEDIA_IMAGES)) {
                        return null
                    }
                    Manifest.permission.READ_MEDIA_IMAGES
                }
                else -> return null
            }
            return if (ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED) {
                null
            } else {
                permission
            }
        }

        @RequiresApi(Build.VERSION_CODES.TIRAMISU)
        private fun isPermissionDeclared(context: Context, permission: String): Boolean = try {
            val info = context.packageManager?.getPackageInfo(
                context.packageName,
                PackageManager.PackageInfoFlags.of(PackageManager.GET_PERMISSIONS.toLong()),
            )
            info?.requestedPermissions?.any { it == permission } == true
        } catch (_: Exception) {
            false
        }

        /**
         * Returns a unified, deduplicated, newest-first list of local avatar images using both
         * `MediaStore.Images.Media.EXTERNAL_CONTENT_URI` (`content://` URIs, working under Android 10+
         * Scoped Storage) and direct filesystem scanning (`getExternalFilesDir("avatars")`,
         * `DIRECTORY_PICTURES`, `DIRECTORY_DOWNLOADS`).
         *
         * When [includePublicStorage] is `false`, only app-private avatar storage
         * (`getExternalFilesDir("avatars")`) is scanned.
         *
         * Callers should run this on a background thread (`Dispatchers.IO`).
         */
        fun findLocalFallbackImageChoices(
            context: Context,
            maxCount: Int = DEFAULT_MAX_FALLBACK_IMAGES,
            includePublicStorage: Boolean = true,
        ): List<LocalImageChoice> {
            if (maxCount <= 0) return emptyList()
            val mediaEntries = if (includePublicStorage) queryMediaStoreImages(context, maxCount) else emptyList()
            val fileEntries = findLocalFallbackImages(
                context = context,
                maxCount = maxCount,
                includePublicStorage = includePublicStorage,
            ).map { file ->
                val label = file.parentFile?.name?.let { "$it/${file.name}" } ?: file.name
                val pathKey = canonicalPathOrAbsolute(file)
                FallbackEntry(
                    choice = LocalImageChoice(label = label, uri = Uri.fromFile(file)),
                    modifiedMs = safeLastModified(file),
                    dedupPath = pathKey,
                )
            }
            return mergeFallbackChoices(mediaEntries, fileEntries, maxCount)
        }

        internal data class FallbackEntry(
            val choice: LocalImageChoice,
            val modifiedMs: Long,
            val dedupPath: String? = null,
        )

        internal fun mergeFallbackChoices(
            mediaEntries: List<FallbackEntry>,
            fileEntries: List<FallbackEntry>,
            maxCount: Int,
        ): List<LocalImageChoice> {
            if (maxCount <= 0) return emptyList()
            val seenUris = HashSet<String>()
            val seenPaths = HashSet<String>()
            val merged = ArrayList<FallbackEntry>(mediaEntries.size + fileEntries.size)
            // Prefer MediaStore content:// entries over duplicate file:// entries for the same path.
            for (entry in mediaEntries) {
                val uriKey = entry.choice.uri.toString()
                if (!seenUris.add(uriKey)) continue
                if (entry.dedupPath != null && !seenPaths.add(entry.dedupPath)) continue
                merged.add(entry)
            }
            for (entry in fileEntries) {
                val uriKey = entry.choice.uri.toString()
                if (!seenUris.add(uriKey)) continue
                if (entry.dedupPath != null && !seenPaths.add(entry.dedupPath)) continue
                merged.add(entry)
            }
            merged.sortWith(
                compareByDescending<FallbackEntry> { it.modifiedMs }
                    .thenBy { it.choice.label.lowercase(Locale.ROOT) },
            )
            return merged.take(maxCount).map { it.choice }
        }

        @Suppress("DEPRECATION")
        private fun queryMediaStoreImages(
            context: Context,
            maxCount: Int,
        ): List<FallbackEntry> {
            val resolver = try {
                context.contentResolver
            } catch (_: RuntimeException) {
                null
            } ?: return emptyList()

            val projection = arrayOf(
                MediaStore.Images.Media._ID,
                MediaStore.Images.Media.DISPLAY_NAME,
                MediaStore.Images.Media.DATE_MODIFIED,
                MediaStore.Images.Media.MIME_TYPE,
                MediaStore.Images.Media.BUCKET_DISPLAY_NAME,
                MediaStore.Images.Media.DATA,
            )
            val sortOrder = "${MediaStore.Images.Media.DATE_MODIFIED} DESC"
            val results = ArrayList<FallbackEntry>()
            try {
                resolver.query(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    projection,
                    null,
                    null,
                    sortOrder,
                )?.use { cursor ->
                    val idIdx = cursor.getColumnIndex(MediaStore.Images.Media._ID)
                    val nameIdx = cursor.getColumnIndex(MediaStore.Images.Media.DISPLAY_NAME)
                    val modIdx = cursor.getColumnIndex(MediaStore.Images.Media.DATE_MODIFIED)
                    val mimeIdx = cursor.getColumnIndex(MediaStore.Images.Media.MIME_TYPE)
                    val bucketIdx = cursor.getColumnIndex(MediaStore.Images.Media.BUCKET_DISPLAY_NAME)
                    val dataIdx = cursor.getColumnIndex(MediaStore.Images.Media.DATA)
                    if (idIdx < 0) return emptyList()

                    while (cursor.moveToNext() && results.size < maxCount) {
                        val id = cursor.getLong(idIdx)
                        val displayName = if (nameIdx >= 0) cursor.getString(nameIdx).orEmpty() else ""
                        val mime = if (mimeIdx >= 0) cursor.getString(mimeIdx).orEmpty().lowercase(Locale.ROOT) else ""
                        val rawData = if (dataIdx >= 0) cursor.getString(dataIdx) else null
                        if (!isSupportedMediaItem(mime, displayName, rawData)) continue

                        val safeName = displayName.ifBlank {
                            rawData?.let { File(it).name }?.takeIf { it.isNotBlank() } ?: "image_$id"
                        }
                        val bucket = if (bucketIdx >= 0) cursor.getString(bucketIdx) else null
                        val label = bucket?.takeIf { it.isNotBlank() }?.let { "$it/$safeName" } ?: safeName
                        val rawMod = if (modIdx >= 0) cursor.getLong(modIdx) else 0L
                        val modifiedMs = if (rawMod in 1L..99_999_999_999L) rawMod * 1000L else rawMod.coerceAtLeast(0L)
                        val dedupPath = rawData?.takeIf { it.isNotBlank() }?.let { canonicalPathOrAbsolute(File(it)) }
                        val uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)
                        results.add(FallbackEntry(LocalImageChoice(label, uri), modifiedMs, dedupPath))
                    }
                }
            } catch (_: SecurityException) {
                return emptyList()
            } catch (_: RuntimeException) {
                return emptyList()
            }
            return results
        }

        private val IMAGE_MIME_TYPES: Set<String> = setOf(
            "image/jpeg",
            "image/jpg",
            "image/png",
            "image/webp",
        )

        private fun isSupportedMediaItem(mime: String, displayName: String, rawPath: String?): Boolean {
            if (mime in IMAGE_MIME_TYPES) return true
            if (displayName.isNotEmpty() && isSupportedFileName(displayName)) return true
            if (!rawPath.isNullOrEmpty() && isSupportedFileName(rawPath)) return true
            return false
        }

        private fun canonicalPathOrAbsolute(file: File): String = try {
            file.canonicalPath
        } catch (_: IOException) {
            file.absolutePath
        } catch (_: SecurityException) {
            file.absolutePath
        }

        /**
         * Scans standard local image directories for fallback avatar images when no system picker
         * activity is available.
         *
         * Scanned roots (depth bounded to 2):
         * - `context.getExternalFilesDir("avatars")`
         * - `Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES)`
         * - `Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)`
         *
         * Filters to readable regular files matching `.jpg`, `.jpeg`, `.png`, or `.webp`
         * (case-insensitive), deduplicates by canonical path, sorts newest-first by
         * [File.lastModified], and caps the result at [maxCount].
         */
        @Suppress("DEPRECATION")
        fun findLocalFallbackImages(
            context: Context,
            maxCount: Int = DEFAULT_MAX_FALLBACK_IMAGES,
            includePublicStorage: Boolean = true,
        ): List<File> {
            if (maxCount <= 0) return emptyList()
            val roots = ArrayList<File>(3)
            safeDir { context.getExternalFilesDir("avatars") }?.let { roots.add(it) }
            if (includePublicStorage) {
                safeDir { Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES) }?.let { roots.add(it) }
                safeDir { Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS) }?.let { roots.add(it) }
            }
            return scanDirectoriesForImages(roots, maxCount = maxCount, maxDepth = FALLBACK_SCAN_MAX_DEPTH)
        }

        internal fun scanDirectoriesForImages(
            roots: List<File>,
            maxCount: Int = DEFAULT_MAX_FALLBACK_IMAGES,
            maxDepth: Int = FALLBACK_SCAN_MAX_DEPTH,
        ): List<File> {
            if (maxCount <= 0) return emptyList()
            val seenCanonicalFiles = HashSet<String>()
            val seenCanonicalDirs = HashSet<String>()
            val found = ArrayList<File>()
            for (root in roots) {
                scanDirectory(
                    dir = root,
                    depth = 0,
                    maxDepth = maxDepth,
                    seenCanonicalDirs = seenCanonicalDirs,
                    seenCanonicalFiles = seenCanonicalFiles,
                    out = found,
                )
            }
            found.sortWith(
                compareByDescending<File> { safeLastModified(it) }
                    .thenBy { it.name.lowercase(Locale.ROOT) },
            )
            return if (found.size > maxCount) found.subList(0, maxCount) else found
        }

        private fun safeDir(provider: () -> File?): File? = try {
            provider()
        } catch (_: SecurityException) {
            null
        } catch (_: RuntimeException) {
            null
        }

        private fun scanDirectory(
            dir: File,
            depth: Int,
            maxDepth: Int,
            seenCanonicalDirs: MutableSet<String>,
            seenCanonicalFiles: MutableSet<String>,
            out: MutableList<File>,
        ) {
            if (depth > maxDepth) return
            val isDir = try {
                dir.exists() && dir.isDirectory
            } catch (_: SecurityException) {
                return
            }
            if (!isDir) return

            val dirKey = try {
                dir.canonicalPath
            } catch (_: IOException) {
                dir.absolutePath
            } catch (_: SecurityException) {
                dir.absolutePath
            }
            if (!seenCanonicalDirs.add(dirKey)) return

            val entries = try {
                dir.listFiles()
            } catch (_: SecurityException) {
                return
            } ?: return

            for (entry in entries) {
                try {
                    if (entry.isDirectory) {
                        if (depth < maxDepth) {
                            scanDirectory(entry, depth + 1, maxDepth, seenCanonicalDirs, seenCanonicalFiles, out)
                        }
                    } else if (entry.isFile && entry.canRead() && isSupportedImage(entry)) {
                        val fileKey = try {
                            entry.canonicalPath
                        } catch (_: IOException) {
                            entry.absolutePath
                        }
                        if (seenCanonicalFiles.add(fileKey)) {
                            out.add(entry)
                        }
                    }
                } catch (_: SecurityException) {
                    // Ignore unreadable entries on restricted storage mounts.
                }
            }
        }

        private fun isSupportedImage(file: File): Boolean = isSupportedFileName(file.name)

        private fun isSupportedFileName(name: String): Boolean {
            val dot = name.lastIndexOf('.')
            if (dot < 0 || dot == name.length - 1) return false
            val ext = name.substring(dot + 1).lowercase(Locale.ROOT)
            return ext in IMAGE_EXTENSIONS
        }

        private fun safeLastModified(file: File): Long = try {
            file.lastModified()
        } catch (_: SecurityException) {
            0L
        }

        private fun actionGetContentIntent(): Intent =
            Intent(Intent.ACTION_GET_CONTENT).apply {
                type = "image/*"
                addCategory(Intent.CATEGORY_OPENABLE)
            }

        @RequiresApi(Build.VERSION_CODES.KITKAT)
        private fun actionOpenDocumentIntent(): Intent =
            Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                type = "image/*"
                addCategory(Intent.CATEGORY_OPENABLE)
            }

        private fun actionPickIntent(): Intent =
            Intent(Intent.ACTION_PICK, MediaStore.Images.Media.EXTERNAL_CONTENT_URI)
    }
}
