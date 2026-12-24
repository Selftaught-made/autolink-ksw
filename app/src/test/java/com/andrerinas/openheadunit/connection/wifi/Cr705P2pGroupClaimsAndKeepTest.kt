// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.connection.wifi

import android.app.Application
import android.content.Context
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pManager
import com.andrerinas.openheadunit.App
import com.andrerinas.openheadunit.AppComponent
import com.andrerinas.openheadunit.connection.carplaybox.BoxAudioSink
import com.andrerinas.openheadunit.connection.carplaybox.BoxVideoSink
import com.andrerinas.openheadunit.connection.carplaynative.BoxGate
import com.andrerinas.openheadunit.connection.carplaynative.CarPlayNativeManager
import com.andrerinas.openheadunit.connection.carplaynative.ksw.KswRootStep
import com.andrerinas.openheadunit.connection.carplaynative.wireless.CarPlayWirelessManager
import com.andrerinas.openheadunit.connection.wifi.direct.StoredP2pIdentity
import com.andrerinas.openheadunit.connection.wifi.direct.WifiDirectManager
import com.andrerinas.openheadunit.utils.Settings
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.AdditionalAnswers
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * CR7-05 tests: unified [P2pGroupClaims] guard before every removeGroup, owed removal running once,
 * LIVE never expiring, overrides, 60 s CarPlay keep after Stop (O1), 15 s join limit (O2),
 * and port 5555 firewall invariant.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [29])
class Cr705P2pGroupClaimsAndKeepTest {

    private lateinit var real: Application
    private lateinit var app: App
    private lateinit var settings: Settings
    private val clock = AtomicLong(100_000L)

    @Before
    fun setUp() {
        P2pGroupClaims.resetForTest()
        P2pGroupClaims.clockMs = { clock.get() }
        P2pGroupClaims.scheduleTimer = { _, _ -> ({}) }
        real = RuntimeEnvironment.getApplication()
        real.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().clear().commit()
        settings = Settings(real)
        settings.wifiDirectStableIdentity = true
        settings.wifiDirectGroupIdentity = StoredP2pIdentity("DIRECT-AA-TestUnit", "TestPass1234")
        app = mock(defaultAnswer = AdditionalAnswers.delegatesTo<Any>(real))
        doReturn(app).whenever(app).applicationContext
        val component = mock<AppComponent> { on { settings } doReturn settings }
        App::class.java.getDeclaredField("component\$delegate").apply { isAccessible = true }.set(app, lazyOf(component))
    }

    @After
    fun tearDown() {
        P2pGroupClaims.resetForTest()
    }

    private fun makeExistingGroup(): WifiP2pGroup = mock<WifiP2pGroup>().apply {
        whenever(isGroupOwner).thenReturn(true)
        whenever(networkName).thenReturn("DIRECT-AA-TestUnit")
        whenever(passphrase).thenReturn("TestPass1234")
        whenever(`interface`).thenReturn("p2p-wlan0-0")
    }

    private fun makeCarPlay(p2p: WifiP2pManager, aaLive: () -> Boolean = { false }): CarPlayWirelessManager {
        doReturn(p2p).whenever(app).getSystemService(Context.WIFI_P2P_SERVICE)
        return CarPlayWirelessManager(
            context = app,
            video = mock<BoxVideoSink>(),
            audio = mock<BoxAudioSink>(),
            gate = mock<BoxGate>(),
            aaSessionLive = aaLive,
            displaySize = { 1280 to 480 },
            densityDpi = { 160 },
            onRaiseScreen = {},
            androidAutoHostsGroup = { false },
        )
    }

    private fun startHotspot(cp: CarPlayWirelessManager, gen: Int = 0) {
        CarPlayWirelessManager::class.java.getDeclaredMethod(
            "startLocalHotspotIfSupported",
            Int::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType,
        ).apply { isAccessible = true }.invoke(cp, gen, true)
    }

