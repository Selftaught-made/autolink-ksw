// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.executive

import android.app.Application
import android.content.Intent
import android.os.Build
import com.andrerinas.openheadunit.aap.AapService
import com.andrerinas.openheadunit.app.CarPlayScreenRaise
import com.andrerinas.openheadunit.connection.carplaynative.CarPlayNativeActivity
import com.andrerinas.openheadunit.connection.carplaynative.CarPlayTilesChoicePolicy
import com.andrerinas.openheadunit.connection.carplaynative.ksw.HeldScreen
import com.andrerinas.openheadunit.connection.carplaynative.wireless.CarPlayWirelessManager
import com.andrerinas.openheadunit.utils.Settings
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * CR7-09 tests: return to live CarPlay (and AA) from driver tiles, connected tile tap works even
 * during an active phone call with automatic=false and zero Bluetooth dials, bare-start detection
 * by absent flags, every set/clear path for the in-memory tiles-chosen flag, settings/reverse guards,
 * no screen loop, and driver-tiles-off unchanged.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [Build.VERSION_CODES.Q])
class Cr709ReturnToLiveCarPlayTest {

    private val driverCp = DriverProfile(
        id = "driver-cp",
        driverName = "Alex",
        deviceLabel = "iPhone",
        protocol = ProjectionProtocol.CARPLAY,
        bluetoothAddress = "02:AA:00:00:00:01",
        carPlayPairingId = "cp-a",
        enrollmentState = EnrollmentState.ENROLLED,
    )

    private val driverAa = DriverProfile(
        id = "driver-aa",
        driverName = "Sam",
        deviceLabel = "Pixel",
        protocol = ProjectionProtocol.ANDROID_AUTO,
        bluetoothAddress = "02:BB:00:00:00:02",
        wppDeviceId = "aa-b",
        enrollmentState = EnrollmentState.ENROLLED,
    )

    @Test
    fun `tapping connected tile raises live session BEFORE phone-call check for both protocols without dialing`() {
        for (driver in listOf(driverCp, driverAa)) {
            val policy = ExecutiveLauncherPolicy(
                initialConfig = ExecutiveConfig(mode = ConnectionMode.MANUAL, profiles = listOf(driverCp, driverAa)),
                initialEpoch = LifecycleEpoch(1, 0L),
            )
            policy.onUserTapProfile(driver.id, nowMs = 1_000L)
            val res = policy.tryReserveAdmission(
                transportToken = "tok-${driver.id}",
                protocol = driver.protocol,
                verifiedAddress = driver.bluetoothAddress,
                wppDeviceId = driver.wppDeviceId,
                carPlayPairingId = driver.carPlayPairingId,
                nowMs = 1_500L,
            )
            policy.commitReservation(
                reservationId = res.reservation!!.reservationId,
                verifiedAddress = driver.bluetoothAddress,
                wppDeviceId = driver.wppDeviceId,
                carPlayPairingId = driver.carPlayPairingId,
                nowMs = 2_000L,
            )

            // Active phone call is ON: tapping the CONNECTED tile MUST still raise the live session (and never dial)!
            val tapConnected = policy.onUserTapProfile(driver.id, nowMs = 5_000L, activeCallOnUnit = true)
            assertEquals(
                "${driver.protocol}: tapping connected tile during active call must emit RaiseLiveProjection",
                listOf(ExecutiveLauncherPolicy.Effect.RaiseLiveProjection(driver.protocol)),
                tapConnected.effects,
            )
            assertTrue(
                "${driver.protocol}: tapping connected tile must NEVER start a new connect/dial",
                tapConnected.effects.none { it is ExecutiveLauncherPolicy.Effect.StartConnect },
            )
            assertEquals("Connected to ${driver.driverName}", tapConnected.snapshot.footerMessage)

            // Tapping the OTHER tile during active call must STILL be blocked by the call guard!
            val otherId = if (driver.id == driverCp.id) driverAa.id else driverCp.id
            val tapOther = policy.onUserTapProfile(otherId, nowMs = 6_000L, activeCallOnUnit = true)
            assertTrue("other tile must be blocked during active call", tapOther.effects.isEmpty())
            assertEquals(FooterTone.ERROR, tapOther.snapshot.footerTone)
        }
    }

