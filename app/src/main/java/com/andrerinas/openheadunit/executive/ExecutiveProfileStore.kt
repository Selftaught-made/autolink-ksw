// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.executive

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import androidx.annotation.RequiresApi
import com.andrerinas.openheadunit.connection.wifi.MacAddressPolicy
import com.andrerinas.openheadunit.utils.AppLog
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * App-private transactional store for [ExecutiveConfig] and driver profile metadata.
 *
 * Design guarantees (R9, R10, R13):
 * - Durable synchronous `commit()` persistence returning write status; cache is NOT updated and old
 *   avatars are NOT deleted if durable disk commit fails!
 * - Rejects duplicate `(protocol, bluetoothAddress)`, `(protocol, wppDeviceId)`, and
 *   `(protocol, carPlayPairingId)` anchors across profiles.
 * - Changing a profile's Bluetooth anchor or protocol clears stale aliases AND invalidates
 *   `lastConnectedProfileId`/`lastConnectedAnchorAddress` and `preferredProfileId` pointing to that
 *   profile so a re-anchored tile can NEVER inherit another phone's Last Connected status (R9 / C6).
 * - Persists same-lifecycle [PersistedHoldState] (including wakeGeneration and finite budgets)
 *   so same-trip process recreation never drops hold (R10 / C4).
 */