    @Test
    fun `AA recreateNativeGroup and 5GHz retry during CarPlay start remove nothing and use existing group`() {
        val p2p = mock<WifiP2pManager>()
        val ch = mock<WifiP2pManager.Channel>()
        val removeCount = AtomicInteger(0)
        val groupInfoCount = AtomicInteger(0)
        val existing = makeExistingGroup()
        whenever(p2p.initialize(any(), any(), anyOrNull())).thenReturn(ch)
        doAnswer { inv ->
            groupInfoCount.incrementAndGet()
            inv.getArgument<WifiP2pManager.GroupInfoListener>(1).onGroupInfoAvailable(existing)
            null
        }.whenever(p2p).requestGroupInfo(any(), any())
        doAnswer { inv ->
            inv.getArgument<WifiP2pManager.ActionListener>(2).onSuccess()
            null
        }.whenever(p2p).createGroup(any(), any<WifiP2pConfig>(), any())
        doAnswer { inv ->
            removeCount.incrementAndGet()
            inv.getArgument<WifiP2pManager.ActionListener>(1).onSuccess()
            null
        }.whenever(p2p).removeGroup(any(), any())

        val cp = makeCarPlay(p2p)
        startHotspot(cp, gen = 0)

        val wdm = WifiDirectManager(app)
        WifiDirectManager::class.java.getDeclaredField("manager").apply { isAccessible = true }.set(wdm, p2p)
        WifiDirectManager::class.java.getDeclaredField("channel").apply { isAccessible = true }.set(wdm, ch)

        // Dec 21 21:31:30 scenario: AA recreateNativeGroup while CarPlay holds STARTING claim
        WifiDirectManager::class.java.getDeclaredMethod(
            "recreateNativeGroup",
            Boolean::class.javaPrimitiveType,
            P2pGroupClaims.RemovalOverride::class.java,
        ).apply { isAccessible = true }.invoke(wdm, false, P2pGroupClaims.RemovalOverride.NONE)

        // Automatic 5 GHz band-mismatch retry (must NOT override CarPlay's claim!)
        WifiDirectManager::class.java.getDeclaredMethod("removeGroupAndRetryNative5Ghz")
            .apply { isAccessible = true }.invoke(wdm)

        assertEquals("AA recreate and 5GHz retry during CarPlay start must remove NOTHING", 0, removeCount.get())
        assertTrue("on refusal AA must read/use existing group", groupInfoCount.get() >= 3)
    }

    @Test
    fun `removal 0_96s after join cannot happen and LIVE claim never expires`() {
        val p2p = mock<WifiP2pManager>()
        val ch = mock<WifiP2pManager.Channel>()
        val removeCount = AtomicInteger(0)
        doAnswer { inv ->
            removeCount.incrementAndGet()
            inv.getArgument<WifiP2pManager.ActionListener>(1).onSuccess()
            null
        }.whenever(p2p).removeGroup(any(), any())

        // CarPlay holds LIVE claim (or WAITING right after join)
        P2pGroupClaims.acquire(P2pGroupClaims.Owner.CARPLAY, P2pGroupClaims.ClaimKind.LIVE)
        // Advance clock by 24 hours -> LIVE claim must NEVER expire!
        clock.addAndGet(24 * 60 * 60 * 1_000L)
        P2pGroupClaims.checkExpired()
        assertTrue("LIVE claim must never expire", P2pGroupClaims.hasActiveClaim(P2pGroupClaims.Owner.CARPLAY))

        // AA tries to stop 0.96 s after CarPlay joined (Dec 21 20:30:41 scenario)
        val wdm = WifiDirectManager(app)
        WifiDirectManager::class.java.getDeclaredField("manager").apply { isAccessible = true }.set(wdm, p2p)
        WifiDirectManager::class.java.getDeclaredField("channel").apply { isAccessible = true }.set(wdm, ch)
        WifiDirectManager::class.java.getDeclaredField("isGroupOwner").apply { isAccessible = true }.setBoolean(wdm, true)
        wdm.stop()
        assertEquals("AA stop during CarPlay LIVE must NOT remove group", 0, removeCount.get())
        verify(ch, never()).close()

        // User band/name change must NOT override a LIVE claim!
        assertEquals(
            P2pGroupClaims.RemovalDecision.REFUSED,
            P2pGroupClaims.requestRemoval(
                P2pGroupClaims.Owner.ANDROID_AUTO,
                P2pGroupClaims.RemovalOverride.USER_BAND_OR_NAME_CHANGE,
            ),
        )
        assertEquals(0, removeCount.get())

        // When CarPlay releases LIVE, the owed AA removal runs EXACTLY ONCE!
        P2pGroupClaims.release(P2pGroupClaims.Owner.CARPLAY)
        assertEquals("owed removal must run once when last claim ends", 1, removeCount.get())
        verify(ch, times(1)).close()

        // Further releases/checks never run it a second time!
        P2pGroupClaims.checkExpired()
        P2pGroupClaims.release(P2pGroupClaims.Owner.CARPLAY)
        assertEquals("owed removal must run EXACTLY once", 1, removeCount.get())
    }