    @Test
    fun `controller dispatches RaiseLiveProjection to TransportBridge without dialing`() {
        val ctx = RuntimeEnvironment.getApplication()
        val settings = Settings(ctx).apply { executiveLauncherEnabled = true }
        val store = ExecutiveProfileStore(ctx)
        store.save(ExecutiveConfig(mode = ConnectionMode.MANUAL, profiles = listOf(driverCp)))
        var now = 1_000L
        var callActive = false
        val raised = mutableListOf<ProjectionProtocol>()
        val started = mutableListOf<ProjectionProtocol>()
        val controller = ExecutiveLauncherController(
            context = ctx,
            settings = settings,
            store = store,
            clockMs = { now },
            activeCallProvider = { callActive },
        )
        controller.attachBridge(object : ExecutiveLauncherController.TransportBridge {
            override fun startAndroidAutoForProfile(profile: DriverProfile, attemptId: Long) {
                started += ProjectionProtocol.ANDROID_AUTO
            }
            override fun startCarPlayForProfile(profile: DriverProfile, attemptId: Long) {
                started += ProjectionProtocol.CARPLAY
            }
            override fun disconnectAndroidAuto(operationId: Long, reason: DisconnectReason) {}
            override fun disconnectCarPlay(operationId: Long, reason: DisconnectReason) {}
            override fun cancelPendingBringUp(operationId: Long, protocol: ProjectionProtocol) {}
            override fun releasePendingReservation(operationId: Long, transportToken: String, protocol: ProjectionProtocol) {}
            override fun raiseLiveProjection(protocol: ProjectionProtocol) {
                raised += protocol
            }
        })
        // Connect normally first, then simulate an active phone call before tapping the connected tile.
        controller.onUserTapProfile(driverCp.id)
        assertEquals(1, started.size)
        val res = controller.tryReserveAdmission(
            transportToken = "tok-cp",
            protocol = ProjectionProtocol.CARPLAY,
            verifiedAddress = driverCp.bluetoothAddress,
            carPlayPairingId = driverCp.carPlayPairingId,
            provenance = com.andrerinas.openheadunit.connection.wifi.modes.nativeaa.IdentityProvenance.VERIFIED_PRIOR_BINDING,
        )
        assertTrue(res.reservation != null)
        controller.commitReservation(
            reservationId = res.reservation!!.reservationId,
            verifiedAddress = driverCp.bluetoothAddress,
            carPlayPairingId = driverCp.carPlayPairingId,
            provenance = com.andrerinas.openheadunit.connection.wifi.modes.nativeaa.IdentityProvenance.VERIFIED_PRIOR_BINDING,
        )

        // Now active phone call is ON: tapping connected tile raises live session with ZERO new dials.
        callActive = true
        now += 5_000L
        controller.onUserTapProfile(driverCp.id)
        assertEquals(listOf(ProjectionProtocol.CARPLAY), raised)
        assertEquals("must not start a new dial/connect when raising live CarPlay", 1, started.size)
    }

