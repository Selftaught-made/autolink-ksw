// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.executive

import android.app.Application
import android.os.Build
import androidx.core.content.ContextCompat
import com.andrerinas.openheadunit.R
import com.andrerinas.openheadunit.connection.carplaynative.ksw.KswCallBack
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * CR7-10 tests: green only with a committed session, neutral colour for idle/unknown holds,
 * failed holds keep ERROR colour (never green) even after refresh/teardown, typed HoldReason
 * loads all legacy persisted strings & maps unknown strings to neutral while still serializing
 * text for older APKs, and real step labels ("Calling iPhone", "Joining Wi-Fi", "Starting CarPlay")
 * appear on both tile and footer.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [Build.VERSION_CODES.Q])
class Cr710StatusAndColoursTest {

    private val driverCp = DriverProfile(
        id = "driver-cp",
        driverName = "Alex",
        deviceLabel = "iPhone",
        protocol = ProjectionProtocol.CARPLAY,
        bluetoothAddress = "02:AA:00:00:00:01",
        carPlayPairingId = "cp-a",
        enrollmentState = EnrollmentState.ENROLLED,
    )

    @Test
    fun `idle normal dot colour is neutral and distinct from connected green`() {
        val ctx = RuntimeEnvironment.getApplication()
        val connectedColor = ContextCompat.getColor(ctx, R.color.exec_dot_connected)
        val normalColor = ContextCompat.getColor(ctx, R.color.exec_dot_normal)
        val idleColor = ContextCompat.getColor(ctx, R.color.exec_status_idle)
        assertNotEquals("exec_dot_normal must NOT be identical to exec_dot_connected green", connectedColor, normalColor)
        assertEquals("exec_dot_normal should match neutral idle colour", idleColor, normalColor)
    }

    @Test
    fun `Reconnect failed and Connection lost holds keep ERROR tone even after idle refresh and legacy reload`() {
        val ctx = RuntimeEnvironment.getApplication()
        val store = ExecutiveProfileStore(ctx)
        val failedReasons = listOf("Reconnect failed", "Manual connection failed", "Connection lost")
        for (reason in failedReasons) {
            val cfg = ExecutiveConfig(
                mode = ConnectionMode.LAST_CONNECTED,
                profiles = listOf(driverCp),
                holdState = PersistedHoldState(
                    manualHold = true,
                    holdReason = reason,
                    holdBootCount = 1,
                    holdWakeGeneration = 0L,
                ),
            )
            store.save(cfg)
            val reloaded = store.load()
            assertEquals("legacy text must round-trip for older APK", reason, reloaded.holdState.holdReason)

            val policy = ExecutiveLauncherPolicy(
                initialConfig = reloaded,
                initialEpoch = LifecycleEpoch(1, 0L),
            )
            val snap = policy.snapshot()
            assertEquals("$reason must keep ERROR tone on startup/idle refresh", FooterTone.ERROR, snap.footerTone)
            assertTrue(snap.footerMessage.contains(reason))
        }
    }

    @Test
    fun `only committed session gets CONNECTED tone and unknown legacy hold strings map to NORMAL`() {
        val policyUnknown = ExecutiveLauncherPolicy(
            initialConfig = ExecutiveConfig(
                mode = ConnectionMode.MANUAL,
                profiles = listOf(driverCp),
                holdState = PersistedHoldState(
                    manualHold = true,
                    holdReason = "Some future or old unknown hold text",
                    holdBootCount = 1,
                    holdWakeGeneration = 0L,
                ),
            ),
            initialEpoch = LifecycleEpoch(1, 0L),
        )
        assertEquals("unknown hold text must map to neutral NORMAL", FooterTone.NORMAL, policyUnknown.snapshot().footerTone)
        assertEquals("Some future or old unknown hold text", policyUnknown.snapshot().holdReason)

        // Fresh idle policy -> NORMAL (not green)
        val policy = ExecutiveLauncherPolicy(
            initialConfig = ExecutiveConfig(mode = ConnectionMode.MANUAL, profiles = listOf(driverCp)),
            initialEpoch = LifecycleEpoch(1, 0L),
        )
        assertEquals(FooterTone.NORMAL, policy.snapshot().footerTone)

        // Tap -> connecting -> BUSY
        val tap = policy.onUserTapProfile(driverCp.id, nowMs = 1_000L)
        assertEquals(FooterTone.BUSY, tap.snapshot.footerTone)
        val attemptId = tap.snapshot.activeAttempt!!.attemptId

        // Step labels update BOTH footer AND tile!
        val calling = policy.onAttemptDialResult(attemptId, KswCallBack.CallAddressResult.QUEUED)
        assertEquals("Calling iPhone", calling.snapshot.tiles.single().statusLabel)
        assertEquals("Calling iPhone", calling.snapshot.footerMessage)
        assertEquals(FooterTone.BUSY, calling.snapshot.footerTone)

        val joining = policy.onAttemptStageChanged(attemptId, "Joining Wi-Fi")
        assertEquals("Joining Wi-Fi", joining.snapshot.tiles.single().statusLabel)
        assertEquals("Joining Wi-Fi", joining.snapshot.footerMessage)
        assertEquals(FooterTone.BUSY, joining.snapshot.footerTone)

        val starting = policy.onAttemptStageChanged(attemptId, "Starting CarPlay")
        assertEquals("Starting CarPlay", starting.snapshot.tiles.single().statusLabel)
        assertEquals("Starting CarPlay", starting.snapshot.footerMessage)
        assertEquals(FooterTone.BUSY, starting.snapshot.footerTone)

        // Commit session -> CONNECTED (green!) on BOTH tile AND footer!
        val res = policy.tryReserveAdmission(
            transportToken = "tok-cp",
            protocol = ProjectionProtocol.CARPLAY,
            verifiedAddress = driverCp.bluetoothAddress,
            carPlayPairingId = driverCp.carPlayPairingId,
            nowMs = 2_000L,
        )
        val committed = policy.commitReservation(
            reservationId = res.reservation!!.reservationId,
            verifiedAddress = driverCp.bluetoothAddress,
            carPlayPairingId = driverCp.carPlayPairingId,
            nowMs = 2_500L,
        )
        assertEquals(TileStatus.CONNECTED, committed.snapshot.tiles.single().status)
        assertNotEquals(
            "committed session must use a dedicated CONNECTED footer tone distinct from idle NORMAL",
            FooterTone.NORMAL,
            committed.snapshot.footerTone,
        )
        assertEquals("CONNECTED", committed.snapshot.footerTone.name)

        // Tapping connected tile keeps CONNECTED footer tone
        val retap = policy.onUserTapProfile(driverCp.id, nowMs = 3_000L)
        assertEquals("CONNECTED", retap.snapshot.footerTone.name)
    }
}
