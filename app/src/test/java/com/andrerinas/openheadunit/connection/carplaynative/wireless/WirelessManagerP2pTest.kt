// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.connection.carplaynative.wireless

import android.app.Application
import android.content.Context
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pManager
import android.os.Looper
import com.andrerinas.openheadunit.App
import com.andrerinas.openheadunit.AppComponent
import com.andrerinas.openheadunit.connection.carplaybox.BoxAudioSink
import com.andrerinas.openheadunit.connection.carplaybox.BoxVideoSink
import com.andrerinas.openheadunit.connection.carplaynative.BoxGate
import com.andrerinas.openheadunit.connection.carplaynative.CarPlayIdentityFile
import com.andrerinas.openheadunit.connection.carplaynative.CarPlayIdentityFixtures as F
import com.andrerinas.openheadunit.connection.carplaynative.CarPlayIdentityImport
import com.andrerinas.openheadunit.connection.wifi.P2pGroupClaims
import com.andrerinas.openheadunit.utils.Settings
import java.net.InetAddress
import java.net.NetworkInterface
import java.time.Duration
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * R5-1, R5-7: the real [CarPlayWirelessManager] behind a fake Wi-Fi Direct service. The framework's answers come when
 * the test gives them, so creation, removal, late answers and the channel's retirement run in a fixed order. No real
 * socket is opened: the start never finds an address it could offer, or fails before it builds its server.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [29])
class WirelessManagerP2pTest {

    /** The Wi-Fi Direct service: requests are kept until the test answers them; a group query answers [group] at once. */
    private class FakeP2p {
        val manager = mock<WifiP2pManager>()
        val channels = Collections.synchronizedList(ArrayList<WifiP2pManager.Channel>())
        val creates = LinkedBlockingQueue<WifiP2pManager.ActionListener>()
        val removes = LinkedBlockingQueue<WifiP2pManager.ActionListener>()
        @Volatile var group: WifiP2pGroup? = null

        init {
            whenever(manager.initialize(any(), any(), anyOrNull())).thenAnswer { mock<WifiP2pManager.Channel>().also { channels += it } }
            doAnswer { (it.getArgument<WifiP2pManager.GroupInfoListener>(1)).onGroupInfoAvailable(group); null }
                .whenever(manager).requestGroupInfo(any(), any())
            doAnswer { creates.add(it.getArgument(1)); null }.whenever(manager).createGroup(any(), any<WifiP2pManager.ActionListener>())
            doAnswer { creates.add(it.getArgument(2)); null }.whenever(manager).createGroup(any(), any<WifiP2pConfig>(), any())
            doAnswer { removes.add(it.getArgument(1)); null }.whenever(manager).removeGroup(any(), any())
        }
    }

    private val real: Application = RuntimeEnvironment.getApplication()
    private val p2p = FakeP2p()
    private val app: App = mock(defaultAnswer = AdditionalAnswers.delegatesTo<Any>(real))
    @Volatile private var failLink = false
    @Volatile private var failSize = false
    @Volatile private var aaHostsGroup = false
    @Volatile private var interfaces: List<NetworkInterface> = emptyList()
    private val linkReads = AtomicInteger()
    private val pool = Executors.newCachedThreadPool()
    private lateinit var manager: CarPlayWirelessManager

    @Before fun setUp() {
        doReturn(app).whenever(app).applicationContext
        doReturn(p2p.manager).whenever(app).getSystemService(Context.WIFI_P2P_SERVICE)
        val component = mock<AppComponent> { on { settings } doReturn Settings(real) }
        App::class.java.getDeclaredField("component\$delegate").apply { isAccessible = true }.set(app, lazyOf(component))
        val b64: (String) -> ByteArray = { java.util.Base64.getMimeDecoder().decode(it) }
        val identity = CarPlayIdentityImport.parse(F.EC_PKCS7.toByteArray(), F.EC_KEY.toByteArray(), b64) as CarPlayIdentityImport.Result.Ok
        assertTrue(CarPlayIdentityFile.save(real, identity))
        manager = CarPlayWirelessManager(
            context = app,
            video = mock<BoxVideoSink>(),
            audio = mock<BoxAudioSink>(),
            gate = mock<BoxGate>(),
            aaSessionLive = { false },
            displaySize = { if (failSize) throw IllegalStateException("no display size yet") else 800 to 480 },
            densityDpi = { 160 },
            onRaiseScreen = {},
            link = {
                linkReads.incrementAndGet()
                if (failLink) throw IllegalStateException("the link setting could not be read")
                CarPlayWirelessManager.LinkConfig(CarPlayWirelessLink.WIFI_DIRECT, "", "")
            },
            androidAutoHostsGroup = { aaHostsGroup },
            networkInterfaces = { interfaces },
        )
    }

    @After fun tearDown() {
        manager.close()
        pool.shutdownNow()
    }

    private fun startInBackground(): Future<Result<Boolean>> = pool.submit<Result<Boolean>> { runCatching { manager.start() } }

    private fun group() = mock<WifiP2pGroup> {
        on { isGroupOwner } doReturn true
        on { networkName } doReturn "DIRECT-test"
        on { passphrase } doReturn "test-only"
    }

    /** The group's interface, as Android shows it once the group is up. */
    private fun groupInterface(): NetworkInterface = mock {
        on { name } doReturn "p2p0"
        on { isUp } doReturn true
        on { isLoopback } doReturn false
        on { isVirtual } doReturn false
        on { inetAddresses } doAnswer { Collections.enumeration(listOf(InetAddress.getByAddress(byteArrayOf(192.toByte(), 168.toByte(), 49, 1)))) }
    }

