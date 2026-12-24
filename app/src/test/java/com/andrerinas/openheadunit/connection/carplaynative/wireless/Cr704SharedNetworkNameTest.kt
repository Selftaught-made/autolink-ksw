// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.connection.carplaynative.wireless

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
import com.andrerinas.openheadunit.connection.wifi.direct.StoredP2pIdentity
import com.andrerinas.openheadunit.connection.wifi.direct.WifiDirectManager
import com.andrerinas.openheadunit.utils.AppLog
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
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.Collections

/**
 * CR7-04 tests: CarPlay shares [WifiDirectManager]'s group identity and band, follows the
 * 3-step refusal ladder (named+band -> named no-band -> plain), takes over existing groups
 * matching our identity (leaving foreign groups alone), respects retiring identities, and
 * never logs the passphrase.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [29])
class Cr704SharedNetworkNameTest {

    private lateinit var real: Application
    private lateinit var app: App
    private lateinit var settings: Settings
    private val logs = Collections.synchronizedList(ArrayList<String>())
    private val prevLogger = AppLog.LOGGER

    @Before
    fun setUp() {
        real = RuntimeEnvironment.getApplication()
        real.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().clear().commit()
        settings = Settings(real)
        app = mock(defaultAnswer = AdditionalAnswers.delegatesTo<Any>(real))
        doReturn(app).whenever(app).applicationContext
        val component = mock<AppComponent> { on { settings } doReturn settings }
        App::class.java.getDeclaredField("component\$delegate").apply { isAccessible = true }.set(app, lazyOf(component))

        logs.clear()
        AppLog.LOGGER = object : AppLog.Logger {
            override fun println(priority: Int, tag: String, msg: String) {
                logs += msg
            }
        }
        settings.wifiDirectStableIdentity = true
        settings.wifiDirectGroupIdentity = StoredP2pIdentity("DIRECT-AA-TestUnit", "TestPass1234")
        settings.wifiDirectAdvertisedIdentity = null
        settings.wifiDirectRotationPending = false
        settings.wifiDirectBand = 1
    }

    @After
    fun tearDown() {
        AppLog.LOGGER = prevLogger
    }

    private fun makeManager(p2p: WifiP2pManager): CarPlayWirelessManager {
        doReturn(p2p).whenever(app).getSystemService(Context.WIFI_P2P_SERVICE)
        return CarPlayWirelessManager(
            context = app,
            video = mock<BoxVideoSink>(),
            audio = mock<BoxAudioSink>(),
            gate = mock<BoxGate>(),
            aaSessionLive = { false },
            displaySize = { 1280 to 480 },
            densityDpi = { 160 },
            onRaiseScreen = {},
            androidAutoHostsGroup = { false },
        )
    }

    private fun invokeStartLocalHotspot(mgr: CarPlayWirelessManager, startedGen: Int = 0) {
        val m = CarPlayWirelessManager::class.java.getDeclaredMethod(
            "startLocalHotspotIfSupported",
            Int::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType,
        ).apply { isAccessible = true }
        m.invoke(mgr, startedGen, true)
    }

    private fun readCreatedGroup(mgr: CarPlayWirelessManager): Boolean {
        val f = CarPlayWirelessManager::class.java.getDeclaredField("createdGroup").apply { isAccessible = true }
        return f.getBoolean(mgr)
    }

    private fun cfgNetworkName(cfg: WifiP2pConfig): String? =
        WifiP2pConfig::class.java.getDeclaredField("networkName").apply { isAccessible = true }.get(cfg) as? String

    private fun cfgPassphrase(cfg: WifiP2pConfig): String? =
        WifiP2pConfig::class.java.getDeclaredField("passphrase").apply { isAccessible = true }.get(cfg) as? String

    private fun cfgBand(cfg: WifiP2pConfig): Int =
        WifiP2pConfig::class.java.getDeclaredField("groupOwnerBand").apply { isAccessible = true }.getInt(cfg)

    @Test
    fun `CarPlay creates group with shared identity and band, matches AA name across CP-AA-CP, and never logs passphrase`() {
        val p2p = mock<WifiP2pManager>()
        val ch = mock<WifiP2pManager.Channel>()
        val requestedConfigs = ArrayList<WifiP2pConfig>()
        var plainCreates = 0

        whenever(p2p.initialize(any(), any(), anyOrNull())).thenReturn(ch)
        doAnswer { inv ->
            inv.getArgument<WifiP2pManager.GroupInfoListener>(1).onGroupInfoAvailable(null)
            null
        }.whenever(p2p).requestGroupInfo(any(), any())
        doAnswer { inv ->
            requestedConfigs += inv.getArgument<WifiP2pConfig>(1)
            inv.getArgument<WifiP2pManager.ActionListener>(2).onSuccess()
            null
        }.whenever(p2p).createGroup(any(), any<WifiP2pConfig>(), any())
        doAnswer { inv ->
            plainCreates++
            inv.getArgument<WifiP2pManager.ActionListener>(1).onSuccess()
            null
        }.whenever(p2p).createGroup(any(), any<WifiP2pManager.ActionListener>())

        // CarPlay create #1
        val cp1 = makeManager(p2p)
        invokeStartLocalHotspot(cp1, startedGen = 0)

        // Android Auto uses the same identity function (via WifiDirectManager)
        val wdm = WifiDirectManager(app)
        val aaIdentityMethod = WifiDirectManager::class.java.getDeclaredMethod("chooseNativeGroupIdentity")
            .apply { isAccessible = true }
        val aaIdentity = aaIdentityMethod.invoke(wdm) as com.andrerinas.openheadunit.connection.wifi.direct.P2pGroupIdentity.Named

        // CarPlay create #2
        val cp2 = makeManager(p2p)
        invokeStartLocalHotspot(cp2, startedGen = 0)

        assertEquals("must call named createGroup(ch, config, listener) twice", 2, requestedConfigs.size)
        assertEquals("must not fall back to plain createGroup when named succeeds", 0, plainCreates)
        assertEquals(aaIdentity.networkName, cfgNetworkName(requestedConfigs[0]))
        assertEquals(aaIdentity.passphrase, cfgPassphrase(requestedConfigs[0]))
        assertEquals(aaIdentity.networkName, cfgNetworkName(requestedConfigs[1]))
        assertEquals(aaIdentity.passphrase, cfgPassphrase(requestedConfigs[1]))
        assertTrue("must never log passphrase", logs.none { "TestPass1234" in it })
    }

    @Test
    fun `refusal ladder falls back from named+band to named no-band to plain createGroup`() {
        val p2p = mock<WifiP2pManager>()
        val ch = mock<WifiP2pManager.Channel>()
        val requestedConfigs = ArrayList<WifiP2pConfig>()
        var plainCreates = 0

        whenever(p2p.initialize(any(), any(), anyOrNull())).thenReturn(ch)
        doAnswer { inv ->
            inv.getArgument<WifiP2pManager.GroupInfoListener>(1).onGroupInfoAvailable(null)
            null
        }.whenever(p2p).requestGroupInfo(any(), any())
        doAnswer { inv ->
            val cfg = inv.getArgument<WifiP2pConfig>(1)
            val l = inv.getArgument<WifiP2pManager.ActionListener>(2)
            requestedConfigs += cfg
            // Refuse BOTH step 1 (named+band) and step 2 (named no-band)
            l.onFailure(WifiP2pManager.ERROR)
            null
        }.whenever(p2p).createGroup(any(), any<WifiP2pConfig>(), any())
        doAnswer { inv ->
            plainCreates++
            inv.getArgument<WifiP2pManager.ActionListener>(1).onSuccess()
            null
        }.whenever(p2p).createGroup(any(), any<WifiP2pManager.ActionListener>())

        val cp = makeManager(p2p)
        invokeStartLocalHotspot(cp, startedGen = 0)

        assertEquals("must attempt named+band then named without band", 2, requestedConfigs.size)
        assertEquals("DIRECT-AA-TestUnit", cfgNetworkName(requestedConfigs[0]))
        assertEquals("DIRECT-AA-TestUnit", cfgNetworkName(requestedConfigs[1]))
        assertTrue("step 1 must request a band or frequency", cfgBand(requestedConfigs[0]) != WifiP2pConfig.GROUP_OWNER_BAND_AUTO)
        assertEquals("step 2 must leave band unspecified (AUTO)", WifiP2pConfig.GROUP_OWNER_BAND_AUTO, cfgBand(requestedConfigs[1]))
        assertEquals("step 3 must fall back to plain createGroup", 1, plainCreates)
        assertTrue("must never log passphrase", logs.none { "TestPass1234" in it })
    }

    @Test
    fun `existing group with our identity is taken over with removal duty while foreign group is left alone`() {
        // Case A: Existing group matches our name & passphrase -> createdGroup becomes true
        run {
            val p2p = mock<WifiP2pManager>()
            val ch = mock<WifiP2pManager.Channel>()
            val ours = mock<WifiP2pGroup>()
            whenever(ours.isGroupOwner).thenReturn(true)
            whenever(ours.networkName).thenReturn("DIRECT-AA-TestUnit")
            whenever(ours.passphrase).thenReturn("TestPass1234")
            whenever(ours.`interface`).thenReturn("p2p-wlan0-0")
            whenever(p2p.initialize(any(), any(), anyOrNull())).thenReturn(ch)
            doAnswer { inv ->
                inv.getArgument<WifiP2pManager.GroupInfoListener>(1).onGroupInfoAvailable(ours)
                null
            }.whenever(p2p).requestGroupInfo(any(), any())

            val cp = makeManager(p2p)
            invokeStartLocalHotspot(cp, startedGen = 0)
            assertTrue("existing group with our identity must be taken over with duty to remove", readCreatedGroup(cp))
        }

        // Case B: Foreign group (different name/key) -> createdGroup remains false
        run {
            val p2p = mock<WifiP2pManager>()
            val ch = mock<WifiP2pManager.Channel>()
            val foreign = mock<WifiP2pGroup>()
            whenever(foreign.isGroupOwner).thenReturn(true)
            whenever(foreign.networkName).thenReturn("DIRECT-ZZ-OtherDevice")
            whenever(foreign.passphrase).thenReturn("OtherPass999")
            whenever(foreign.`interface`).thenReturn("p2p-wlan0-0")
            whenever(p2p.initialize(any(), any(), anyOrNull())).thenReturn(ch)
            doAnswer { inv ->
                inv.getArgument<WifiP2pManager.GroupInfoListener>(1).onGroupInfoAvailable(foreign)
                null
            }.whenever(p2p).requestGroupInfo(any(), any())

            val cp = makeManager(p2p)
            invokeStartLocalHotspot(cp, startedGen = 0)
            assertFalse("foreign group must stay untouched (createdGroup=false)", readCreatedGroup(cp))
        }
    }

    @Test
    fun `retiring advertised identity is used once more by CarPlay`() {
        settings.wifiDirectAdvertisedIdentity = StoredP2pIdentity("DIRECT-AA-OldName", "OldPass9876")
        settings.wifiDirectGroupIdentity = StoredP2pIdentity("DIRECT-AA-NewName", "NewPass5432")
        settings.wifiDirectRotationPending = true

        val p2p = mock<WifiP2pManager>()
        val ch = mock<WifiP2pManager.Channel>()
        val requestedConfigs = ArrayList<WifiP2pConfig>()

        whenever(p2p.initialize(any(), any(), anyOrNull())).thenReturn(ch)
        doAnswer { inv ->
            inv.getArgument<WifiP2pManager.GroupInfoListener>(1).onGroupInfoAvailable(null)
            null
        }.whenever(p2p).requestGroupInfo(any(), any())
        doAnswer { inv ->
            requestedConfigs += inv.getArgument<WifiP2pConfig>(1)
            inv.getArgument<WifiP2pManager.ActionListener>(2).onSuccess()
            null
        }.whenever(p2p).createGroup(any(), any<WifiP2pConfig>(), any())

        val cp = makeManager(p2p)
        invokeStartLocalHotspot(cp, startedGen = 0)

        assertEquals(1, requestedConfigs.size)
        assertEquals("must bring up retiring advertised identity once more", "DIRECT-AA-OldName", cfgNetworkName(requestedConfigs[0]))
        assertEquals("OldPass9876", cfgPassphrase(requestedConfigs[0]))
        assertTrue("must never log passphrase", logs.none { "OldPass9876" in it || "NewPass5432" in it })
    }
}