class ExecutiveProfileStore internal constructor(
    private val readRaw: (String) -> String?,
    private val writeRawDurable: (String, String) -> Boolean,
    private val photoDirProvider: () -> File? = { null },
    private val readLegacyRaw: (String) -> String? = { null },
    private val persistExecutor: Executor = defaultPersistExecutor(),
) {
    internal class PersistTicket(
        val sequence: Long,
        val normalizedConfig: ExecutiveConfig,
        private val latch: CountDownLatch,
        private val resultRef: AtomicReference<Result<ExecutiveConfig>?>,
    ) {
        val isDone: Boolean get() = latch.count == 0L

        fun await(): Result<ExecutiveConfig> {
            latch.await()
            return resultRef.get() ?: Result.failure(IOException("Persistence interrupted"))
        }

        fun await(timeoutMs: Long): Result<ExecutiveConfig>? {
            if (!latch.await(timeoutMs.coerceAtLeast(0L), TimeUnit.MILLISECONDS)) return null
            return resultRef.get() ?: Result.failure(IOException("Persistence interrupted"))
        }
    }

    constructor(context: Context) : this(
        prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
        photoDirProvider = { File(context.applicationContext.filesDir, PHOTO_DIR_NAME) },
        readLegacyRaw = { key ->
            context.applicationContext
                .getSharedPreferences(LEGACY_PREFS_NAME, Context.MODE_PRIVATE)
                .getString(key, null)
        },
    )

    internal constructor(
        prefs: SharedPreferences,
        photoDirProvider: () -> File? = { null },
        legacyPrefs: SharedPreferences? = null,
        readLegacyRaw: (String) -> String? = { key -> legacyPrefs?.getString(key, null) },
        persistExecutor: Executor = defaultPersistExecutor(),
    ) : this(
        readRaw = { key -> prefs.getString(key, null) },
        writeRawDurable = { key, value -> prefs.edit().putString(key, value).commit() },
        photoDirProvider = photoDirProvider,
        readLegacyRaw = readLegacyRaw,
        persistExecutor = persistExecutor,
    )

    private val stateLock = Any()
    private var cached: ExecutiveConfig? = null
    private var lastPersistedEncoded: String? = null
    private var lastPersistedConfig: ExecutiveConfig? = null
    private var writeSeq: Long = 0L
    private var lastAppliedDiskSeq: Long = 0L
    /** Configs currently queued on [persistExecutor], so photo cleanup never deletes a queued reference. */
    private val pendingWriteConfigs = HashMap<Long, ExecutiveConfig>()

    internal fun lastDurableConfigOrFallback(fallback: ExecutiveConfig): ExecutiveConfig = synchronized(stateLock) {
        lastPersistedConfig ?: fallback
    }

    /** Warms initial load/migration asynchronously on [persistExecutor] without blocking Main. */
    internal fun preloadAsync() {
        runCatching { persistExecutor.execute { runCatching { load() } } }
    }

    fun load(): ExecutiveConfig {
        val (loadedResult, corruptBackupRaw, migrateEncoded) = synchronized(stateLock) {
            cached?.let { return it }
            val primaryRaw = readRaw(KEY_CONFIG_V1)
            val fromLegacy = primaryRaw.isNullOrBlank()
            val raw = if (fromLegacy) readLegacyRaw(KEY_CONFIG_V1) else primaryRaw
            var corruptRaw: String? = null
            val loaded = if (raw.isNullOrBlank()) {
                lastPersistedEncoded = null
                ExecutiveConfig()
            } else {
                val parsed = parseJson(raw)
                if (parsed == null) {
                    AppLog.w("ExecutiveProfileStore: corrupt persisted config; resetting safely to defaults")
                    corruptRaw = raw.take(4096)
                    lastPersistedEncoded = null
                    ExecutiveConfig()
                } else {
                    parsed
                }
            }
            val normalized = normalize(loaded)
            var encodedToMigrate: String? = null
            if (!raw.isNullOrBlank()) {
                if (fromLegacy && corruptRaw == null) {
                    // One-time transparent migration from legacy "carplay_ksw" into dedicated prefs.
                    encodedToMigrate = serializeJson(normalized)
                } else if (!fromLegacy && lastPersistedEncoded == null && raw == primaryRaw && corruptRaw == null) {
                    lastPersistedEncoded = primaryRaw
                    lastPersistedConfig = normalized
                }
            }
            cached = normalized
            if (lastPersistedConfig == null) {
                lastPersistedConfig = normalized
            }
            Triple(normalized, corruptRaw, encodedToMigrate)
        }
        // Perform initial corrupt backup / legacy migration writes OUTSIDE stateLock via the ordered writer.
        if (corruptBackupRaw != null) {
            val latch = CountDownLatch(1)
            try {
                persistExecutor.execute {
                    try {
                        writeRawDurable(KEY_CORRUPT_BACKUP, corruptBackupRaw)
                    } catch (_: Exception) {
                    } finally {
                        latch.countDown()
                    }
                }
                latch.await(2_000L, TimeUnit.MILLISECONDS)
            } catch (_: Exception) {
                runCatching { writeRawDurable(KEY_CORRUPT_BACKUP, corruptBackupRaw) }
            }
        }
        if (migrateEncoded != null) {
            val latch = CountDownLatch(1)
            try {
                persistExecutor.execute {
                    try {
                        val ok = runCatching { writeRawDurable(KEY_CONFIG_V1, migrateEncoded) }.getOrDefault(false)
                        synchronized(stateLock) {
                            if (ok) {
                                if (lastAppliedDiskSeq == 0L) {
                                    lastPersistedEncoded = migrateEncoded
                                    lastPersistedConfig = loadedResult
                                }
                                AppLog.i("ExecutiveProfileStore: migrated config from $LEGACY_PREFS_NAME to $PREFS_NAME")
                            } else {
                                lastPersistedEncoded = null
                                AppLog.w("ExecutiveProfileStore: failed to persist migrated config to $PREFS_NAME")
                            }
                        }
                    } finally {
                        latch.countDown()
                    }
                }
                latch.await(2_000L, TimeUnit.MILLISECONDS)
            } catch (_: Exception) {
                val ok = runCatching { writeRawDurable(KEY_CONFIG_V1, migrateEncoded) }.getOrDefault(false)
                if (ok) {
                    synchronized(stateLock) {
                        if (lastAppliedDiskSeq == 0L) {
                            lastPersistedEncoded = migrateEncoded
                            lastPersistedConfig = loadedResult
                        }
                    }
                }
            }
        }
        return loadedResult
    }

    /**
     * Enqueues a serialized durable write on the dedicated single-thread background writer (R4-04).
     * Never blocks [stateLock], caller locks, or Main on disk commit/fsync.
     */
    internal fun enqueueSave(
        config: ExecutiveConfig,
        publishImmediately: Boolean = true,
        cleanupPhotoOnSuccess: String? = null,
        cleanupPhotosOnSuccess: List<String> = emptyList(),
        onResult: ((Result<ExecutiveConfig>) -> Unit)? = null,
    ): PersistTicket {
        val cleanupList = buildList {
            if (!cleanupPhotoOnSuccess.isNullOrBlank()) add(cleanupPhotoOnSuccess)
            cleanupPhotosOnSuccess.filterTo(this) { it.isNotBlank() }
        }.distinct()
        val normalized: ExecutiveConfig
        val encoded: String
        val seq: Long
        synchronized(stateLock) {
            if (cached == null) load()
            normalized = normalize(config)
            encoded = serializeJson(normalized)
            seq = ++writeSeq
            pendingWriteConfigs[seq] = normalized
            if (publishImmediately) {
                cached = normalized
            }
        }
        val latch = CountDownLatch(1)
        val resultRef = AtomicReference<Result<ExecutiveConfig>?>(null)
        val ticket = PersistTicket(seq, normalized, latch, resultRef)
        persistExecutor.execute {
            val res = executeDurableWrite(seq, normalized, encoded, cleanupList)
            resultRef.set(res)
            latch.countDown()
            if (onResult != null) {
                runCatching { onResult(res) }
            }
        }
        return ticket
    }

    /** Waits until all previously queued background persistence tasks have finished. Off-Main only. */
    internal fun awaitPersistenceIdle(timeoutMs: Long = 5_000L): Boolean {
        val barrier = CountDownLatch(1)
        persistExecutor.execute { barrier.countDown() }
        return try {
            barrier.await(timeoutMs.coerceAtLeast(0L), TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
    }

    private fun executeDurableWrite(
        seq: Long,
        normalized: ExecutiveConfig,
        encoded: String,
        cleanupPhotosOnSuccess: List<String>,
    ): Result<ExecutiveConfig> {
        val alreadyPersisted = synchronized(stateLock) { encoded == lastPersistedEncoded }
        if (alreadyPersisted) {
            synchronized(stateLock) {
                pendingWriteConfigs.remove(seq)
                if (seq >= lastAppliedDiskSeq) {
                    lastAppliedDiskSeq = seq
                    lastPersistedConfig = normalized
                    if (seq == writeSeq) cached = normalized
                }
            }
            cleanupPhotosOnSuccess.forEach { deletePhotoIfUnreferenced(it) }
            return Result.success(normalized)
        }
        val ok = try {
            writeRawDurable(KEY_CONFIG_V1, encoded)
        } catch (e: Exception) {
            AppLog.w("ExecutiveProfileStore: durable write threw ${e.javaClass.simpleName}")
            false
        }
        return if (ok) {
            synchronized(stateLock) {
                pendingWriteConfigs.remove(seq)
                if (seq >= lastAppliedDiskSeq) {
                    lastAppliedDiskSeq = seq
                    lastPersistedEncoded = encoded
                    lastPersistedConfig = normalized
                    if (seq == writeSeq) cached = normalized
                }
            }
            cleanupPhotosOnSuccess.forEach { deletePhotoIfUnreferenced(it) }
            Result.success(normalized)
        } else {
            val err = IOException("Failed to durably commit Executive launcher configuration")
            synchronized(stateLock) {
                pendingWriteConfigs.remove(seq)
                if (seq == writeSeq && lastPersistedConfig != null) {
                    cached = lastPersistedConfig
                }
            }
            Result.failure(err)
        }
    }

    /**
     * Durably persists [config] via the serialized single-thread writer (R13 / R4-04).
     * Throws [IOException] without updating in-memory cache if durable write fails.
     * Skips redundant disk writes when the encoded payload is unchanged.
     */
    fun save(config: ExecutiveConfig): ExecutiveConfig =
        enqueueSave(config, publishImmediately = false).await().getOrThrow()

    private fun prepareUpsertLocked(profile: DriverProfile): Pair<ExecutiveConfig, List<String>> {
        val current = load()
        val existingIdx = current.profiles.indexOfFirst { it.id == profile.id }
        if (existingIdx < 0 && current.profiles.size >= MAX_PROFILES) {
            throw IllegalStateException("Maximum of $MAX_PROFILES driver profiles reached")
        }
        val existing = if (existingIdx >= 0) current.profiles[existingIdx] else null
        val sanitized = sanitizeProfile(
            profile,
            fallbackOrder = existing?.sortOrder ?: current.profiles.size,
        )
        val anchorChanged = existing != null && (
            existing.bluetoothAddress != sanitized.bluetoothAddress ||
                existing.protocol != sanitized.protocol ||
                existing.wppDeviceId != sanitized.wppDeviceId ||
                existing.carPlayPairingId != sanitized.carPlayPairingId ||
                existing.enrollmentState != sanitized.enrollmentState
            )
        val btOrProtoChanged = existing != null &&
            (existing.bluetoothAddress != sanitized.bluetoothAddress || existing.protocol != sanitized.protocol)
        val cleaned = if (btOrProtoChanged) {
            sanitized.copy(
                wppDeviceId = sanitized.wppDeviceId?.takeIf { it != existing?.wppDeviceId },
                carPlayPairingId = sanitized.carPlayPairingId?.takeIf { it != existing?.carPlayPairingId },
                lastConnectedWallMs = 0L,
            )
        } else {
            sanitized
        }

        // R9: reject duplicate anchors across distinct profiles for the same protocol.
        for (other in current.profiles) {
            if (other.id == cleaned.id || other.protocol != cleaned.protocol) continue
            if (cleaned.bluetoothAddress != null && other.bluetoothAddress == cleaned.bluetoothAddress) {
                throw IllegalArgumentException("That phone is already enrolled under ${other.driverName}")
            }
            if (cleaned.wppDeviceId != null && other.wppDeviceId == cleaned.wppDeviceId) {
                throw IllegalArgumentException("That device identity is already enrolled under ${other.driverName}")
            }
            if (cleaned.carPlayPairingId != null && other.carPlayPairingId == cleaned.carPlayPairingId) {
                throw IllegalArgumentException("That CarPlay pairing is already enrolled under ${other.driverName}")
            }
        }

        val updated = current.profiles.toMutableList()
        val oldPhoto = existing?.photoFileName
        val oldOriginalPhoto = existing?.originalPhotoFileName
        if (existingIdx >= 0) {
            updated[existingIdx] = cleaned
        } else {
            updated.add(cleaned)
        }
        // R9 / C6: re-anchoring a profile MUST invalidate Last Connected and Preferred references to it.
        val nextLastId = if (anchorChanged && current.lastConnectedProfileId == cleaned.id) null else current.lastConnectedProfileId
        val nextLastAnchor = if (nextLastId == null) null else current.lastConnectedAnchorAddress
        val nextPreferred = if (anchorChanged && current.preferredProfileId == cleaned.id) null else current.preferredProfileId

        val nextConfig = current.copy(
            profiles = updated,
            lastConnectedProfileId = nextLastId,
            lastConnectedAnchorAddress = nextLastAnchor,
            preferredProfileId = nextPreferred,
        )
        val supersededPhotos = buildList {
            if (oldPhoto != null && oldPhoto != cleaned.photoFileName &&
                updated.none { it.photoFileName == oldPhoto || it.originalPhotoFileName == oldPhoto }
            ) add(oldPhoto)
            if (oldOriginalPhoto != null && oldOriginalPhoto != cleaned.originalPhotoFileName &&
                updated.none { it.photoFileName == oldOriginalPhoto || it.originalPhotoFileName == oldOriginalPhoto }
            ) add(oldOriginalPhoto)
        }
        return nextConfig to supersededPhotos
    }

    /**
     * Validates and publishes [profile] atomically under [stateLock], queuing durable disk write
     * and superseded-avatar cleanup onto the serialized background writer without blocking caller/Main.
     */
    internal fun enqueueUpsertProfile(
        profile: DriverProfile,
        onResult: ((Result<ExecutiveConfig>) -> Unit)? = null,
    ): PersistTicket {
        val (nextConfig, supersededPhotos) = synchronized(stateLock) {
            prepareUpsertLocked(profile)
        }
        return enqueueSave(
            config = nextConfig,
            publishImmediately = true,
            cleanupPhotosOnSuccess = supersededPhotos,
            onResult = onResult,
        )
    }

    /**
     * Inserts or updates [profile] durably, rejecting duplicate anchors across distinct profiles (R9).
     * If an existing profile's Bluetooth address or protocol changes, stale aliases are cleared AND
     * any `lastConnectedProfileId` / `preferredProfileId` referencing this tile is cleared so a new
     * phone cannot inherit the old phone's Last Connected or Preferred authority (R9 / C6).
     */
    fun upsertProfile(profile: DriverProfile): ExecutiveConfig {
        val (nextConfig, supersededPhotos) = synchronized(stateLock) {
            prepareUpsertLocked(profile)
        }
        // R13: delete superseded photos ONLY after durable save succeeds AND ONLY if unreferenced.
        return enqueueSave(
            config = nextConfig,
            publishImmediately = false,
            cleanupPhotosOnSuccess = supersededPhotos,
        ).await().getOrThrow()
    }

    fun removeProfile(profileId: String): ExecutiveConfig {
        val (nextConfig, oldPhotos) = synchronized(stateLock) {
            val current = load()
            val removed = current.profiles.firstOrNull { it.id == profileId }
                ?: return@removeProfile current
            val remaining = current.profiles.filterNot { it.id == profileId }
                .mapIndexed { index, p -> p.copy(sortOrder = index) }
            val nextLastId = current.lastConnectedProfileId?.takeIf { it != profileId }
            val next = current.copy(
                profiles = remaining,
                preferredProfileId = current.preferredProfileId?.takeIf { it != profileId },
                lastConnectedProfileId = nextLastId,
                lastConnectedAnchorAddress = if (nextLastId == null) null else current.lastConnectedAnchorAddress,
            )
            val photos = listOfNotNull(removed.photoFileName, removed.originalPhotoFileName)
                .distinct()
                .filter { name -> remaining.none { it.photoFileName == name || it.originalPhotoFileName == name } }
            next to photos
        }
        return enqueueSave(
            config = nextConfig,
            publishImmediately = false,
            cleanupPhotosOnSuccess = oldPhotos,
        ).await().getOrThrow()
    }

    fun updateConnectionSettings(mode: ConnectionMode, preferredProfileId: String?): ExecutiveConfig {
        val nextConfig = synchronized(stateLock) {
            val current = load()
            val validPreferred = preferredProfileId?.takeIf { id ->
                current.profiles.any { it.id == id && it.enrollmentState == EnrollmentState.ENROLLED }
            }
            current.copy(mode = mode, preferredProfileId = validPreferred)
        }
        return save(nextConfig)
    }

    fun recordLastConnected(profileId: String, connectedWallMs: Long): ExecutiveConfig {
        val nextConfig = synchronized(stateLock) {
            val current = load()
            val target = current.profiles.firstOrNull { it.id == profileId && it.enrollmentState == EnrollmentState.ENROLLED }
                ?: return@recordLastConnected current
            val updated = current.profiles.map { p ->
                if (p.id == profileId) p.copy(lastConnectedWallMs = connectedWallMs) else p
            }
            current.copy(
                lastConnectedProfileId = profileId,
                lastConnectedAnchorAddress = target.bluetoothAddress,
                profiles = updated,
            )
        }
        return save(nextConfig)
    }

    fun deletePhotoIfUnreferenced(fileName: String?) {
        if (fileName.isNullOrBlank()) return
        val shouldDelete = synchronized(stateLock) {
            val current = cached ?: load()
            val inCurrent = current.profiles.any {
                it.photoFileName == fileName || it.originalPhotoFileName == fileName
            }
            val inDurable = lastPersistedConfig?.profiles?.any {
                it.photoFileName == fileName || it.originalPhotoFileName == fileName
            } == true
            val inQueued = pendingWriteConfigs.values.any { cfg ->
                cfg.profiles.any { it.photoFileName == fileName || it.originalPhotoFileName == fileName }
            }
            !inCurrent && !inDurable && !inQueued
        }
        if (shouldDelete) {
            deletePhotoFile(fileName)
        }
    }

    fun photoFileFor(fileName: String?): File? {
        if (fileName.isNullOrBlank() || fileName.contains('/') || fileName.contains('\\') || fileName.contains("..")) {
            return null
        }
        val dir = photoDirProvider() ?: return null
        return File(dir, fileName)
    }

    fun deletePhotoFile(fileName: String?) {
        val file = photoFileFor(fileName) ?: return
        runCatching { if (file.exists()) file.delete() }
    }

    private fun normalize(config: ExecutiveConfig): ExecutiveConfig {
        val seenIds = HashSet<String>()
        val seenBtByProto = HashSet<Pair<ProjectionProtocol, String>>()
        val seenWppByProto = HashSet<Pair<ProjectionProtocol, String>>()
        val seenCpByProto = HashSet<Pair<ProjectionProtocol, String>>()
        val validProfiles = config.profiles
            .mapIndexedNotNull { idx, p ->
                val sanitized = sanitizeProfile(p, idx)
                if (!seenIds.add(sanitized.id)) return@mapIndexedNotNull null
                var normalizedProfile = sanitized
                if (normalizedProfile.bluetoothAddress != null &&
                    !seenBtByProto.add(normalizedProfile.protocol to normalizedProfile.bluetoothAddress!!)
                ) {
                    normalizedProfile = normalizedProfile.copy(
                        bluetoothAddress = null,
                        wppDeviceId = null,
                        carPlayPairingId = null,
                        enrollmentState = EnrollmentState.REBIND_REQUIRED,
                    )
                }
                if (normalizedProfile.wppDeviceId != null &&
                    !seenWppByProto.add(normalizedProfile.protocol to normalizedProfile.wppDeviceId!!)
                ) {
                    normalizedProfile = normalizedProfile.copy(
                        wppDeviceId = null,
                        enrollmentState = EnrollmentState.REBIND_REQUIRED,
                    )
                }
                if (normalizedProfile.carPlayPairingId != null &&
                    !seenCpByProto.add(normalizedProfile.protocol to normalizedProfile.carPlayPairingId!!)
                ) {
                    normalizedProfile = normalizedProfile.copy(
                        carPlayPairingId = null,
                        enrollmentState = EnrollmentState.REBIND_REQUIRED,
                    )
                }
                normalizedProfile
            }
            .sortedBy { it.sortOrder }
            .take(MAX_PROFILES)
            .mapIndexed { idx, p -> p.copy(sortOrder = idx) }
        val enrolledById = validProfiles.filter { it.enrollmentState == EnrollmentState.ENROLLED }.associateBy { it.id }
        val validPreferred = config.preferredProfileId?.takeIf { it in enrolledById }
        val lastProfile = config.lastConnectedProfileId?.let { enrolledById[it] }
        val storedLastAnchor = config.lastConnectedAnchorAddress?.let { MacAddressPolicy.parse(it, allowBare = true) }
        // R9 / C6 / N8 / D8: strict Last Connected requires BOTH an enrolled profile AND an explicit matching
        // verified anchor address — NEVER derive/guess a missing anchor from the profile's current MAC!
        val lastValid = lastProfile != null &&
            storedLastAnchor != null &&
            lastProfile.bluetoothAddress == storedLastAnchor
        val validLastId = if (lastValid) lastProfile!!.id else null
        val validLastAnchor = if (lastValid) storedLastAnchor else null
        return ExecutiveConfig(
            mode = config.mode,
            preferredProfileId = validPreferred,
            lastConnectedProfileId = validLastId,
            lastConnectedAnchorAddress = validLastAnchor,
            profiles = validProfiles,
            holdState = config.holdState,
        )
    }

    private fun sanitizeProfile(profile: DriverProfile, fallbackOrder: Int): DriverProfile {
        val cleanId = profile.id.trim().takeIf { it.isNotEmpty() } ?: UUID.randomUUID().toString()
        val cleanName = profile.driverName.trim().take(MAX_NAME_LEN).ifEmpty { "Driver" }
        val cleanDevice = profile.deviceLabel.trim().take(MAX_DEVICE_LEN).ifEmpty { profile.protocol.displayName }
        val cleanMac = profile.bluetoothAddress?.let { MacAddressPolicy.parse(it, allowBare = true) }
        val cleanPhoto = profile.photoFileName?.trim()
            ?.takeIf { it.isNotEmpty() && !it.contains('/') && !it.contains('\\') && !it.contains("..") }
        val cleanOriginalPhoto = profile.originalPhotoFileName?.trim()
            ?.takeIf { it.isNotEmpty() && !it.contains('/') && !it.contains('\\') && !it.contains("..") }
        val cleanWpp = profile.wppDeviceId?.trim()?.takeIf { it.isNotEmpty() }
        val cleanCp = profile.carPlayPairingId?.trim()?.takeIf { it.isNotEmpty() }
        val enrollment = if (profile.enrollmentState == EnrollmentState.ENROLLED &&
            cleanMac == null && cleanWpp == null && cleanCp == null
        ) {
            EnrollmentState.PENDING_PAIRING
        } else {
            profile.enrollmentState
        }
        return profile.copy(
            id = cleanId,
            driverName = cleanName,
            deviceLabel = cleanDevice,
            bluetoothAddress = cleanMac,
            wppDeviceId = cleanWpp,
            carPlayPairingId = cleanCp,
            enrollmentState = enrollment,
            photoFileName = cleanPhoto,
            originalPhotoFileName = cleanOriginalPhoto,
            sortOrder = if (profile.sortOrder >= 0) profile.sortOrder else fallbackOrder,
        )
    }

    private fun serializeJson(config: ExecutiveConfig): String {
        val root = JSONObject()
        root.put("schemaVersion", SCHEMA_VERSION)
        root.put("mode", config.mode.wireValue)
        if (config.preferredProfileId != null) root.put("preferredProfileId", config.preferredProfileId)
        if (config.lastConnectedProfileId != null) root.put("lastConnectedProfileId", config.lastConnectedProfileId)
        if (config.lastConnectedAnchorAddress != null) root.put("lastConnectedAnchorAddress", config.lastConnectedAnchorAddress)
        root.put(
            "holdState",
            JSONObject().apply {
                put("manualHold", config.holdState.manualHold)
                if (config.holdState.holdReason != null) put("holdReason", config.holdState.holdReason)
                put("holdBootCount", config.holdState.holdBootCount)
                put("holdWakeGeneration", config.holdState.holdWakeGeneration)
                put("autoEvaluatedBootCount", config.holdState.autoEvaluatedBootCount)
                put("autoEvaluatedWakeGeneration", config.holdState.autoEvaluatedWakeGeneration)
                put("fallbackUsedInEpoch", config.holdState.fallbackUsedInEpoch)
                put("fallbackExhaustedInEpoch", config.holdState.fallbackExhaustedInEpoch)
                put("transientRecoveryUsedInEpisode", config.holdState.transientRecoveryUsedInEpisode)
                put(
                    "transientRecoveriesUsed",
                    config.holdState.transientRecoveriesUsed.coerceIn(0, ExecutiveLauncherPolicy.MAX_TRANSIENT_RECOVERIES),
                )
            }
        )
        val arr = JSONArray()
        for (p in config.profiles) {
            val obj = JSONObject()
            obj.put("id", p.id)
            obj.put("driverName", p.driverName)
            obj.put("deviceLabel", p.deviceLabel)
            obj.put("protocol", p.protocol.wireValue)
            if (p.bluetoothAddress != null) obj.put("bluetoothAddress", p.bluetoothAddress)
            if (p.wppDeviceId != null) obj.put("wppDeviceId", p.wppDeviceId)
            if (p.carPlayPairingId != null) obj.put("carPlayPairingId", p.carPlayPairingId)
            obj.put("enrollmentState", p.enrollmentState.wireValue)
            if (p.photoFileName != null) obj.put("photoFileName", p.photoFileName)
            if (p.originalPhotoFileName != null) obj.put("originalPhotoFileName", p.originalPhotoFileName)
            obj.put("lastConnectedWallMs", p.lastConnectedWallMs)
            obj.put("sortOrder", p.sortOrder)
            arr.put(obj)
        }
        root.put("profiles", arr)
        return root.toString()
    }

    private fun parseJson(raw: String): ExecutiveConfig? = try {
        val root = JSONObject(raw)
        val version = root.optInt("schemaVersion", -1)
        if (version != SCHEMA_VERSION) return null
        val mode = ConnectionMode.fromWire(root.optString("mode", null))
        val preferred = root.optString("preferredProfileId", "").takeIf { it.isNotEmpty() }
        val last = root.optString("lastConnectedProfileId", "").takeIf { it.isNotEmpty() }
        val lastAnchor = root.optString("lastConnectedAnchorAddress", "").takeIf { it.isNotEmpty() }
        val holdObj = root.optJSONObject("holdState")
        val holdState = if (holdObj != null) {
            PersistedHoldState(
                manualHold = holdObj.optBoolean("manualHold", false),
                holdReason = holdObj.optString("holdReason", "").takeIf { it.isNotEmpty() },
                holdBootCount = holdObj.optInt("holdBootCount", 0),
                holdWakeGeneration = holdObj.optLong("holdWakeGeneration", 0L),
                autoEvaluatedBootCount = holdObj.optInt("autoEvaluatedBootCount", -1),
                autoEvaluatedWakeGeneration = holdObj.optLong("autoEvaluatedWakeGeneration", -1L),
                fallbackUsedInEpoch = holdObj.optBoolean("fallbackUsedInEpoch", false),
                fallbackExhaustedInEpoch = holdObj.optBoolean("fallbackExhaustedInEpoch", false),
                transientRecoveryUsedInEpisode = holdObj.optBoolean("transientRecoveryUsedInEpisode", false),
                transientRecoveriesUsed = holdObj.optInt("transientRecoveriesUsed", 0)
                    .coerceIn(0, ExecutiveLauncherPolicy.MAX_TRANSIENT_RECOVERIES),
            )
        } else {
            PersistedHoldState()
        }
        val arr = root.optJSONArray("profiles") ?: JSONArray()
        val profiles = ArrayList<DriverProfile>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val id = obj.optString("id", "").trim()
            if (id.isEmpty()) continue
            profiles.add(
                DriverProfile(
                    id = id,
                    driverName = obj.optString("driverName", "Driver"),
                    deviceLabel = obj.optString("deviceLabel", ""),
                    protocol = ProjectionProtocol.fromWire(obj.optString("protocol", null)),
                    bluetoothAddress = obj.optString("bluetoothAddress", "").takeIf { it.isNotEmpty() },
                    wppDeviceId = obj.optString("wppDeviceId", "").takeIf { it.isNotEmpty() },
                    carPlayPairingId = obj.optString("carPlayPairingId", "").takeIf { it.isNotEmpty() },
                    enrollmentState = EnrollmentState.fromWire(obj.optString("enrollmentState", null)),
                    photoFileName = obj.optString("photoFileName", "").takeIf { it.isNotEmpty() },
                    originalPhotoFileName = obj.optString("originalPhotoFileName", "").takeIf { it.isNotEmpty() },
                    lastConnectedWallMs = obj.optLong("lastConnectedWallMs", obj.optLong("lastConnectedEpochMs", 0L)),
                    sortOrder = obj.optInt("sortOrder", i),
                )
            )
        }
        ExecutiveConfig(
            mode = mode,
            preferredProfileId = preferred,
            lastConnectedProfileId = last,
            lastConnectedAnchorAddress = lastAnchor,
            profiles = profiles,
            holdState = holdState,
        )
    } catch (_: Exception) {
        null
    }

    companion object {
        const val PREFS_NAME = "executive_launcher_prefs"
        const val LEGACY_PREFS_NAME = "carplay_ksw"
        internal const val KEY_CONFIG_V1 = "executive_launcher_config_v1"
        internal const val KEY_CORRUPT_BACKUP = "executive_launcher_config_corrupt_backup"
        const val PHOTO_DIR_NAME = "executive_photos"
        const val SCHEMA_VERSION = 1
        const val MAX_PROFILES = 8
        const val MAX_NAME_LEN = 32
        const val MAX_DEVICE_LEN = 40

        private fun defaultPersistExecutor(): Executor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "executive-profile-writer").apply { isDaemon = true }
        }
    }
}