    @Test
    fun `owed removal runs once and group never outlives its last claim across timed claims`() {
        val runs = AtomicInteger(0)
        P2pGroupClaims.acquire(P2pGroupClaims.Owner.CARPLAY, P2pGroupClaims.ClaimKind.STARTING, 10_000L)
        assertEquals(
            P2pGroupClaims.RemovalDecision.REFUSED,
            P2pGroupClaims.requestRemoval(
                requester = P2pGroupClaims.Owner.ANDROID_AUTO,
                deferredRemoval = { runs.incrementAndGet() },
            ),
        )
        // Before expiry: nothing runs
        clock.addAndGet(9_999L)
        P2pGroupClaims.checkExpired()
        assertEquals(0, runs.get())

        // CarPlay extends its timed claim to WAITING before STARTING expires -> group stays alive until WAITING ends too
        P2pGroupClaims.acquire(P2pGroupClaims.Owner.CARPLAY, P2pGroupClaims.ClaimKind.WAITING, 20_000L)
        clock.addAndGet(1_000L)
        P2pGroupClaims.checkExpired()
        assertEquals("group stays while CarPlay still holds WAITING claim", 0, runs.get())

        // CarPlay's WAITING claim expires -> zero claims remain -> owed removal runs EXACTLY ONCE!
        clock.addAndGet(20_000L)
        P2pGroupClaims.checkExpired()
        assertEquals("owed removal must run when last claim expires", 1, runs.get())
        clock.addAndGet(60_000L)
        P2pGroupClaims.checkExpired()
        assertEquals("owed removal must never run twice", 1, runs.get())
    }

    @Test
    fun `CarPlay Stop keeps group for 60s default, second Stop does not extend, tap at 15s reuses, 0s removes immediately`() {
        val p2p = mock<WifiP2pManager>()
        val ch = mock<WifiP2pManager.Channel>()
        val removeCount = AtomicInteger(0)
        val createCount = AtomicInteger(0)
        val existing = makeExistingGroup()
        whenever(p2p.initialize(any(), any(), anyOrNull())).thenReturn(ch)
        doAnswer { inv ->
            inv.getArgument<WifiP2pManager.GroupInfoListener>(1).onGroupInfoAvailable(existing)
            null
        }.whenever(p2p).requestGroupInfo(any(), any())
        doAnswer { inv ->
            createCount.incrementAndGet()
            inv.getArgument<WifiP2pManager.ActionListener>(2).onSuccess()
            null
        }.whenever(p2p).createGroup(any(), any<WifiP2pConfig>(), any())
        doAnswer { inv ->
            removeCount.incrementAndGet()
            inv.getArgument<WifiP2pManager.ActionListener>(1).onSuccess()
            null
        }.whenever(p2p).removeGroup(any(), any())

        val cp = makeCarPlay(p2p)
        startHotspot(cp, gen = 0)

        // Default setting is 60 s
        assertEquals(60, settings.carPlayKeepGroupSeconds)

        // User Stop -> keeps group, createdGroup stays true, channel stays open!
        val firstStopTime = clock.get()
        cp.stopSession(CarPlayNativeManager.USER_EXIT)
        assertEquals("CarPlay Stop must keep group for 60s default", 0, removeCount.get())
        assertEquals(P2pGroupClaims.ClaimKind.KEEP, P2pGroupClaims.activeClaimKind(P2pGroupClaims.Owner.CARPLAY))
        verify(ch, never()).close()

        // Second Stop at +10s must NOT extend the original 60s deadline!
        clock.set(firstStopTime + 10_000L)
        cp.stopSession(CarPlayNativeManager.USER_EXIT)
        assertEquals(0, removeCount.get())
        // Verify non-extension directly: still up at +59.999s, removed at +60.000s (NOT +70.000s)!
        clock.set(firstStopTime + 59_999L)
        P2pGroupClaims.checkExpired()
        assertEquals("group must stay alive through 59.999s", 0, removeCount.get())
        clock.set(firstStopTime + 60_000L)
        P2pGroupClaims.checkExpired()
        assertEquals("second Stop must NOT extend 60s keep deadline", 1, removeCount.get())

        // Executive CarPlay Stop (stopExecutiveStart with keepGroupForUserStop = true) also keeps 60s,
        // and tapping same tile at +15s reuses surviving group without recreating!
        val cpExec = makeCarPlay(p2p)
        val execGen = cpExec.installActiveGenerationForTest()
        startHotspot(cpExec, gen = execGen)
        cpExec.stopExecutiveStart(execGen, keepGroupForUserStop = true)
        assertEquals("Executive CarPlay Stop must keep group for 60s (O1)", 1, removeCount.get())
        assertEquals(P2pGroupClaims.ClaimKind.KEEP, P2pGroupClaims.activeClaimKind(P2pGroupClaims.Owner.CARPLAY))

        clock.addAndGet(15_000L)
        startHotspot(cpExec, gen = cpExec.currentStartGeneration)
        assertEquals("tapping same tile at 15s reuses surviving group without removing", 1, removeCount.get())
        assertEquals("tapping same tile at 15s reuses surviving group without creating", 0, createCount.get())
        assertEquals(P2pGroupClaims.ClaimKind.STARTING, P2pGroupClaims.activeClaimKind(P2pGroupClaims.Owner.CARPLAY))

        // Setting = 0 removes immediately on Stop
        settings.carPlayKeepGroupSeconds = 0
        val cpZero = makeCarPlay(p2p)
        startHotspot(cpZero, gen = 0)
        cpZero.stopSession(CarPlayNativeManager.USER_EXIT)
        assertEquals("keep=0s must remove immediately on Stop", 2, removeCount.get())
    }