    private fun <T> LinkedBlockingQueue<T>.next(what: String): T = assertNotNullAnd(poll(10, TimeUnit.SECONDS), what)
    private fun <T> assertNotNullAnd(value: T?, what: String): T { assertNotNull(what, value); return value!! }

    private fun idleMain(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))

    // R5-1: a failure before the start is published.

    @Test(timeout = 30_000)
    fun `R5-1 a start whose link setting throws fails, is not left running, and the next start is admitted`() {
        failLink = true
        assertFalse(manager.start())
        assertFalse(manager.isListening)
        assertFalse(manager.start())
        assertEquals("the second start went through its steps again", 2, linkReads.get())
        assertTrue("nothing was asked of Wi-Fi Direct", p2p.channels.isEmpty())
    }

    @Test(timeout = 60_000)
    fun `R5-1 a start that throws after its group came up removes that group, closes its channel, and the next start is admitted`() {
        interfaces = listOf(groupInterface())
        failSize = true
        repeat(2) { round ->
            val started = startInBackground()
            val create = p2p.creates.next("round $round asks for a group")
            p2p.group = group()
            create.onSuccess()
            assertFalse("round $round", started.get(20, TimeUnit.SECONDS).getOrThrow())
            assertFalse(manager.isListening)
            // The group this start made is removed; the framework answers, and the channel is closed.
            p2p.removes.next("round $round removes its group").onSuccess()
            p2p.group = null
            verify(p2p.channels[round], times(1)).close()
        }
        assertEquals("one channel per start", 2, p2p.channels.size)
    }

    // R5-7: creation, removal, late answers, retirement, Android Auto.

    @Test(timeout = 60_000)
    fun `R5-7 a group created for this start and never offered is removed by the start itself, once, and its channel closed after the answer`() {
        val started = startInBackground()
        val create = p2p.creates.next("a group is asked for")
        p2p.group = group()
        create.onSuccess()
        // No interface to offer: the start gives up after its bounded wait and removes what it made.
        val remove = p2p.removes.next("the group is removed")
        verify(p2p.channels.single(), never()).close()
        remove.onSuccess()
        assertFalse(started.get(20, TimeUnit.SECONDS).getOrThrow())
        verify(p2p.channels.single(), times(1)).close()
        assertTrue(p2p.removes.isEmpty())
        verify(p2p.manager, times(1)).createGroup(any(), any<WifiP2pConfig>(), any())
    }

    @Test(timeout = 60_000)
    fun `R5-7 a creation answered after the stop is removed by its late answer, before the channel closes, once`() {
        val started = startInBackground()
        val create = p2p.creates.next("a group is asked for")
        manager.stopAll()
        assertTrue("nothing was made yet, so the stop removes nothing", p2p.removes.isEmpty())
        val channel = p2p.channels.single()
        create.onSuccess()
        val remove = p2p.removes.next("the late group is removed")
        verify(channel, never()).close()
        remove.onSuccess()
        verify(channel, times(1)).close()
        assertFalse(started.get(20, TimeUnit.SECONDS).getOrThrow())
        // The bound that would close a channel nobody answers finds it closed already.
        idleMain(P2pChannels.BOUND_MS + 1)
        verify(channel, times(1)).close()
    }

    @Test(timeout = 60_000)
    fun `R5-7 a channel whose creation is never answered is closed at the bound, once, and an answer after that asks nothing`() {
        val started = startInBackground()
        val create = p2p.creates.next("a group is asked for")
        manager.stopAll()
        val channel = p2p.channels.single()
        idleMain(P2pChannels.BOUND_MS - 1)
        verify(channel, never()).close()
        idleMain(2)
        verify(channel, times(1)).close()
        create.onSuccess()
        assertFalse(started.get(20, TimeUnit.SECONDS).getOrThrow())
        assertTrue("nothing is asked on a closed channel", p2p.removes.isEmpty())
        verify(channel, times(1)).close()
    }

    @Test(timeout = 60_000)
    fun `R5-7 a stop removes the group CarPlay made unless Android Auto took it over, decided in one step with Android Auto's claim`() {
        // Android Auto claims the group while CarPlay's stop is about to decide: the stop waits for the claim, then leaves
        // the group to Android Auto.
        val started = startInBackground()
        val create = p2p.creates.next("a group is asked for")
        p2p.group = group()
        create.onSuccess()
        val claiming = CountDownLatch(1)
        val letGo = CountDownLatch(1)
        val androidAuto = pool.submit {
            P2pGroupClaims.locked {
                claiming.countDown()
                letGo.await(10, TimeUnit.SECONDS)
                aaHostsGroup = true
            }
        }
        assertTrue(claiming.await(5, TimeUnit.SECONDS))
        val stopping = pool.submit { manager.stopAll() }
        Thread.sleep(300)
        assertFalse("the stop waits for Android Auto's claim", stopping.isDone)
        letGo.countDown()
        androidAuto.get(5, TimeUnit.SECONDS)
        stopping.get(5, TimeUnit.SECONDS)
        assertFalse(started.get(20, TimeUnit.SECONDS).getOrThrow())
        assertTrue("Android Auto's group is not removed", p2p.removes.isEmpty())
        verify(p2p.channels.single(), times(1)).close()
        // The next start, with Android Auto gone: its own group is removed by its stop.
        aaHostsGroup = false
        p2p.group = null
        val again = startInBackground()
        val create2 = p2p.creates.next("the next start asks for a group")
        p2p.group = group()
        create2.onSuccess()
        Thread.sleep(600)
        manager.stopAll()
        p2p.removes.next("CarPlay's own group is removed").onSuccess()
        assertFalse(again.get(20, TimeUnit.SECONDS).getOrThrow())
        verify(p2p.channels[1], times(1)).close()
    }
}