/**
 * Bounded, off-main-thread local avatar import & bounded decode helper for Snapdragon 625 (E12 / R13).
 */
object ExecutivePhotoProcessor {
    const val MAX_AVATAR_PX = 512
    /** CR7-13: maximum edge of saved app-private original image for re-cropping. */
    const val MAX_ORIGINAL_PX = 1024
    const val MAX_DECODE_PIXELS = 4_000_000L
    private const val JPEG_QUALITY = 85

    /** Square crop window in pixel coordinates of the saved original bitmap. */
    data class CropRect(val left: Float, val top: Float, val size: Float) {
        fun clampedTo(width: Int, height: Int): CropRect {
            val maxSide = minOf(width, height).coerceAtLeast(1).toFloat()
            val minSide = (maxSide * 0.2f).coerceAtLeast(1f)
            val s = size.coerceIn(minSide, maxSide)
            val l = left.coerceIn(0f, (width - s).coerceAtLeast(0f))
            val t = top.coerceIn(0f, (height - s).coerceAtLeast(0f))
            return CropRect(l, t, s)
        }
    }

    /** Result of CR7-13 import: app-private original (<= 1024 px) + auto-cropped 512 px avatar + proposed crop. */
    data class ImportedPhoto(
        val originalFileName: String,
        val croppedFileName: String,
        val proposedCrop: CropRect,
    )

