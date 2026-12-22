// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.executive

import android.app.Application
import android.graphics.Bitmap
import android.net.Uri
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import com.andrerinas.openheadunit.connection.carplaynative.ksw.KswCallCover
import com.andrerinas.openheadunit.connection.carplaynative.ksw.KswStatus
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.io.path.createTempDirectory

/**
 * Deterministic tests for [ExecutiveProfileStore] and [ExecutivePhotoProcessor] (E08, E10, E12, E13):
 * - Atomic profile + holdState persistence, corrupt JSON recovery, max-profile bounds
 * - Duplicate anchor rejection and anchor-change alias clearing (E08)
 * - Unreferenced-only photo cleanup after durable save (E12/E13)
 * - Real JPEG local photo import proving inJustDecodeBounds=true no longer returns null (E12)
 * - Panorama pixel-budget sampling calculation (E12)
 * - Feature-OFF legacy equivalence (E11)
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class ExecutiveProfileStoreTest {

    @Test
    fun `persists profiles and holdState atomically, validates references on removal, and cleans only unreferenced photos`() {
        val backing = mutableMapOf<String, String>()
        val photoDir = createTempDirectory("exec_photos_test").toFile()
        try {
            val photoA = File(photoDir, "avatar_a.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }
            val store = ExecutiveProfileStore(
                readRaw = { backing[it] },
                writeRawDurable = { k, v -> backing[k] = v; true },
                photoDirProvider = { photoDir },
            )

            val pA = DriverProfile(
                id = "p-a",
                driverName = "Alex",
                deviceLabel = "OnePlus",
                protocol = ProjectionProtocol.ANDROID_AUTO,
                bluetoothAddress = "021122334455",
                wppDeviceId = "wpp-a",
                photoFileName = "avatar_a.jpg",
            )
            val pB = DriverProfile(
                id = "p-b",
                driverName = "Jordan",
                deviceLabel = "iPhone",
                protocol = ProjectionProtocol.CARPLAY,
                bluetoothAddress = "02:AA:BB:CC:DD:EE",
            )
            store.upsertProfile(pA)
            store.upsertProfile(pB)
            store.updateConnectionSettings(ConnectionMode.PREFERRED, "p-a")
            store.recordLastConnected("p-a", 123456L)
            store.save(store.load().copy(holdState = PersistedHoldState(true, "User exit", 4, 2L)))

            val reloaded = ExecutiveProfileStore(
                readRaw = { backing[it] },
                writeRawDurable = { k, v -> backing[k] = v; true },
                photoDirProvider = { photoDir },
            )
            val cfg = reloaded.load()
            assertEquals(ConnectionMode.PREFERRED, cfg.mode)
            assertEquals("p-a", cfg.preferredProfileId)
            assertEquals("p-a", cfg.lastConnectedProfileId)
            assertTrue(cfg.holdState.manualHold)
            assertEquals(4, cfg.holdState.holdBootCount)
            assertEquals(2L, cfg.holdState.holdWakeGeneration)
            assertEquals(2, cfg.profiles.size)
            assertEquals("02:11:22:33:44:55", cfg.profiles[0].bluetoothAddress)

            // Removing p-a clears preferred/last references AND deletes its unreferenced private avatar file.
            val afterRemove = reloaded.removeProfile("p-a")
            assertEquals(1, afterRemove.profiles.size)
            assertNull(afterRemove.preferredProfileId)
            assertNull(afterRemove.lastConnectedProfileId)
            assertFalse("removed profile avatar must be deleted after durable save", photoA.exists())
        } finally {
            photoDir.deleteRecursively()
        }
    }

    @Test
    fun `E08 rejects duplicate anchors across profiles and clears stale aliases when anchor changes`() {
        val backing = mutableMapOf<String, String>()
        val store = ExecutiveProfileStore({ backing[it] }, { k, v -> backing[k] = v; true })
        val p1 = DriverProfile("p-1", "A", "Phone A", ProjectionProtocol.ANDROID_AUTO, "02:11:22:33:44:55", wppDeviceId = "wpp-1")
        store.upsertProfile(p1)

        // Duplicate MAC on same protocol must throw.
        var dupRejected = false
        try {
            store.upsertProfile(DriverProfile("p-2", "B", "Phone B", ProjectionProtocol.ANDROID_AUTO, "02:11:22:33:44:55"))
        } catch (_: IllegalArgumentException) {
            dupRejected = true
        }
        assertTrue("duplicate anchor for same protocol must be rejected", dupRejected)

        // Rebinding p-1 to a different BT MAC must drop stale wpp-1 alias AND invalidate Last/Preferred (R9 / C6).
        store.recordLastConnected("p-1", 555_000L)
        store.updateConnectionSettings(ConnectionMode.PREFERRED, "p-1")
        val updated = store.upsertProfile(p1.copy(bluetoothAddress = "02:66:77:88:99:AA"))
        assertNull("stale wppDeviceId must be cleared when BT anchor changes", updated.profiles.single().wppDeviceId)
        assertNull("re-anchoring must clear Last Connected (C6)", updated.lastConnectedProfileId)
        assertNull("re-anchoring must clear Preferred (R9)", updated.preferredProfileId)
    }

    @Test
    fun `R13 durable commit failure rolls back store cache and preserves existing avatar file`() {
        val backing = mutableMapOf<String, String>()
        val photoDir = createTempDirectory("exec_durable_test").toFile()
        var allowWrite = true
        try {
            val photoA = File(photoDir, "avatar_keep.jpg").apply { writeBytes(byteArrayOf(7, 8, 9)) }
            val store = ExecutiveProfileStore(
                readRaw = { backing[it] },
                writeRawDurable = { k, v ->
                    if (!allowWrite) false else { backing[k] = v; true }
                },
                photoDirProvider = { photoDir },
            )
            store.upsertProfile(DriverProfile("p-a", "Alex", "OnePlus", ProjectionProtocol.ANDROID_AUTO, "02:11:22:33:44:55", photoFileName = "avatar_keep.jpg"))

            // Simulate disk commit failure during removeProfile -> MUST throw AND keep avatar file + cached profile intact!
            allowWrite = false
            var failed = false
            try {
                store.removeProfile("p-a")
            } catch (_: java.io.IOException) {
                failed = true
            }
            assertTrue("durable commit failure must propagate", failed)
            assertTrue("avatar must NOT be deleted when durable commit fails (R13)", photoA.exists())
            assertEquals("cached profile must remain intact after failed commit", 1, store.load().profiles.size)
        } finally {
            photoDir.deleteRecursively()
        }
    }

    @Test
    fun `R11 controller dispatches TransportBridge outside coordinatorLock preventing AB-BA deadlock with SessionSlot`() {
        val app: Application = RuntimeEnvironment.getApplication()
        val settings = com.andrerinas.openheadunit.utils.Settings(app).apply { executiveLauncherEnabled = true }
        val backing = mutableMapOf<String, String>()
        val store = ExecutiveProfileStore({ backing[it] }, { k, v -> backing[k] = v; true })
        val driverB = DriverProfile("cp-b", "Driver B", "iPhone", ProjectionProtocol.CARPLAY, "02:AA:BB:CC:DD:EE")
        store.upsertProfile(driverB)

        val controller = ExecutiveLauncherController(
            context = app,
            settings = settings,
            store = store,
            clockMs = { 10_000L },
            wallClockMs = { 10_000L },
            bootCountProvider = { 1 },
            activeCallProvider = { false },
        )

        // Simulate SessionSlot lock acquired by AirPlay thread while Main dispatches CP cancel via bridge!
        val sessionSlotLock = java.util.concurrent.locks.ReentrantLock()
        val bridgeEntered = java.util.concurrent.CountDownLatch(1)
        val airPlayDone = java.util.concurrent.CountDownLatch(1)
        val deadlockDetected = java.util.concurrent.atomic.AtomicBoolean(false)

        controller.attachBridge(object : ExecutiveLauncherController.TransportBridge {
            override fun startAndroidAutoForProfile(profile: DriverProfile, attemptId: Long) {}
            override fun startCarPlayForProfile(profile: DriverProfile, attemptId: Long) {}
            override fun disconnectAndroidAuto(operationId: Long, reason: DisconnectReason) { controller.onTeardownCompleted(operationId) }
            override fun disconnectCarPlay(operationId: Long, reason: DisconnectReason) { controller.onTeardownCompleted(operationId) }
            override fun releasePendingReservation(operationId: Long, transportToken: String, protocol: ProjectionProtocol) { controller.onTeardownCompleted(operationId) }
            override fun cancelPendingBringUp(operationId: Long, protocol: ProjectionProtocol) {
                bridgeEntered.countDown()
                // Acquire SessionSlot lock inside bridge -> would AB-BA deadlock if coordinatorLock were still held!
                if (!sessionSlotLock.tryLock(2, java.util.concurrent.TimeUnit.SECONDS)) {
                    deadlockDetected.set(true)
                } else {
                    try {
                        controller.onTeardownCompleted(operationId)
                    } finally {
                        sessionSlotLock.unlock()
                    }
                }
            }
        })

        controller.onUserTapProfile("cp-b")
        // Thread 1 (AirPlay): holds sessionSlotLock and calls controller.tryReserveAdmission (acquires coordinatorLock).
        val airPlayThread = Thread {
            sessionSlotLock.lock()
            try {
                bridgeEntered.await(2, java.util.concurrent.TimeUnit.SECONDS)
                controller.tryReserveAdmission("cp:1:peer", ProjectionProtocol.CARPLAY, driverB.bluetoothAddress)
            } finally {
                sessionSlotLock.unlock()
                airPlayDone.countDown()
            }
        }
        airPlayThread.start()
        // Thread 2 (Main): cancels CP attempt -> acquires coordinatorLock, releases it, then calls bridge (which waits for sessionSlotLock).
        controller.onUserCancel()
        assertTrue("AirPlay thread must complete without deadlock", airPlayDone.await(3, java.util.concurrent.TimeUnit.SECONDS))
        assertFalse("AB-BA deadlock detected between coordinatorLock and SessionSlot lock!", deadlockDetected.get())
    }

    @Test
    fun `E12 local JPEG photo import succeeds after inJustDecodeBounds fix and bounds panorama sampling`() {
        val app: Application = RuntimeEnvironment.getApplication()
        val tempFile = File(app.cacheDir, "test_driver_avatar.jpg")
        try {
            // Create a real valid JPEG image on disk.
            val srcBmp = Bitmap.createBitmap(640, 480, Bitmap.Config.ARGB_8888)
            FileOutputStream(tempFile).use { out ->
                assertTrue(srcBmp.compress(Bitmap.CompressFormat.JPEG, 90, out))
            }
            srcBmp.recycle()

            val importedName = ExecutivePhotoProcessor.importLocalPhoto(app, Uri.fromFile(tempFile), "driver-1")
            assertNotNull("valid JPEG import MUST succeed (E12 inJustDecodeBounds fix)", importedName)
            val savedFile = File(File(app.filesDir, ExecutiveProfileStore.PHOTO_DIR_NAME), importedName!!)
            assertTrue("imported avatar file must exist", savedFile.exists())
            assertTrue("imported avatar file must be non-empty", savedFile.length() > 0)
            savedFile.delete()

            // Missing/unreadable URI returns null cleanly without throwing.
            val missingFile = File(app.cacheDir, "does_not_exist_avatar.jpg")
            assertNull(ExecutivePhotoProcessor.importLocalPhoto(app, Uri.fromFile(missingFile), "driver-1"))

            // Extreme panorama (12000 x 1000 = 12M pixels) must subsample to stay within MAX_DECODE_PIXELS.
            val panoSample = ExecutivePhotoProcessor.computeSampleSize(12000, 1000)
            assertTrue("panorama must be subsampled ($panoSample)", panoSample >= 2)
            assertTrue(
                "decoded panorama pixels must stay <= MAX_DECODE_PIXELS",
                (12000L / panoSample) * (1000L / panoSample) <= ExecutivePhotoProcessor.MAX_DECODE_PIXELS,
            )
        } finally {
            tempFile.delete()
        }
    }

    @Test
    fun `corrupt JSON payload recovers safely to defaults and enforces MAX_PROFILES`() {
        val backing = mutableMapOf(ExecutiveProfileStore.KEY_CONFIG_V1 to "{corrupt-truncated-json")
        val store = ExecutiveProfileStore({ backing[it] }, { k, v -> backing[k] = v; true })
        val loaded = store.load()
        assertEquals(ConnectionMode.LAST_CONNECTED, loaded.mode)
        assertTrue(loaded.profiles.isEmpty())
        assertEquals("{corrupt-truncated-json", backing[ExecutiveProfileStore.KEY_CORRUPT_BACKUP])

        for (i in 1..ExecutiveProfileStore.MAX_PROFILES) {
            store.upsertProfile(
                DriverProfile("p-$i", "Driver $i", "Phone $i", ProjectionProtocol.ANDROID_AUTO, null, photoFileName = if (i == 1) "../escape.jpg" else null)
            )
        }
        assertNull("path traversal filename must be stripped", store.load().profiles.first().photoFileName)
        var overflow = false
        try {
            store.upsertProfile(DriverProfile("p-overflow", "Overflow", "Phone", ProjectionProtocol.CARPLAY, null))
        } catch (_: IllegalStateException) {
            overflow = true
        }
        assertTrue(overflow)
    }

    @Test
    fun `N12 durable commit failure during session commit rolls back policy atomically without phantom Last or owner`() {
        val app: Application = RuntimeEnvironment.getApplication()
        val settings = com.andrerinas.openheadunit.utils.Settings(app).apply { executiveLauncherEnabled = true }
        val backing = mutableMapOf<String, String>()
        var allowWrite = true
        val store = ExecutiveProfileStore(
            readRaw = { backing[it] },
            writeRawDurable = { k, v -> if (!allowWrite) false else { backing[k] = v; true } },
        )
        val driverA = DriverProfile("aa-a", "Driver A", "Android", ProjectionProtocol.ANDROID_AUTO, "02:11:22:33:44:55")
        store.upsertProfile(driverA)
        store.updateConnectionSettings(ConnectionMode.FIRST_AVAILABLE, null)

        val controller = ExecutiveLauncherController(
            context = app,
            settings = settings,
            store = store,
            clockMs = { 5_000L },
            wallClockMs = { 5_000L },
            bootCountProvider = { 1 },
            activeCallProvider = { false },
        )
        val res = controller.tryReserveAdmission("aa-sock:1", ProjectionProtocol.ANDROID_AUTO, driverA.bluetoothAddress).reservation!!
        allowWrite = false // Inject disk failure during session commit!
        val tok = controller.commitReservation(res.reservationId, driverA.bluetoothAddress)
        assertNull("N12 failed durable commit must return null token", tok)
        assertNull("N12 failed durable commit must NOT leave phantom committedSession", controller.snapshot.value.committedSession)
        assertNull("N12 failed durable commit must NOT leave phantom Last Connected", controller.snapshot.value.lastConnectedProfileId)
    }

    @Test
    fun `opaque AVIN WPP manual enrollment requires independently entered Bluetooth address`() {
        val app: Application = RuntimeEnvironment.getApplication()
        val settings = com.andrerinas.openheadunit.utils.Settings(app).apply { executiveLauncherEnabled = true }
        val backing = mutableMapOf<String, String>()
        val store = ExecutiveProfileStore({ backing[it] }, { k, v -> backing[k] = v; true })
        val wppBacking = mutableMapOf<String, String>()
        val wpp = com.andrerinas.openheadunit.connection.wifi.modes.nativeaa.WppPeerIdentityStore({ wppBacking[it] }, { k, v -> wppBacking[k] = v })
        val profile = DriverProfile("aa-new", "Driver", "Android", ProjectionProtocol.ANDROID_AUTO, null,
            enrollmentState = EnrollmentState.PENDING_PAIRING)
        store.upsertProfile(profile)
        val controller = ExecutiveLauncherController(app, settings, store,
            clockMs = { 1_000L }, wallClockMs = { 1_000L }, bootCountProvider = { 1 }, activeCallProvider = { false })
        controller.attachBridge(object : ExecutiveLauncherController.TransportBridge {
            override fun startAndroidAutoForProfile(profile: DriverProfile, attemptId: Long) {}
            override fun startCarPlayForProfile(profile: DriverProfile, attemptId: Long) {}
            override fun disconnectAndroidAuto(operationId: Long, reason: DisconnectReason) {}
            override fun disconnectCarPlay(operationId: Long, reason: DisconnectReason) {}
            override fun cancelPendingBringUp(operationId: Long, protocol: ProjectionProtocol) { controller.onTeardownCompleted(operationId) }
            override fun releasePendingReservation(operationId: Long, transportToken: String, protocol: ProjectionProtocol) {}
        })
        val identity = com.andrerinas.openheadunit.connection.wifi.modes.nativeaa.WppPeerIdentity("02:11:22:33:44:55", "stable-device-id", "serial-one")
        controller.onUserTapProfile(profile.id)
        controller.requestEnrollmentConfirmation(profile.protocol, identity.bluetoothAddress, identity.deviceId,
            unverifiedWppIdentity = identity, wppIdentityStore = wpp)
        val candidate = controller.enrollmentCandidate.value!!
        assertTrue(controller.confirmEnrollment(candidate).isFailure)
        assertTrue(controller.confirmEnrollment(candidate, "02:11:22:33:44:66").isFailure)
        assertNull(wpp.resolve(identity).authoritativeAddress)
        assertTrue(controller.confirmEnrollment(candidate, "02:11:22:33:44:55").isSuccess)
        assertEquals(identity.bluetoothAddress, wpp.resolve(identity).authoritativeAddress)
        assertEquals(EnrollmentState.PENDING_PAIRING, store.load().profiles.single().enrollmentState)
        assertNull(store.load().lastConnectedProfileId)
        controller.onUserTapProfile(profile.id)
        val reservation = controller.tryReserveAdmission("aa:next", profile.protocol,
            wpp.resolve(identity).authoritativeAddress, wpp.resolve(identity).provenance, identity.deviceId).reservation!!
        assertNotNull(controller.commitReservation(reservation.reservationId, identity.bluetoothAddress,
            wpp.resolve(identity).provenance, identity.deviceId))
        assertEquals(EnrollmentState.ENROLLED, store.load().profiles.single().enrollmentState)
        assertEquals(profile.id, store.load().lastConnectedProfileId)
    }

    @Test
    fun `retiring service fences pending ownership until the exact old bridge closes`() {
        val app: Application = RuntimeEnvironment.getApplication()
        val settings = com.andrerinas.openheadunit.utils.Settings(app).apply { executiveLauncherEnabled = true }
        val backing = mutableMapOf<String, String>()
        val store = ExecutiveProfileStore({ backing[it] }, { k, v -> backing[k] = v; true })
        val profile = DriverProfile("aa-a", "Driver A", "Android", ProjectionProtocol.ANDROID_AUTO, "02:11:22:33:44:55")
        store.upsertProfile(profile)
        store.updateConnectionSettings(ConnectionMode.FIRST_AVAILABLE, null)
        val controller = ExecutiveLauncherController(app, settings, store,
            clockMs = { 1_000L }, wallClockMs = { 1_000L }, bootCountProvider = { 1 }, activeCallProvider = { false })
        fun bridge() = object : ExecutiveLauncherController.TransportBridge {
            override fun startAndroidAutoForProfile(profile: DriverProfile, attemptId: Long) {}
            override fun startCarPlayForProfile(profile: DriverProfile, attemptId: Long) {}
            override fun disconnectAndroidAuto(operationId: Long, reason: DisconnectReason) {}
            override fun disconnectCarPlay(operationId: Long, reason: DisconnectReason) {}
            override fun cancelPendingBringUp(operationId: Long, protocol: ProjectionProtocol) {}
            override fun releasePendingReservation(operationId: Long, transportToken: String, protocol: ProjectionProtocol) {}
        }
        val oldBridge = bridge()
        val newBridge = bridge()
        controller.attachBridge(oldBridge)
        val reserved = controller.tryReserveAdmission("aa:old", profile.protocol, profile.bluetoothAddress).reservation!!
        assertTrue(controller.withReservationForPublication(reserved.reservationId, "aa:old") {})
        assertFalse(controller.withReservationForPublication(reserved.reservationId, "aa:other") {})
        controller.beginServiceRetirement(oldBridge)
        controller.attachBridge(newBridge)
        assertFalse(controller.withReservationForPublication(reserved.reservationId, "aa:old") {})
        assertNull(controller.commitReservation(reserved.reservationId, profile.bluetoothAddress))
        controller.completeServiceRetirement(newBridge)
        assertEquals(ExecutiveLauncherPolicy.AdmissionDecision.REJECT_RETIRING,
            controller.tryReserveAdmission("aa:new", profile.protocol, profile.bluetoothAddress).decision)
        controller.completeServiceRetirement(oldBridge)
        assertNull(controller.snapshot.value.activeReservation)
        assertEquals(ExecutiveLauncherPolicy.AdmissionDecision.ALLOW,
            controller.tryReserveAdmission("aa:new", profile.protocol, profile.bluetoothAddress).decision)
    }

    @Test
    fun `N3 N8 N10 N11 pairing invalidation rebinds only affected tile, adopted legacy clears on terminal, and call blocks unstarted connect cleanly`() {
        val app: Application = RuntimeEnvironment.getApplication()
        val settings = com.andrerinas.openheadunit.utils.Settings(app).apply { executiveLauncherEnabled = false }
        val backing = mutableMapOf<String, String>()
        val store = ExecutiveProfileStore({ backing[it] }, { k, v -> backing[k] = v; true })
        val driverA = DriverProfile("aa-a", "Driver A", "Android", ProjectionProtocol.ANDROID_AUTO, "02:11:22:33:44:55", wppDeviceId = "wpp-a")
        val driverB = DriverProfile("cp-b", "Driver B", "iPhone", ProjectionProtocol.CARPLAY, "02:AA:BB:CC:DD:EE")
        store.upsertProfile(driverA)
        store.upsertProfile(driverB)
        store.recordLastConnected(driverA.id, 10_000L)

        var callActive: Boolean? = false
        var cancelCalls = 0
        val controller = ExecutiveLauncherController(
            context = app,
            settings = settings,
            store = store,
            clockMs = { 20_000L },
            wallClockMs = { 20_000L },
            bootCountProvider = { 1 },
            activeCallProvider = { callActive },
        )
        controller.attachBridge(object : ExecutiveLauncherController.TransportBridge {
            override fun startAndroidAutoForProfile(profile: DriverProfile, attemptId: Long) {}
            override fun startCarPlayForProfile(profile: DriverProfile, attemptId: Long) {}
            override fun disconnectAndroidAuto(operationId: Long, reason: DisconnectReason) { controller.onTeardownCompleted(operationId) }
            override fun disconnectCarPlay(operationId: Long, reason: DisconnectReason) { controller.onTeardownCompleted(operationId) }
            override fun cancelPendingBringUp(operationId: Long, protocol: ProjectionProtocol) { cancelCalls++; controller.onTeardownCompleted(operationId) }
            override fun releasePendingReservation(operationId: Long, transportToken: String, protocol: ProjectionProtocol) { controller.onTeardownCompleted(operationId) }
            override fun currentLiveProjectionSnapshot() =
                ExecutiveLauncherController.LiveProjectionSnapshot(ProjectionProtocol.ANDROID_AUTO, driverA.bluetoothAddress, "aa-serial:42", driverA.id)
        })

        // N11: toggle ON while legacy AA serial 42 is live -> adopts with real transportToken and clears on terminal!
        settings.executiveLauncherEnabled = true
        controller.onFeatureEnabledChanged(true)
        val adoptedToken = controller.sessionTokenForTransport("aa-serial:42")
        assertNotNull("N11 adopted legacy session must resolve by real transportToken", adoptedToken)
        controller.onSessionEnded(adoptedToken, DisconnectReason.REMOTE_END_UNCLASSIFIED)
        assertNull("N11 adopted legacy session fence must clear on real terminal", controller.snapshot.value.committedSession)

        // N3 / N8: OS unpair of Driver A marks ONLY A as REBIND_REQUIRED & clears A's Last/aliases, preserving Driver B!
        assertTrue(controller.onPeerPairingInvalidated(driverA.bluetoothAddress!!))
        val afterUnpair = store.load()
        assertEquals(EnrollmentState.REBIND_REQUIRED, afterUnpair.profiles.first { it.id == driverA.id }.enrollmentState)
        assertNull(afterUnpair.profiles.first { it.id == driverA.id }.wppDeviceId)
        assertNull(afterUnpair.lastConnectedProfileId)
        assertEquals(EnrollmentState.ENROLLED, afterUnpair.profiles.first { it.id == driverB.id }.enrollmentState)

        // N10: active call blocks start cleanly without firing any disruptive cancelPendingBringUp!
        callActive = true
        controller.onUserTapProfile(driverB.id)
        assertEquals("N10 call-blocked start must never trigger disruptive cancelPendingBringUp", 0, cancelCalls)
    }

    @Test
    fun `H-04 migrates legacy carplay_ksw config once to executive_launcher_prefs and skips redundant saves`() {
        val app: Application = RuntimeEnvironment.getApplication()
        val legacyPrefs = app.getSharedPreferences(ExecutiveProfileStore.LEGACY_PREFS_NAME, android.content.Context.MODE_PRIVATE)
        val dedicatedPrefs = app.getSharedPreferences(ExecutiveProfileStore.PREFS_NAME, android.content.Context.MODE_PRIVATE)
        legacyPrefs.edit().clear().commit()
        dedicatedPrefs.edit().clear().commit()
        try {
            assertEquals("executive_launcher_prefs", ExecutiveProfileStore.PREFS_NAME)
            assertEquals("carplay_ksw", ExecutiveProfileStore.LEGACY_PREFS_NAME)

            // Seed legacy prefs using a separate store writing directly into legacyPrefs.
            val legacySeedStore = ExecutiveProfileStore(prefs = legacyPrefs)
            val driverA = DriverProfile("mig-a", "Alice", "Pixel", ProjectionProtocol.ANDROID_AUTO, "02:11:22:33:44:55")
            val driverB = DriverProfile("mig-b", "Bob", "iPhone", ProjectionProtocol.CARPLAY, "02:AA:BB:CC:DD:EE")
            legacySeedStore.upsertProfile(driverA)
            legacySeedStore.upsertProfile(driverB)
            legacySeedStore.updateConnectionSettings(ConnectionMode.PREFERRED, driverA.id)
            legacySeedStore.recordLastConnected(driverA.id, 987_654L)
            val hold = PersistedHoldState(
                manualHold = true,
                holdReason = "Paused by user",
                holdBootCount = 3,
                holdWakeGeneration = 2L,
                transientRecoveriesUsed = 2,
            )
            legacySeedStore.save(legacySeedStore.load().copy(holdState = hold))
            assertNull("dedicated prefs must start empty before migration", dedicatedPrefs.getString(ExecutiveProfileStore.KEY_CONFIG_V1, null))

            // Load via Context constructor -> transparently migrates to executive_launcher_prefs!
            val migratedStore = ExecutiveProfileStore(app)
            val loaded = migratedStore.load()
            assertEquals(2, loaded.profiles.size)
            assertEquals(ConnectionMode.PREFERRED, loaded.mode)
            assertEquals(driverA.id, loaded.preferredProfileId)
            assertEquals(driverA.id, loaded.lastConnectedProfileId)
            assertEquals(driverA.bluetoothAddress, loaded.lastConnectedAnchorAddress)
            assertTrue(loaded.holdState.manualHold)
            assertEquals("Paused by user", loaded.holdState.holdReason)
            assertEquals(3, loaded.holdState.holdBootCount)
            assertEquals(2L, loaded.holdState.holdWakeGeneration)
            assertEquals(2, loaded.holdState.transientRecoveriesUsed)
            assertNotNull(
                "migrated config must be durably written to executive_launcher_prefs",
                dedicatedPrefs.getString(ExecutiveProfileStore.KEY_CONFIG_V1, null),
            )

            // Verify redundant save() skips disk write when encoded JSON is unchanged, and writes once changed.
            val backing = mutableMapOf<String, String>()
            var writeCount = 0
            val countingStore = ExecutiveProfileStore(
                readRaw = { backing[it] },
                writeRawDurable = { k, v ->
                    writeCount++
                    backing[k] = v
                    true
                },
            )
            val cfg = countingStore.save(loaded)
            assertEquals(1, writeCount)
            countingStore.save(cfg)
            assertEquals("identical save() must skip redundant disk commit", 1, writeCount)
            countingStore.save(cfg.copy(mode = ConnectionMode.MANUAL))
            assertEquals("changed save() must persist durably", 2, writeCount)

            // Verify subsequent load reads strictly from dedicated prefs even if legacy is wiped.
            legacyPrefs.edit().clear().commit()
            val reloaded = ExecutiveProfileStore(app).load()
            assertEquals(2, reloaded.profiles.size)
            assertTrue(reloaded.holdState.manualHold)
            assertEquals(2, reloaded.holdState.transientRecoveriesUsed)
        } finally {
            legacyPrefs.edit().clear().commit()
            dedicatedPrefs.edit().clear().commit()
        }
    }

    @Test
    fun `R4-04 blocked wits_pms Binder and blocked persistence worker never block Main or coordinatorLock and conservatively deny stale call status`() {
        val app: Application = RuntimeEnvironment.getApplication()
        val settings = com.andrerinas.openheadunit.utils.Settings(app).apply { executiveLauncherEnabled = true }
        android.provider.Settings.System.putInt(app.contentResolver, KswCallCover.CALLING, 0)

        val binderEntered = CountDownLatch(1)
        val binderRelease = CountDownLatch(1)
        val fakeClock = AtomicLong(10_000L)
        val binderReturnCode = AtomicInteger(0)
        val blockedBinder = object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                binderEntered.countDown()
                binderRelease.await(10, TimeUnit.SECONDS)
                reply?.writeNoException()
                reply?.writeInt(binderReturnCode.get())
                return true
            }
        }

        val persistEntered = CountDownLatch(1)
        val persistRelease = CountDownLatch(1)
        val backing = mutableMapOf<String, String>()
        val writeOrder = java.util.Collections.synchronizedList(ArrayList<String>())
        val persistWorker = Executors.newSingleThreadExecutor { r ->
            Thread(r, "test-blocked-persist").apply { isDaemon = true }
        }

        KswStatus.setCallStatusPollerHooksForTest(
            serviceBinder = { blockedBinder },
            clock = { fakeClock.get() },
            pollIntervalMs = 20L,
        )
        try {
            val driverA = DriverProfile("aa-a", "Alice", "Pixel", ProjectionProtocol.ANDROID_AUTO, "02:11:22:33:44:55")
            val driverB = DriverProfile("cp-b", "Bob", "iPhone", ProjectionProtocol.CARPLAY, "02:AA:BB:CC:DD:EE")
            val seedStore = ExecutiveProfileStore({ backing[it] }, { k, v -> backing[k] = v; true })
            seedStore.upsertProfile(driverA)
            seedStore.upsertProfile(driverB)
            seedStore.updateConnectionSettings(ConnectionMode.FIRST_AVAILABLE, null)

            val store = ExecutiveProfileStore(
                readRaw = { backing[it] },
                writeRawDurable = { k, v ->
                    persistEntered.countDown()
                    persistRelease.await(10, TimeUnit.SECONDS)
                    writeOrder += v
                    backing[k] = v
                    true
                },
                persistExecutor = persistWorker,
            )

            // Uses default non-blocking activeCallProvider -> KswStatus.vendorCallState().
            val controller = ExecutiveLauncherController(
                context = app,
                settings = settings,
                store = store,
                clockMs = { fakeClock.get() },
                wallClockMs = { fakeClock.get() },
                bootCountProvider = { 1 },
            )
            controller.attachBridge(object : ExecutiveLauncherController.TransportBridge {
                override fun startAndroidAutoForProfile(profile: DriverProfile, attemptId: Long) {}
                override fun startCarPlayForProfile(profile: DriverProfile, attemptId: Long) {}
                override fun disconnectAndroidAuto(operationId: Long, reason: DisconnectReason) { controller.onTeardownCompleted(operationId) }
                override fun disconnectCarPlay(operationId: Long, reason: DisconnectReason) { controller.onTeardownCompleted(operationId) }
                override fun cancelPendingBringUp(operationId: Long, protocol: ProjectionProtocol) { controller.onTeardownCompleted(operationId) }
                override fun releasePendingReservation(operationId: Long, transportToken: String, protocol: ProjectionProtocol) { controller.onTeardownCompleted(operationId) }
            })
            controller.onServiceReady()
            assertTrue("background poller must enter blocked wits_pms transact", binderEntered.await(2, TimeUnit.SECONDS))

            // 1. While BOTH wits_pms Binder AND persistence worker are blocked, ALL Main-thread
            //    tap/cancel/settings/admission operations MUST return promptly (< 500ms) and deny conservatively!
            val startNs = System.nanoTime()
            assertNull("blocked wits_pms must report null (unavailable) call state", controller.isUnitCallActive())
            assertFalse("allowsEarlyArrival must deny while wits_pms is blocked/stale", controller.allowsEarlyArrival(ProjectionProtocol.ANDROID_AUTO, driverA.bluetoothAddress))
            assertFalse("allowsOpaqueZjArrival must deny while wits_pms is blocked/stale", controller.allowsOpaqueZjArrival(driverA.bluetoothAddress, hasSharedControlLine = true))
            assertEquals(
                "tryReserveAdmission must conservatively reject while wits_pms is blocked/stale",
                ExecutiveLauncherPolicy.AdmissionDecision.REJECT_CALL_ACTIVE_OR_UNKNOWN,
                controller.tryReserveAdmission("aa-sock:1", ProjectionProtocol.ANDROID_AUTO, driverA.bluetoothAddress).decision,
            )
            controller.onUserTapProfile(driverA.id)
            controller.onUserCancel() // Enqueues durable manualHold onto blocked persistWorker!
            controller.saveConnectionSettings(ConnectionMode.MANUAL, null) // Enqueues second write behind blocked persistWorker!
            controller.onUserDisconnect()
            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
            assertTrue("Main-thread controller calls must not block on wits_pms or disk (took ${elapsedMs}ms)", elapsedMs < 500L)
            assertTrue("persistence worker must have received queued hold write", persistEntered.await(2, TimeUnit.SECONDS))
            assertTrue("in-memory manualHold must already be active before disk flush completes", controller.snapshot.value.manualHold)

            // 2. Unblock wits_pms returning 0 (idle) -> snapshot becomes CLEAR; verify staleness & active 4/6 transitions!
            binderReturnCode.set(0)
            binderRelease.countDown()
            val waitUntil = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (KswStatus.vendorCallState(nowMs = fakeClock.get()) != KswStatus.VendorCallState.CLEAR && System.nanoTime() < waitUntil) {
                Thread.sleep(10L)
            }
            assertEquals(KswStatus.VendorCallState.CLEAR, KswStatus.vendorCallState(nowMs = fakeClock.get()))
            assertEquals(false, controller.isUnitCallActive())

            // Advancing clock past CALL_STATUS_MAX_AGE_MS without a fresh reading degrades immediately to UNKNOWN_OR_STALE!
            assertEquals(
                KswStatus.VendorCallState.UNKNOWN_OR_STALE,
                KswStatus.vendorCallState(nowMs = fakeClock.get() + KswStatus.CALL_STATUS_MAX_AGE_MS + 1L),
            )

            // Vendor callStatus == 4 or 6 flips snapshot to ACTIVE without blocking!
            for (activeCode in listOf(4, 6)) {
                binderReturnCode.set(activeCode)
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
                while (KswStatus.vendorCallState(nowMs = fakeClock.get()) != KswStatus.VendorCallState.ACTIVE && System.nanoTime() < deadline) {
                    Thread.sleep(10L)
                }
                assertEquals("vendor callStatus=$activeCode must report ACTIVE", KswStatus.VendorCallState.ACTIVE, KswStatus.vendorCallState(nowMs = fakeClock.get()))
                assertEquals(true, controller.isUnitCallActive())
            }

            // 3. Unblock persistence worker -> serialized FIFO writes flush cleanly in order!
            persistRelease.countDown()
            assertTrue("persistence worker must drain cleanly", store.awaitPersistenceIdle(2_000L))
            assertTrue("queued writes must be flushed to backing store", writeOrder.isNotEmpty())
            val reloaded = ExecutiveProfileStore({ backing[it] }, { _, _ -> true }).load()
            assertEquals(ConnectionMode.MANUAL, reloaded.mode)
            assertTrue(reloaded.holdState.manualHold)
        } finally {
            binderRelease.countDown()
            persistRelease.countDown()
            persistWorker.shutdownNow()
            KswStatus.resetCallStatusForTest()
        }
    }

    @Test
    fun `R4-04 two-phase commitReservation awaits durable Last off coordinatorLock so Main UI stays unblocked`() {
        val app: Application = RuntimeEnvironment.getApplication()
        val settings = com.andrerinas.openheadunit.utils.Settings(app).apply { executiveLauncherEnabled = true }
        val backing = mutableMapOf<String, String>()
        val driverA = DriverProfile("aa-a", "Alice", "Pixel", ProjectionProtocol.ANDROID_AUTO, "02:11:22:33:44:55")
        ExecutiveProfileStore({ backing[it] }, { k, v -> backing[k] = v; true }).apply {
            upsertProfile(driverA)
            updateConnectionSettings(ConnectionMode.FIRST_AVAILABLE, null)
        }

        val commitWriteEntered = CountDownLatch(1)
        val commitWriteRelease = CountDownLatch(1)
        val persistWorker = Executors.newSingleThreadExecutor { r ->
            Thread(r, "test-commit-persist").apply { isDaemon = true }
        }
        try {
            val store = ExecutiveProfileStore(
                readRaw = { backing[it] },
                writeRawDurable = { k, v ->
                    commitWriteEntered.countDown()
                    commitWriteRelease.await(10, TimeUnit.SECONDS)
                    backing[k] = v
                    true
                },
                persistExecutor = persistWorker,
            )
            val controller = ExecutiveLauncherController(
                context = app,
                settings = settings,
                store = store,
                clockMs = { 5_000L },
                wallClockMs = { 5_000L },
                bootCountProvider = { 1 },
                activeCallProvider = { false },
            )
            val res = controller.tryReserveAdmission("aa-sock:1", ProjectionProtocol.ANDROID_AUTO, driverA.bluetoothAddress).reservation!!

            // Start commitReservation on IO thread (as AapService does) while disk write is blocked.
            val commitResult = java.util.concurrent.atomic.AtomicReference<Long?>()
            val commitThread = Thread {
                commitResult.set(controller.commitReservation(res.reservationId, driverA.bluetoothAddress))
            }
            commitThread.start()
            assertTrue("commitReservation must enqueue durable Last write", commitWriteEntered.await(2, TimeUnit.SECONDS))

            // While disk write is blocked:
            // 1. committedSession & lastConnectedProfileId MUST NOT be declared committed yet!
            assertNull("committedSession must wait for durable Last", controller.snapshot.value.committedSession)
            assertNull("lastConnectedProfileId must wait for durable Last", controller.snapshot.value.lastConnectedProfileId)
            // 2. Main-thread lock-acquiring calls (allowsEarlyArrival, refreshSnapshot) MUST NOT block on coordinatorLock!
            val startNs = System.nanoTime()
            controller.refreshSnapshot()
            assertFalse(controller.allowsEarlyArrival(ProjectionProtocol.CARPLAY, "02:AA:BB:CC:DD:EE"))
            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
            assertTrue("coordinatorLock must stay free while commitReservation awaits disk (took ${elapsedMs}ms)", elapsedMs < 300L)

            // Release disk write -> commit completes and declares session + durable Last!
            commitWriteRelease.countDown()
            commitThread.join(2_000L)
            assertFalse("commit thread must finish cleanly", commitThread.isAlive)
            assertNotNull("commitReservation must return session token after durable write", commitResult.get())
            assertEquals(driverA.id, controller.snapshot.value.committedSession?.profileId)
            assertEquals(driverA.id, controller.snapshot.value.lastConnectedProfileId)
        } finally {
            commitWriteRelease.countDown()
            persistWorker.shutdownNow()
        }
    }

    @Test
    fun `Round 5 concurrent saveConnectionSettings during blocked two-phase commitReservation preserves both mode and durable Last`() {
        val app: Application = RuntimeEnvironment.getApplication()
        val settings = com.andrerinas.openheadunit.utils.Settings(app).apply { executiveLauncherEnabled = true }
        val backing = mutableMapOf<String, String>()
        val driverA = DriverProfile("aa-a", "Alice", "Pixel", ProjectionProtocol.ANDROID_AUTO, "02:11:22:33:44:55")
        ExecutiveProfileStore({ backing[it] }, { k, v -> backing[k] = v; true }).apply {
            upsertProfile(driverA)
            updateConnectionSettings(ConnectionMode.FIRST_AVAILABLE, null)
        }

        val firstWriteEntered = CountDownLatch(1)
        val firstWriteRelease = CountDownLatch(1)
        val writeCalls = AtomicInteger(0)
        val persistWorker = Executors.newSingleThreadExecutor { r ->
            Thread(r, "test-commit-merge-persist").apply { isDaemon = true }
        }
        try {
            val store = ExecutiveProfileStore(
                readRaw = { backing[it] },
                writeRawDurable = { k, v ->
                    if (writeCalls.incrementAndGet() == 1) {
                        firstWriteEntered.countDown()
                        firstWriteRelease.await(10, TimeUnit.SECONDS)
                    }
                    backing[k] = v
                    true
                },
                persistExecutor = persistWorker,
            )
            val controller = ExecutiveLauncherController(
                context = app,
                settings = settings,
                store = store,
                clockMs = { 5_000L },
                wallClockMs = { 5_000L },
                bootCountProvider = { 1 },
                activeCallProvider = { false },
            )
            val res = controller.tryReserveAdmission("aa-sock:1", ProjectionProtocol.ANDROID_AUTO, driverA.bluetoothAddress).reservation!!

            // Start two-phase commitReservation on IO thread; it blocks inside Step 2 on firstWriteRelease.
            val commitResult = java.util.concurrent.atomic.AtomicReference<Long?>()
            val commitThread = Thread {
                commitResult.set(controller.commitReservation(res.reservationId, driverA.bluetoothAddress))
            }
            commitThread.start()
            assertTrue("commitReservation must enter Step 2 disk write", firstWriteEntered.await(2, TimeUnit.SECONDS))

            // Concurrent Main-thread config mutation arrives while Step 2 awaits disk!
            controller.saveConnectionSettings(ConnectionMode.MANUAL, null)
            assertEquals(ConnectionMode.MANUAL, controller.snapshot.value.mode)

            // Release blocked disk write -> Step 3 detects persistGeneration mismatch and merge-retries!
            firstWriteRelease.countDown()
            commitThread.join(3_000L)
            assertFalse("commit thread must finish cleanly", commitThread.isAlive)
            assertTrue("persistence worker must finish flushing merged config", store.awaitPersistenceIdle(2_000L))

            assertNotNull("merged commitReservation must succeed", commitResult.get())
            assertEquals("policy snapshot must keep concurrent MANUAL mode", ConnectionMode.MANUAL, controller.snapshot.value.mode)
            assertEquals("policy snapshot must keep committed Last", driverA.id, controller.snapshot.value.lastConnectedProfileId)
            assertEquals("store cache must keep concurrent MANUAL mode", ConnectionMode.MANUAL, store.load().mode)
            assertEquals("store cache must keep durable Last", driverA.id, store.load().lastConnectedProfileId)

            val reloaded = ExecutiveProfileStore({ backing[it] }, { _, _ -> true }).load()
            assertEquals("disk reload must preserve concurrent MANUAL mode", ConnectionMode.MANUAL, reloaded.mode)
            assertEquals("disk reload must preserve durable Last", driverA.id, reloaded.lastConnectedProfileId)
            assertEquals("disk reload must preserve Last anchor", driverA.bluetoothAddress, reloaded.lastConnectedAnchorAddress)
        } finally {
            firstWriteRelease.countDown()
            persistWorker.shutdownNow()
        }
    }
}