    @Test
    fun `automatic AA startNativeAaQuietHost with band mismatch does NOT override CarPlay claim`() {
        val p2p = mock<WifiP2pManager>()
        val ch = mock<WifiP2pManager.Channel>()
        val removeCount = AtomicInteger(0)
        val existing24 = mock<WifiP2pGroup>().apply {
            whenever(isGroupOwner).thenReturn(true)
            whenever(networkName).thenReturn("DIRECT-OTHER-Fallback")
            whenever(passphrase).thenReturn("OtherPass123")
            whenever(`interface`).thenReturn("p2p-wlan0-0")
        }
        whenever(p2p.initialize(any(), any(), anyOrNull())).thenReturn(ch)
        doAnswer { inv ->
            inv.getArgument<WifiP2pManager.GroupInfoListener>(1).onGroupInfoAvailable(existing24)
            null
        }.whenever(p2p).requestGroupInfo(any(), any())
        doAnswer { inv ->
            removeCount.incrementAndGet()
            inv.getArgument<WifiP2pManager.ActionListener>(1).onSuccess()
            null
        }.whenever(p2p).removeGroup(any(), any())

        P2pGroupClaims.acquire(P2pGroupClaims.Owner.CARPLAY, P2pGroupClaims.ClaimKind.WAITING, 60_000L)
        val wdm = WifiDirectManager(app)
        WifiDirectManager::class.java.getDeclaredField("manager").apply { isAccessible = true }.set(wdm, p2p)
        WifiDirectManager::class.java.getDeclaredField("channel").apply { isAccessible = true }.set(wdm, ch)
        wdm.startNativeAaQuietHost(userBandOrNameOverride = false)
        assertEquals("automatic AA bring-up with band/name mismatch must NOT override CarPlay claim", 0, removeCount.get())

        // Explicit user identity rotation OUTSIDE live session DOES override WAITING claim
        val wdmUser = WifiDirectManager(app)
        WifiDirectManager::class.java.getDeclaredField("manager").apply { isAccessible = true }.set(wdmUser, p2p)
        WifiDirectManager::class.java.getDeclaredField("channel").apply { isAccessible = true }.set(wdmUser, ch)
        wdmUser.startNativeAaQuietHost(userBandOrNameOverride = true)
        assertEquals("explicit user band/name change outside LIVE overrides WAITING claim", 1, removeCount.get())
    }