    /**
     * CR7-13 / O9: runs `android.media.FaceDetector` on an `RGB_565` copy with **even width**
     * to propose a square crop centered on the primary face. On any failure, odd/tiny dimensions,
     * unavailable FaceDetector, or zero faces, falls back cleanly to a centered square crop.
     */
    fun proposeFaceOrCenterCrop(
        bitmap: Bitmap,
        faceCenterDetector: ((Bitmap) -> Pair<Float, Float>?)? = null,
    ): CropRect {
        val w = bitmap.width
        val h = bitmap.height
        val side = minOf(w, h).coerceAtLeast(1)
        val centerFallback = CropRect(
            left = (w - side) / 2f,
            top = (h - side) / 2f,
            size = side.toFloat(),
        )
        if (w < 2 || h < 2) return centerFallback

        val detectedCenter: Pair<Float, Float>? = if (faceCenterDetector != null) {
            runCatching { faceCenterDetector(bitmap) }.getOrNull()
        } else {
            detectFaceMidpointSafe(bitmap)
        }
        val (cx, cy) = detectedCenter ?: return centerFallback
        if (!cx.isFinite() || !cy.isFinite()) return centerFallback

        return CropRect(
            left = cx - side / 2f,
            top = cy - side / 2f,
            size = side.toFloat(),
        ).clampedTo(w, h)
    }

