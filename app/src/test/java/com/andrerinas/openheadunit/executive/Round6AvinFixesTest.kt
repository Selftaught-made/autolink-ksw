// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.executive

import android.Manifest
import android.app.Application
import android.content.Context
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.fragment.app.FragmentActivity
import androidx.navigation.fragment.NavHostFragment
import com.andrerinas.openheadunit.R
import com.andrerinas.openheadunit.aap.protocol.proto.Wireless
import com.andrerinas.openheadunit.connection.carplaybox.VideoDecoderBoxSink
import com.andrerinas.openheadunit.connection.wifi.direct.GroupIdentityStability
import com.andrerinas.openheadunit.connection.wifi.modes.nativeaa.NativeNetworkCredentials
import com.andrerinas.openheadunit.connection.wifi.modes.nativeaa.NativeStrategy
import com.andrerinas.openheadunit.connection.wifi.modes.nativeaa.WppFraming
import com.andrerinas.openheadunit.connection.wifi.modes.nativeaa.WppMessageType
import com.andrerinas.openheadunit.connection.wifi.modes.nativeaa.WppPeerIdentity
import com.andrerinas.openheadunit.connection.wifi.modes.nativeaa.WppSessionChannel
import com.andrerinas.openheadunit.connection.wifi.modes.nativeaa.WppTcpServer
import com.andrerinas.openheadunit.decoder.video.VideoDecoder
import com.andrerinas.openheadunit.main.HomeFragment
import com.andrerinas.openheadunit.utils.AppPermissions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLSession
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [29])
class Round6AvinFixesTest {

    class NavHostTestActivity : FragmentActivity() {
        override fun onCreate(savedInstanceState: Bundle?) {
            setTheme(R.style.AppTheme)
            super.onCreate(savedInstanceState)
            setContentView(R.layout.activity_main)
        }
    }

    @Test
    fun `WppTcpServer dropPendingExchangeForHost aborts SETTLING exchange immediately and skips live projection`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val projectionUp = AtomicBoolean(false)
        val creds = NativeNetworkCredentials(
            ssid = "DIRECT-XX-test",
            psk = "Pass1234",
            ip = "192.168.49.1",
            bssid = "02:EE:00:00:00:20",
            identity = GroupIdentityStability.STABLE,
        )
        val phoneToServer = PipedOutputStream()
        val serverInput = PipedInputStream(phoneToServer)
        val serverOutput = ByteArrayOutputStream()
        val exchangeEnded = CountDownLatch(1)
        val peerAccepted = CountDownLatch(1)

        val peerAddr = InetAddress.getByName("192.168.49.93")
        val rawSocket = mock(Socket::class.java)
        `when`(rawSocket.inetAddress).thenReturn(peerAddr)

        val tlsSession = mock(SSLSession::class.java)
        `when`(tlsSession.protocol).thenReturn("TLSv1.2")
        `when`(tlsSession.cipherSuite).thenReturn("TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256")

        val tlsSocket = mock(SSLSocket::class.java)
        `when`(tlsSocket.inetAddress).thenReturn(peerAddr)
        `when`(tlsSocket.session).thenReturn(tlsSession)
        `when`(tlsSocket.inputStream).thenReturn(serverInput)
        `when`(tlsSocket.outputStream).thenReturn(serverOutput)
        org.mockito.Mockito.doAnswer {
            runCatching { phoneToServer.close() }
            runCatching { serverInput.close() }
            null
        }.`when`(tlsSocket).close()

        val tlsFactory = mock(SSLSocketFactory::class.java)
        `when`(tlsFactory.createSocket(rawSocket, "192.168.49.93", 0, true)).thenReturn(tlsSocket)

        val acceptedOnce = AtomicBoolean(false)
        val closeListener = CountDownLatch(1)
        val serverSocket = mock(ServerSocket::class.java)
        `when`(serverSocket.localPort).thenReturn(WppTcpServer.PORT)
        `when`(serverSocket.accept()).thenAnswer {
            if (acceptedOnce.compareAndSet(false, true)) {
                rawSocket
            } else {
                closeListener.await(5, TimeUnit.SECONDS)
                throw java.net.SocketException("closed")
            }
        }