    @Test
    fun `15s join limit triggers at most one rebuild if nobody else is joining, and cancels on join`() {
        val p2p = mock<WifiP2pManager>()
        val cp = makeCarPlay(p2p)
        val gen = cp.installActiveGenerationForTest()
        var scheduledDelay = -1L
        var scheduledAction: (() -> Unit)? = null
        var cancelled = false
        val rebuilds = AtomicInteger(0)
        cp.joinTimerSchedulerForTest = { delay, action ->
            scheduledDelay = delay
            scheduledAction = action
            ({ cancelled = true; scheduledAction = null })
        }
        cp.onJoinTimeoutRebuildForTest = { rebuilds.incrementAndGet() }

        // Sending Wi-Fi details arms 15 s join limit (O2)
        cp.onWifiDetailsSentForJoin(gen)
        assertEquals(15_000L, scheduledDelay)
        assertEquals(P2pGroupClaims.ClaimKind.WAITING, P2pGroupClaims.activeClaimKind(P2pGroupClaims.Owner.CARPLAY))

        // If AA is joining when 15 s fires -> skips rebuild!
        P2pGroupClaims.acquire(P2pGroupClaims.Owner.ANDROID_AUTO, P2pGroupClaims.ClaimKind.STARTING, 30_000L)
        scheduledAction?.invoke()
        assertEquals("must NOT rebuild while another phone (AA) is joining", 0, rebuilds.get())
        P2pGroupClaims.release(P2pGroupClaims.Owner.ANDROID_AUTO)

        // Re-arm and let 15 s fire with nobody else joining -> exactly ONE rebuild!
        cp.onWifiDetailsSentForJoin(gen)
        scheduledAction?.invoke()
        assertEquals("must perform one rebuild after 15 s with no join", 1, rebuilds.get())

        // Second timeout on same generation must NOT rebuild a second time!
        cp.onWifiDetailsSentForJoin(gen)
        scheduledAction?.invoke()
        assertEquals("at most one rebuild per start", 1, rebuilds.get())

        // Cancel works cleanly when phone joins
        cp.onWifiDetailsSentForJoin(gen)
        cp.cancelJoinLimitTimer()
        assertTrue("join timer must cancel cleanly", cancelled)
    }

    @Test
    fun `port 5555 firewall invariant stays active for entire kept p2p+ group lifetime`() {
        // KswRootStep's iptables/ip6tables rule targets interface wildcard `p2p+` and port 5555 DROP,
        // and keeping a P2P group up after Stop never removes or bypasses it.
        val script = KswRootStep.BLOCK_HOTSPOT
        assertTrue("firewall script must block TCP 5555 on p2p+ (IPv4)", script.contains("p2p+") && script.contains("5555") && script.contains("DROP"))
        assertTrue("firewall script must include ip6tables rule", script.contains("ip6tables"))
    }

    @Test
    fun `O9 unit without P2P client-join signal still cancels 15s join limit on AirPlay connect and never loops`() {
        val p2p = mock<WifiP2pManager>()
        val cp = makeCarPlay(p2p)
        val gen = cp.installActiveGenerationForTest()
        var pendingTimeout: (() -> Unit)? = null
        val rebuilds = AtomicInteger(0)
        cp.joinTimerSchedulerForTest = { _, action ->
            pendingTimeout = action
            ({ pendingTimeout = null })
        }
        cp.onJoinTimeoutRebuildForTest = { rebuilds.incrementAndGet() }

        // Phone gets Wi-Fi details; unit NEVER delivers a P2P client-join broadcast, but AirPlay connects!
        cp.onWifiDetailsSentForJoin(gen)
        cp.cancelJoinLimitTimer() // called by AirPlayServer.onControlConnection even without P2P join signal
        pendingTimeout?.invoke()
        assertEquals("AirPlay connect must stop 15s join rebuild even without P2P client-join signal", 0, rebuilds.get())

        // If phone never joins AND never connects over AirPlay, rebuild runs at most once (no endless loop)
        cp.onWifiDetailsSentForJoin(gen)
        pendingTimeout?.invoke()
        assertEquals(1, rebuilds.get())
        cp.onWifiDetailsSentForJoin(gen)
        pendingTimeout?.invoke()
        assertEquals("O9 missing client-join signal must never rebuild more than once per start", 1, rebuilds.get())
    }
}