    private fun detectFaceMidpointSafe(bitmap: Bitmap): Pair<Float, Float>? {
        val evenW = bitmap.width and 1.inv()
        val h = bitmap.height
        if (evenW < 2 || h < 2) return null
        var rgb565: Bitmap? = null
        return try {
            val copy = Bitmap.createBitmap(evenW, h, Bitmap.Config.RGB_565)
            rgb565 = copy
            val canvas = android.graphics.Canvas(copy)
            canvas.drawBitmap(bitmap, 0f, 0f, null)
            val detector = android.media.FaceDetector(evenW, h, 1)
            val faces = arrayOfNulls<android.media.FaceDetector.Face>(1)
            val found = detector.findFaces(copy, faces)
            if (found > 0 && faces[0] != null) {
                val mid = android.graphics.PointF()
                faces[0]!!.getMidPoint(mid)
                mid.x to mid.y
            } else {
                null
            }
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { rgb565?.recycle() }
        }
    }

    private fun writeJpegAtomic(dir: File, fileName: String, bitmap: Bitmap): Boolean {
        val tmp = File(dir, "$fileName.tmp")
        val finalFile = File(dir, fileName)
        return try {
            FileOutputStream(tmp).use { out ->
                if (!bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)) {
                    tmp.delete()
                    return false
                }
                out.fd.sync()
            }
            if (!tmp.renameTo(finalFile)) {
                tmp.delete()
                return false
            }
            true
        } catch (_: Exception) {
            runCatching { tmp.delete() }
            false
        }
    }

    private fun decodeOrientedOriginal(context: Context, uri: Uri): Bitmap? {
        val resolver = context.applicationContext.contentResolver
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        val boundsStream = resolver.openInputStream(uri) ?: return null
        boundsStream.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        val orientation = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            runCatching {
                resolver.openInputStream(uri)?.use { ExifOrientationApi24.read(it) }
            }.getOrNull() ?: ExifInterface.ORIENTATION_NORMAL
        } else {
            ExifInterface.ORIENTATION_NORMAL
        }

        // Keep enough resolution for up to MAX_ORIGINAL_PX (1024 px) while staying bounded under MAX_DECODE_PIXELS.
        var sample = 1
        while (true) {
            val next = sample * 2
            val nextW = (bounds.outWidth / next).coerceAtLeast(1)
            val nextH = (bounds.outHeight / next).coerceAtLeast(1)
            val tooLargePixels = (bounds.outWidth.toLong() / sample) * (bounds.outHeight.toLong() / sample) > MAX_DECODE_PIXELS
            val maxEdgeStillBig = maxOf(nextW, nextH) >= MAX_ORIGINAL_PX
            if (tooLargePixels || maxEdgeStillBig) sample = next else break
        }
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decodeStream = resolver.openInputStream(uri) ?: return null
        val decoded = decodeStream.use { BitmapFactory.decodeStream(it, null, opts) } ?: return null
        val oriented = applyExifOrientation(decoded, orientation)
        if (oriented !== decoded) decoded.recycle()

        val maxEdge = maxOf(oriented.width, oriented.height)
        if (maxEdge <= MAX_ORIGINAL_PX) return oriented
        val scale = MAX_ORIGINAL_PX.toFloat() / maxEdge.toFloat()
        val targetW = (oriented.width * scale).toInt().coerceAtLeast(1)
        val targetH = (oriented.height * scale).toInt().coerceAtLeast(1)
        val resized = Bitmap.createScaledBitmap(oriented, targetW, targetH, true)
        if (resized !== oriented) oriented.recycle()
        return resized
    }

    private fun cropAndScaleSquare(source: Bitmap, crop: CropRect): Bitmap? {
        val clamped = crop.clampedTo(source.width, source.height)
        val x = clamped.left.toInt().coerceIn(0, (source.width - 1).coerceAtLeast(0))
        val y = clamped.top.toInt().coerceIn(0, (source.height - 1).coerceAtLeast(0))
        val side = clamped.size.toInt().coerceAtLeast(1)
            .coerceAtMost(minOf(source.width - x, source.height - y))
        if (side <= 0) return null
        val cropped = Bitmap.createBitmap(source, x, y, side, side)
        return if (side > MAX_AVATAR_PX) {
            val scaled = Bitmap.createScaledBitmap(cropped, MAX_AVATAR_PX, MAX_AVATAR_PX, true)
            if (scaled !== cropped) cropped.recycle()
            scaled
        } else {
            cropped
        }
    }

    /**
     * CR7-13: saves the EXIF-oriented original (<= 1024 px) in app-private `filesDir/executive_photos`
     * AND generates the initial face-cropped (or centered fallback) 512 px square avatar.
     */
    fun importOriginalAndAutoCrop(
        context: Context,
        uri: Uri,
        profileId: String,
        faceCenterDetector: ((Bitmap) -> Pair<Float, Float>?)? = null,
    ): ImportedPhoto? {
        return try {
            val dir = File(context.applicationContext.filesDir, ExecutiveProfileStore.PHOTO_DIR_NAME)
            if (!dir.exists() && !dir.mkdirs()) return null
            val original = decodeOrientedOriginal(context, uri) ?: return null
            var avatar: Bitmap? = null
            try {
                val safeId = profileId.replace(Regex("[^a-zA-Z0-9_-]"), "").take(24).ifEmpty { "profile" }
                val ts = System.currentTimeMillis()
                val rand = UUID.randomUUID().toString().take(6)
                val origName = "orig_${safeId}_${ts}_${rand}.jpg"
                if (!writeJpegAtomic(dir, origName, original)) return null

                val proposed = proposeFaceOrCenterCrop(original, faceCenterDetector)
                avatar = cropAndScaleSquare(original, proposed) ?: run {
                    runCatching { File(dir, origName).delete() }
                    return null
                }
                val avatarName = "avatar_${safeId}_${ts}_${rand}.jpg"
                if (!writeJpegAtomic(dir, avatarName, avatar)) {
                    runCatching { File(dir, origName).delete() }
                    return null
                }
                ImportedPhoto(origName, avatarName, proposed)
            } finally {
                if (avatar != null && avatar !== original) avatar.recycle()
                original.recycle()
            }
        } catch (e: Exception) {
            AppLog.w("ExecutivePhotoProcessor: failed to import photo: ${e.javaClass.simpleName}")
            null
        }
    }

    /** CR7-13: renders a new 512 px square avatar from an already-saved app-private original and user crop. */
    fun renderCroppedAvatar(
        context: Context,
        originalFileName: String,
        crop: CropRect,
        profileId: String,
    ): String? {
        if (originalFileName.contains('/') || originalFileName.contains('\\') || originalFileName.contains("..")) return null
        return try {
            val dir = File(context.applicationContext.filesDir, ExecutiveProfileStore.PHOTO_DIR_NAME)
            val origFile = File(dir, originalFileName)
            if (!origFile.exists()) return null
            val original = BitmapFactory.decodeFile(origFile.absolutePath) ?: return null
            var avatar: Bitmap? = null
            try {
                avatar = cropAndScaleSquare(original, crop) ?: return null
                val safeId = profileId.replace(Regex("[^a-zA-Z0-9_-]"), "").take(24).ifEmpty { "profile" }
                val avatarName = "avatar_${safeId}_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(6)}.jpg"
                if (!writeJpegAtomic(dir, avatarName, avatar)) return null
                avatarName
            } finally {
                if (avatar != null && avatar !== original) avatar.recycle()
                original.recycle()
            }
        } catch (e: Exception) {
            AppLog.w("ExecutivePhotoProcessor: failed to render cropped avatar: ${e.javaClass.simpleName}")
            null
        }
    }

    internal fun computeSampleSize(width: Int, height: Int): Int {
        if (width <= 0 || height <= 0) return 1
        var sample = 1
        while (true) {
            val next = sample * 2
            val nextW = (width / next).coerceAtLeast(1)
            val nextH = (height / next).coerceAtLeast(1)
            val tooLargePixels = (width.toLong() / sample) * (height.toLong() / sample) > MAX_DECODE_PIXELS
            val bothEdgesStillBig = minOf(nextW, nextH) >= MAX_AVATAR_PX
            if (tooLargePixels || bothEdgesStillBig) {
                sample = next
            } else {
                break
            }
        }
        return sample
    }

    /** R13: bounded decode for displaying stored/legacy private avatar files off-Main. */
    fun decodeBoundedFile(file: File): Bitmap? = try {
        if (!file.exists()) null else {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) null else {
                val opts = BitmapFactory.Options().apply {
                    inSampleSize = computeSampleSize(bounds.outWidth, bounds.outHeight)
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                }
                BitmapFactory.decodeFile(file.absolutePath, opts)
            }
        }
    } catch (_: Exception) {
        null
    }

    fun importLocalPhoto(context: Context, uri: Uri, profileId: String): String? {
        var tmpFile: File? = null
        return try {
            val dir = File(context.applicationContext.filesDir, ExecutiveProfileStore.PHOTO_DIR_NAME)
            if (!dir.exists() && !dir.mkdirs()) return null
            val resolver = context.applicationContext.contentResolver

            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            val boundsStream = resolver.openInputStream(uri) ?: return null
            boundsStream.use { BitmapFactory.decodeStream(it, null, bounds) }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

            val orientation = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                runCatching {
                    resolver.openInputStream(uri)?.use { ExifOrientationApi24.read(it) }
                }.getOrNull() ?: ExifInterface.ORIENTATION_NORMAL
            } else {
                ExifInterface.ORIENTATION_NORMAL
            }

            val sample = computeSampleSize(bounds.outWidth, bounds.outHeight)
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val decodeStream = resolver.openInputStream(uri) ?: return null
            val decoded = decodeStream.use { BitmapFactory.decodeStream(it, null, opts) } ?: return null

            var oriented: Bitmap? = null
            var cropped: Bitmap? = null
            var scaled: Bitmap? = null
            try {
                val base = applyExifOrientation(decoded, orientation).also {
                    if (it !== decoded) oriented = it
                }
                val side = minOf(base.width, base.height)
                if (side <= 0) return null
                val x = (base.width - side) / 2
                val y = (base.height - side) / 2
                cropped = Bitmap.createBitmap(base, x, y, side, side)
                val finalBmp = if (side > MAX_AVATAR_PX) {
                    Bitmap.createScaledBitmap(cropped, MAX_AVATAR_PX, MAX_AVATAR_PX, true).also { scaled = it }
                } else {
                    cropped
                }
                val safeId = profileId.replace(Regex("[^a-zA-Z0-9_-]"), "").take(24).ifEmpty { "profile" }
                val fileName = "avatar_${safeId}_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(6)}.jpg"
                val tmp = File(dir, "$fileName.tmp").also { tmpFile = it }
                val finalFile = File(dir, fileName)
                FileOutputStream(tmp).use { out ->
                    if (!finalBmp.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)) {
                        tmp.delete()
                        return null
                    }
                    out.fd.sync()
                }
                if (!tmp.renameTo(finalFile)) {
                    tmp.delete()
                    return null
                }
                tmpFile = null
                fileName
            } finally {
                if (scaled != null && scaled !== cropped) scaled?.recycle()
                if (cropped != null && cropped !== oriented && cropped !== decoded) cropped?.recycle()
                if (oriented != null && oriented !== decoded) oriented?.recycle()
                decoded.recycle()
            }
        } catch (e: Exception) {
            runCatching { tmpFile?.delete() }
            AppLog.w("ExecutivePhotoProcessor: failed to import avatar: ${e.javaClass.simpleName}")
            null
        }
    }

    private fun applyExifOrientation(bitmap: Bitmap, orientation: Int): Bitmap {
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> { matrix.postRotate(90f); matrix.postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_TRANSVERSE -> { matrix.postRotate(270f); matrix.postScale(-1f, 1f) }
            else -> return bitmap
        }
        return runCatching {
            Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        }.getOrDefault(bitmap)
    }
}

/** Isolated behind API 24 so Dalvik (API 16/19) never verifies ExifInterface(InputStream) on class load. */
@RequiresApi(Build.VERSION_CODES.N)
private object ExifOrientationApi24 {
    fun read(stream: InputStream): Int =
        ExifInterface(stream).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
}