        val callbacks = object : WppTcpServer.Callbacks {
            override fun credentials() = creds
            override fun strategy() = NativeStrategy.WIFI_DIRECT
            override fun carInfo(): Wireless.WppCarInfo = Wireless.WppCarInfo.getDefaultInstance()
            override fun canRunRfcomm() = true
            override fun projectionSessionUp() = projectionUp.get()
            override fun projectionEndpoint(network: NativeNetworkCredentials) = network.ip to 5288
            override fun noteDialRefused() {}
            override fun retiringNetworkName(): String? = null
            override fun noteEndpointRetired() {}
            override fun noteEndpointAdvertised(credentials: NativeNetworkCredentials) {}
            override fun onPeerVersionResponse(peerHost: String?, exchangeId: Long, identity: WppPeerIdentity) {
                peerAccepted.countDown()
            }
            override fun onPeerExchangeEnded(peerHost: String?, exchangeId: Long, succeeded: Boolean) {
                exchangeEnded.countDown()
            }
        }

        val clock = AtomicLong(1_000L)
        val server = WppTcpServer(
            context = RuntimeEnvironment.getApplication(),
            scope = scope,
            callbacks = callbacks,
            createServerSocket = { serverSocket },
            createTlsFactory = { tlsFactory },
            elapsedRealtime = { clock.get() },
            resolveChannel = { WppSessionChannel.Measured(5240) },
        )