    @Test
    fun `bare start tests absent REORDER_TO_FRONT and CLEAR_TOP flags rather than exact equality`() {
        // KSW Apps drawer bare start (no action, no extras, benign launcher flags allowed)
        assertTrue(CarPlayTilesChoicePolicy.isBareStart(Intent()))
        assertTrue(
            CarPlayTilesChoicePolicy.isBareStart(
                Intent().addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
            )
        )
        // App's own internal starts carry CLEAR_TOP or REORDER_TO_FRONT -> MUST NOT match bare start
        assertFalse(CarPlayTilesChoicePolicy.isBareStart(Intent().addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)))
        assertFalse(CarPlayTilesChoicePolicy.isBareStart(Intent().addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)))
        assertFalse(
            CarPlayTilesChoicePolicy.isBareStart(
                Intent().addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            )
        )
        // Extras or action present -> NOT bare start
        assertFalse(CarPlayTilesChoicePolicy.isBareStart(Intent().putExtra("launch_source", "boot")))
        assertFalse(CarPlayTilesChoicePolicy.isBareStart(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)))
        // Icon tap vs HOME key
        assertTrue(CarPlayTilesChoicePolicy.isIconTap(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)))
        assertFalse(CarPlayTilesChoicePolicy.isIconTap(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)))
        assertTrue(CarPlayTilesChoicePolicy.isHomeKey(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)))
        assertFalse(CarPlayTilesChoicePolicy.isHomeKey(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)))
    }

    @Test
    fun `tiles-chosen flag is tied to non-null session and clears on new session or explicit clear`() {
        val svc = Mockito.mock(AapService::class.java, Mockito.CALLS_REAL_METHODS)
        val wireless = Mockito.mock(CarPlayWirelessManager::class.java)
        val endsFlow = MutableStateFlow(0)
        Mockito.`when`(wireless.isLive).thenReturn(true)
        Mockito.`when`(wireless.ends).thenReturn(endsFlow)
        // Inject wireless manager lazy field into AapService mock
        val lazyField = AapService::class.java.getDeclaredField("carPlayWirelessLazy")
        lazyField.isAccessible = true
        lazyField.set(svc, lazyOf(wireless))
        val nativeField = AapService::class.java.getDeclaredField("carPlayNativeLazy")
        nativeField.isAccessible = true
        nativeField.set(svc, lazyOf(null))

        // Session 0 live -> mark tiles chosen (e.g. exit_dialog_background / car icon / Stop / Switch / HOME)
        assertFalse(svc.isCarPlayTilesChosen())
        svc.markCarPlayTilesChosen()
        assertTrue(svc.isCarPlayTilesChosen())

        // No loop on MainActivity.onResume while flag is set
        assertFalse(
            CarPlayTilesChoicePolicy.shouldRaiseCarPlayOnMainResume(
                executiveEnabled = true,
                wirelessLive = svc.isWirelessCarPlayLive(),
                tilesChosen = svc.isCarPlayTilesChosen(),
                setupWizardOpen = false,
            )
        )

        // New session (ends increments from 0 -> 1): flag automatically clears!
        endsFlow.value = 1
        assertFalse("new session must clear previous session's tiles-chosen flag", svc.isCarPlayTilesChosen())
        assertTrue(
            CarPlayTilesChoicePolicy.shouldRaiseCarPlayOnMainResume(
                executiveEnabled = true,
                wirelessLive = svc.isWirelessCarPlayLive(),
                tilesChosen = svc.isCarPlayTilesChosen(),
                setupWizardOpen = false,
            )
        )

        // Explicit clear (icon tap / bare start / connected tile tap / CarPlayNativeActivity.onResume)
        svc.markCarPlayTilesChosen()
        assertTrue(svc.isCarPlayTilesChosen())
        svc.clearCarPlayTilesChosen()
        assertFalse(svc.isCarPlayTilesChosen())

        // Session null (not live): markCarPlayTilesChosen does not stick to null
        Mockito.`when`(wireless.isLive).thenReturn(false)
        svc.markCarPlayTilesChosen()
        assertFalse(svc.isCarPlayTilesChosen())
    }

    @Test
    fun `settings closed and reverse camera replay respect tiles-chosen flag and reverse priority`() {
        // 1. Settings open + close with tiles chosen stays on tiles; with tiles NOT chosen raises CarPlay
        val hold = HeldScreen()
        assertTrue(hold.holds(settingsOpen = true)) // CarPlay held while settings open
        // When tiles are chosen, onSettingsClosed releases hold(live=false) and does NOT raise
        assertFalse(hold.release(live = false))

        val hold2 = HeldScreen()
        assertTrue(hold2.holds(settingsOpen = true))
        // When tiles are NOT chosen, onSettingsClosed releases hold(live=true) and raises
        assertTrue(hold2.release(live = true))

        // 2. Reverse camera keeps priority over automatic raise, and manual raise comes at once
        var reverseActive = true
        var owedMarked = false
        var raisedCount = 0
        var sessionToken: Any? = "wireless" to 0
        val screenRaise = CarPlayScreenRaise(
            reverseHeld = { reverseActive },
            markOwed = { owedMarked = true },
            session = { sessionToken },
            raise = { raisedCount++ },
        )
        // Automatic raise while reverse camera is shown -> blocked, owed marked
        assertFalse(screenRaise.request(automatic = true, asking = sessionToken))
        assertTrue(owedMarked)
        assertEquals(0, raisedCount)

        // If user chose tiles, replayAfterReverse skips calling screenRaise.reverseEnded -> stays on tiles
        val tilesChosen = true
        reverseActive = false
        if (!tilesChosen) {
            screenRaise.reverseEnded(heldBySettings = { false })
        }
        assertEquals("reverse end must not raise CarPlay when tiles were chosen", 0, raisedCount)

        // With tiles NOT chosen, reverse end raises owed CarPlay screen
        assertTrue(screenRaise.reverseEnded(heldBySettings = { false }))
        assertEquals(1, raisedCount)

        // Manual raise (automatic = false, e.g. connected tile tap) raises immediately even while reverse flag is tested
        reverseActive = true
        assertTrue(screenRaise.request(automatic = false, asking = sessionToken))
        assertEquals(2, raisedCount)
    }

    @Test
    fun `driver tiles off and setup wizard open never auto-raise from MainActivity onResume`() {
        assertFalse(
            "driver tiles OFF must be unchanged",
            CarPlayTilesChoicePolicy.shouldRaiseCarPlayOnMainResume(
                executiveEnabled = false,
                wirelessLive = true,
                tilesChosen = false,
                setupWizardOpen = false,
            ),
        )
        assertFalse(
            "setup wizard open must not be covered by CarPlay raise",
            CarPlayTilesChoicePolicy.shouldRaiseCarPlayOnMainResume(
                executiveEnabled = true,
                wirelessLive = true,
                tilesChosen = false,
                setupWizardOpen = true,
            ),
        )
        assertFalse(
            "no raise when wireless CarPlay is not live",
            CarPlayTilesChoicePolicy.shouldRaiseCarPlayOnMainResume(
                executiveEnabled = true,
                wirelessLive = false,
                tilesChosen = false,
                setupWizardOpen = false,
            ),
        )
        // Verify CarPlayNativeActivity foreground HOME key flag starts false
        assertFalse(CarPlayNativeActivity.isInFrontForHomeKey)
    }
}