        try {
            server.start()
            val vResp = Wireless.WifiVersionResponse.newBuilder()
                .setMajor(4)
                .setMinor(2)
                .setStatus(0)
                .setDeviceInfo(
                    Wireless.WppWifiDeviceInfo.newBuilder()
                        .setDeviceId("5b5a18e5-040f-407b-9746-90febe506f62")
                        .setBluetoothAddress("02:AA:00:00:00:01")
                )
                .build()
            phoneToServer.write(WppFraming.encodeFrame(vResp.toByteArray(), WppMessageType.VERSION_RESPONSE))
            phoneToServer.flush()
            assertTrue("WppTcpServer must receive VERSION_RESPONSE", peerAccepted.await(3, TimeUnit.SECONDS))

            // While projectionSessionUp() == true, dropPendingExchangeForHost must NOT drop it.
            projectionUp.set(true)
            assertEquals(0, server.dropPendingExchangeForHost("192.168.49.93", "should ignore while live"))
            assertEquals(0, server.dropAllPendingExchanges("should ignore while live"))
            projectionUp.set(false)

            // Unmatched host drops 0.
            assertEquals(0, server.dropPendingExchangeForHost("192.168.49.99", "wrong host"))

            // Matching host drops 1 and exits exchange promptly without waiting 45s.
            assertEquals(1, server.dropPendingExchangeForHost("192.168.49.93", "Executive admission rejected"))
            assertTrue("Exchange must end immediately on dropPendingExchangeForHost", exchangeEnded.await(2, TimeUnit.SECONDS))
        } finally {
            closeListener.countDown()
            server.stop()
            runCatching { phoneToServer.close() }
            runCatching { serverInput.close() }
            scope.cancel()
        }
    }

    @Test
    fun `VideoDecoderBoxSink lease selectFormat forwards while active and ignores after stop`() {
        val decoder = mock(VideoDecoder::class.java)
        val sink = VideoDecoderBoxSink(decoder)
        val lease = sink.lease()

        lease.selectFormat(1920, 720, 30)
        verify(decoder, times(1)).selectFormat(1920, 720, 30)

        sink.stop("session ended")
        lease.selectFormat(1920, 720, 60)
        verify(decoder, never()).selectFormat(1920, 720, 60)
    }

    @Test
    fun `AppPermissions missingNormalPermissions excludes optional storage when includeOptional=false`() {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions(
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
        )
        shadowOf(app).denyPermissions(
            Manifest.permission.READ_EXTERNAL_STORAGE,
            Manifest.permission.WRITE_EXTERNAL_STORAGE,
        )

        val allMissing = AppPermissions.missingNormalPermissions(app)
        assertTrue(
            "default includeOptional=true must still report missing optional storage",
            Manifest.permission.READ_EXTERNAL_STORAGE in allMissing,
        )

        val requiredMissing = AppPermissions.missingNormalPermissions(app, includeOptional = false)
        assertFalse(
            "includeOptional=false must skip optional READ_EXTERNAL_STORAGE on startup",
            Manifest.permission.READ_EXTERNAL_STORAGE in requiredMissing,
        )
        assertFalse(
            "includeOptional=false must skip optional WRITE_EXTERNAL_STORAGE on startup",
            Manifest.permission.WRITE_EXTERNAL_STORAGE in requiredMissing,
        )
        assertTrue(requiredMissing.isEmpty())
    }

    @Test
    fun `activity_main layout defers nav_graph so HomeFragment is never instantiated before startDestination is set`() {
        val controller = Robolectric.buildActivity(NavHostTestActivity::class.java).create()
        val activity = controller.get()
        try {
            val navHost = activity.supportFragmentManager.findFragmentById(R.id.main_content) as NavHostFragment
            assertEquals(
                "activity_main.xml must not auto-inflate HomeFragment before MainActivity sets startDestination",
                null,
                navHost.navController.currentDestination,
            )
            assertFalse(
                "No HomeFragment should exist before programmatic setGraph()",
                navHost.childFragmentManager.fragments.any { it is HomeFragment },
            )

            // Verify programmatic setGraph preserves back-stack across save/restore.
            val navController = navHost.navController
            val navGraphNav = navController.navigatorProvider.getNavigator(androidx.navigation.NavGraphNavigator::class.java)
            val fragNav = navController.navigatorProvider.getNavigator(androidx.navigation.fragment.FragmentNavigator::class.java)
            fun makeGraph() = androidx.navigation.NavGraph(navGraphNav).apply {
                id = R.id.nav_graph
                addDestination(fragNav.createDestination().apply {
                    id = R.id.executiveLauncherFragment
                    className = androidx.fragment.app.Fragment::class.java.name
                })
                addDestination(fragNav.createDestination().apply {
                    id = R.id.settingsFragment
                    className = androidx.fragment.app.Fragment::class.java.name
                })
                setStartDestination(R.id.executiveLauncherFragment)
            }
            val homeAttached = AtomicInteger(0)
            navHost.childFragmentManager.registerFragmentLifecycleCallbacks(
                object : androidx.fragment.app.FragmentManager.FragmentLifecycleCallbacks() {
                    override fun onFragmentAttached(
                        fm: androidx.fragment.app.FragmentManager,
                        f: androidx.fragment.app.Fragment,
                        context: Context,
                    ) {
                        if (f is HomeFragment) homeAttached.incrementAndGet()
                    }
                },
                true,
            )
            navController.graph = makeGraph()
            controller.start().resume()
            shadowOf(activity.mainLooper).idle()
            assertEquals(R.id.executiveLauncherFragment, navController.currentDestination?.id)
            assertEquals(0, homeAttached.get())

            // Navigate to Settings and verify saveState + restoreState + setGraph restores Settings.
            navController.navigate(R.id.settingsFragment)
            shadowOf(activity.mainLooper).idle()
            assertEquals(R.id.settingsFragment, navController.currentDestination?.id)
            val saved = navController.saveState()
            navController.restoreState(saved)
            navController.graph = makeGraph()
            assertEquals(
                "Restored NavController must land back on settingsFragment after programmatic setGraph()",
                R.id.settingsFragment,
                navController.currentDestination?.id,
            )
        } finally {
            if (!activity.isDestroyed) controller.pause().stop().destroy()
        }
    }

    @Test
    fun `Executive profile tile uses compact vertical rhythm that fits 1920x720 at 240dpi without clipping`() {
        val app = RuntimeEnvironment.getApplication()
        app.setTheme(R.style.AppTheme)
        val tile = LayoutInflater.from(app).inflate(R.layout.item_executive_profile_tile, null) as FrameLayout
        val density = app.resources.displayMetrics.density
        assertEquals((14 * density).toInt(), tile.paddingTop)
        assertEquals((14 * density).toInt(), tile.paddingBottom)
        val contentCol = tile.getChildAt(0) as LinearLayout
        assertEquals((4 * density).toInt(), contentCol.paddingTop)
        assertEquals((4 * density).toInt(), contentCol.paddingBottom)
        val avatarRing = contentCol.getChildAt(0)
        assertEquals((78 * density).toInt(), avatarRing.layoutParams.height)
    }
}
