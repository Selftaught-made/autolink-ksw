// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.connection.wifi.modes.nativeaa

import android.app.Application
import com.andrerinas.openheadunit.App
import com.andrerinas.openheadunit.AppComponent
import com.andrerinas.openheadunit.aap.AapService
import com.andrerinas.openheadunit.aap.protocol.proto.Wireless
import com.andrerinas.openheadunit.connection.CommManager
import com.andrerinas.openheadunit.connection.wifi.direct.GroupIdentityStability
import com.andrerinas.openheadunit.connection.wifi.modes.WifiLauncherNative
import com.andrerinas.openheadunit.connection.wifi.server.WirelessServer
import com.andrerinas.openheadunit.connection.wifi.server.WirelessServerHistory
import com.andrerinas.openheadunit.utils.AppLog
import com.andrerinas.openheadunit.utils.Settings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.AdditionalAnswers
import org.mockito.Mockito.`when`
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.mock as javaMock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn

/**
 * Deterministic regression tests for WPP TCP (5299) and WirelessServer (5288) audit findings:
 * - Finding 02 (P1): Mutual exclusion between WPP promotion to LIVE and pending cancellation;
 *   peer-scoped live exchange completion.
 * - Finding 03 (P1): Duplicate 5288 socket from same host never aborts winning RESERVED WPP exchange.
 * - Finding 04 (P1): Continuous non-ping traffic (Type 9, Type 1, unknown, duplicate CONNECT_STATUS
 *   past 90s cap) cannot starve stage deadlines at AWAIT_VERSION / AWAIT_INFO_REQUEST / SETTLING.
 * - Finding 08 (P1): WirelessServer closes unadopted accepted raw socket on scope cancellation,
 *   closes failed bind candidates, and closes unpublished ServerSocket on stopServer().
 * - Finding 15 (P2): Pre-TLS stalled socket is tracked and unblocked via raw.close() first;
 *   targeted dropAll preserves selected verified peer and pending enrollment;
 *   attempt-N RFCOMM cancellation does not cancel same-phone attempt N+1.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [29])
class AuditRemediationWppAndServerTest {

    private val previousLogger = AppLog.LOGGER
    private val creds = NativeNetworkCredentials(
        ssid = "DIRECT-TEST",
        psk = "12345678",
        ip = "192.168.49.1",
        bssid = "02:AA:BB:CC:DD:EE",
        identity = GroupIdentityStability.STABLE,
    )

    @Before
    fun setUp() {
        AppLog.LOGGER = object : AppLog.Logger {
            override fun println(priority: Int, tag: String, msg: String) = Unit
        }
    }

    @After
    fun tearDown() {
        AppLog.LOGGER = previousLogger
    }

    private fun baseCallbacks(
        sessionUp: AtomicBoolean = AtomicBoolean(false),
        onPeerVersion: (String?, Long, WppPeerIdentity) -> Unit = { _, _, _ -> },
        onExchangeEnded: (String?, Long, Boolean) -> Unit = { _, _, _ -> },
    ): WppTcpServer.Callbacks = object : WppTcpServer.Callbacks {
        override fun credentials() = creds
        override fun strategy() = NativeStrategy.WIFI_DIRECT
        override fun carInfo(): Wireless.WppCarInfo = WppMessages.carInfo("OHU", "HU", "2026", "1", "OHU", "HU")
        override fun canRunRfcomm() = true
        override fun projectionSessionUp() = sessionUp.get()
        override fun projectionEndpoint(network: NativeNetworkCredentials) = network.ip to 5288
        override fun noteDialRefused() = Unit
        override fun retiringNetworkName(): String? = null
        override fun noteEndpointRetired() = Unit
        override fun noteEndpointAdvertised(credentials: NativeNetworkCredentials) = Unit
        override fun onPeerVersionResponse(peerHost: String?, exchangeId: Long, identity: WppPeerIdentity) =
            onPeerVersion(peerHost, exchangeId, identity)
        override fun onPeerExchangeEnded(peerHost: String?, exchangeId: Long, succeeded: Boolean) =
            onExchangeEnded(peerHost, exchangeId, succeeded)
    }

    private fun versionResponseFrame(mac: String = "02:11:22:33:44:55", deviceId: String = "dev-1"): ByteArray =
        WppFraming.encodeFrame(
            Wireless.WifiVersionResponse.newBuilder()
                .setMajor(4).setMinor(2).setStatus(0)
                .setDeviceInfo(
                    Wireless.WppWifiDeviceInfo.newBuilder()
                        .setBluetoothAddress(mac)
                        .setDeviceId(deviceId),
                ).build().toByteArray(),
            WppMessageType.VERSION_RESPONSE,
        )

    private fun connectStatusFrame(status: Int = 0): ByteArray =
        WppFraming.encodeFrame(
            Wireless.WifiConnectStatus.newBuilder().setStatus(status).build().toByteArray(),
            WppMessageType.CONNECT_STATUS,
        )

    private suspend fun invokeHandleConnection(server: WppTcpServer, raw: Socket, factory: SSLSocketFactory) {
        suspendCoroutineUninterceptedOrReturn<Unit> { continuation ->
            WppTcpServer::class.java.getDeclaredMethod(
                "handleConnection",
                Socket::class.java,
                SSLSocketFactory::class.java,
                Long::class.javaPrimitiveType,
                Continuation::class.java,
            ).apply { isAccessible = true }
                .invoke(server, raw, factory, 0L, continuation)
        }
    }

    private fun markServerRunning(server: WppTcpServer) {
        val listener = javaMock(ServerSocket::class.java)
        `when`(listener.localPort).thenReturn(5299)
        WppTcpServer::class.java.getDeclaredField("serverSocket").apply { isAccessible = true }.set(server, listener)
        WppTcpServer::class.java.getDeclaredField("running").apply { isAccessible = true }.setBoolean(server, true)
    }

    // -------------------------------------------------------------------------
    // Finding 02 + 03: Promotion vs cancellation mutual exclusion & RESERVED exemption
    // -------------------------------------------------------------------------

    @Test
    fun `F02 F03 promoted LIVE and RESERVED WPP exchanges are immune to host or broad pending drops and answer pings`() = runBlocking {
        val owner = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val sessionUp = AtomicBoolean(false)
        val capturedExId = AtomicLong(0L)
        val versionSeen = CountDownLatch(1)
        val endedResults = CopyOnWriteArrayList<Triple<String?, Long, Boolean>>()

        val server = WppTcpServer(
            RuntimeEnvironment.getApplication(),
            owner,
            baseCallbacks(
                sessionUp = sessionUp,
                onPeerVersion = { _, id, _ -> capturedExId.set(id); versionSeen.countDown() },
                onExchangeEnded = { host, id, ok -> endedResults += Triple(host, id, ok) },
            ),
            resolveChannel = { WppSessionChannel.Measured(5240) },
        )
        markServerRunning(server)

        val input = PipedInputStream()
        val phone = PipedOutputStream(input)
        val output = ByteArrayOutputStream()
        val raw = javaMock(Socket::class.java)
        val tls = javaMock(SSLSocket::class.java)
        val factory = javaMock(SSLSocketFactory::class.java)
        val peerAddr = InetAddress.getByName("192.168.49.93")
        `when`(raw.inetAddress).thenReturn(peerAddr)
        `when`(raw.port).thenReturn(5299)
        `when`(factory.createSocket(raw, "192.168.49.93", 5299, true)).thenReturn(tls)
        `when`(tls.inputStream).thenReturn(input)
        `when`(tls.outputStream).thenReturn(output)
        doAnswer { input.close(); null }.`when`(raw).close()
        doAnswer { input.close(); null }.`when`(tls).close()

        val job = async(Dispatchers.IO) { invokeHandleConnection(server, raw, factory) }
        try {
            // Drive phone into SETTLING.
            phone.write(versionResponseFrame())
            phone.write(WppFraming.encodeFrame(ByteArray(0), WppMessageType.INFO_REQUEST))
            phone.flush()
            assertTrue("Type 5 must be observed", versionSeen.await(3, TimeUnit.SECONDS))
            val exId = capturedExId.get()
            assertTrue(exId > 0L)

            // Finding 03: Attach 5288 reservation -> duplicate 5288 drop for same host MUST NOT abort winning exchange!
            assertTrue(server.attachReservationToExchange(exId, reservationId = 77L))
            assertEquals("RESERVED exchange must survive duplicate-socket host drop", 0, server.dropPendingExchangeForHost("192.168.49.93", "duplicate 5288"))
            assertEquals("RESERVED exchange must survive broad dropAll", 0, server.dropAllPendingExchanges("manual tap"))

            // Finding 02: Promote to LIVE -> subsequent drops MUST return 0 and socket stays open answering pings!
            sessionUp.set(true)
            assertTrue(server.promoteExchangeToLive(exId))
            assertEquals(0, server.dropPendingExchangeById(exId, "late abort"))
            assertEquals(0, server.dropPendingExchangeForHost("192.168.49.93", "late host abort"))
            assertEquals(0, server.dropAllPendingExchanges("late global abort"))

            // Wait for holdOpen to begin and answer a ping cleanly.
            val beforeLen = output.size()
            val pingPayload = byteArrayOf(42, 7)
            phone.write(WppFraming.encodeFrame(pingPayload, WppMessageType.PING_REQUEST))
            phone.flush()
            withTimeout(3_000L) {
                while (output.size() <= beforeLen) delay(15)
            }
            verify(raw, never()).close()
            verify(tls, never()).close()
            assertFalse("winning control channel must remain alive in holdOpen", job.isCompleted)

            // End session -> clean exit.
            sessionUp.set(false)
            server.clearLiveExchange(exId)
            withTimeout(3_000L) { job.await() }
            assertEquals("exact winning exchange must report succeeded=true once", listOf(Triple("192.168.49.93", exId, true)), endedResults)
        } finally {
            sessionUp.set(false)
            server.stop()
            runCatching { phone.close() }
            runCatching { input.close() }
            job.cancelAndJoin()
            owner.cancel()
        }
    }

    // -------------------------------------------------------------------------
    // Finding 04 (P1): Non-ping continuous traffic cannot starve stage timeouts
    // -------------------------------------------------------------------------

    @Test
    fun `F04 continuous non-ping frames and repeated CONNECT_STATUS past 90s cap still expire SETTLING on virtual clock`() = runBlocking {
        val owner = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val fakeClock = AtomicLong(1_000L)
        val endedCount = AtomicInteger(0)
        val endedSuccess = AtomicBoolean(true)
        val endedLatch = CountDownLatch(1)

        val server = WppTcpServer(
            RuntimeEnvironment.getApplication(),
            owner,
            baseCallbacks(
                onExchangeEnded = { _, _, ok ->
                    endedCount.incrementAndGet()
                    endedSuccess.set(ok)
                    endedLatch.countDown()
                },
            ),
            elapsedRealtime = { fakeClock.get() },
            resolveChannel = { WppSessionChannel.Measured(5240) },
        )
        markServerRunning(server)

        val input = PipedInputStream()
        val phone = PipedOutputStream(input)
        val output = ByteArrayOutputStream()
        val raw = javaMock(Socket::class.java)
        val tls = javaMock(SSLSocket::class.java)
        val factory = javaMock(SSLSocketFactory::class.java)
        `when`(raw.inetAddress).thenReturn(InetAddress.getByName("192.168.49.88"))
        `when`(raw.port).thenReturn(5299)
        `when`(factory.createSocket(raw, "192.168.49.88", 5299, true)).thenReturn(tls)
        `when`(tls.inputStream).thenReturn(input)
        `when`(tls.outputStream).thenReturn(output)
        doAnswer { input.close(); null }.`when`(raw).close()
        doAnswer { input.close(); null }.`when`(tls).close()

        val job = async(Dispatchers.IO) { invokeHandleConnection(server, raw, factory) }
        try {
            // Enter SETTLING via Type 5 + Type 2.
            phone.write(versionResponseFrame())
            phone.write(WppFraming.encodeFrame(ByteArray(0), WppMessageType.INFO_REQUEST))
            phone.flush()
            delay(80L)

            // Continuously spam Type 9 (PING_RESPONSE), Type 1 (START_REQUEST), unknown Type 99,
            // and repeated Type 6 (CONNECT_STATUS=0) while advancing virtual clock past 90s MAX_SETTLE_MS!
            val noiseTypes = listOf(
                WppFraming.encodeFrame(ByteArray(0), WppMessageType.PING_RESPONSE),
                WppFraming.encodeFrame(ByteArray(0), WppMessageType.START_REQUEST),
                WppFraming.encodeFrame(byteArrayOf(1, 2), 99),
                connectStatusFrame(0),
            )
            var step = 0
            while (!job.isCompleted && step < 600) {
                fakeClock.addAndGet(200L) // < 250ms per frame -> used to starve timeout forever!
                runCatching {
                    phone.write(noiseTypes[step % noiseTypes.size])
                    phone.flush()
                }
                delay(5L)
                step++
            }
            assertTrue("SETTLING must expire even under continuous <250ms non-ping traffic", endedLatch.await(3, TimeUnit.SECONDS))
            assertEquals("onPeerExchangeEnded must fire exactly once", 1, endedCount.get())
            assertFalse("timed-out exchange must report succeeded=false", endedSuccess.get())
        } finally {
            server.stop()
            runCatching { phone.close() }
            runCatching { input.close() }
            job.cancelAndJoin()
            owner.cancel()
        }
    }

    // -------------------------------------------------------------------------
    // Finding 15 (P2): Pre-TLS stalled socket unblocked via raw.close() first & targeted keep
    // -------------------------------------------------------------------------

    @Test
    fun `F15 dropAllPendingExchanges aborts pre-TLS stalled socket closing raw before blocked TLS`() = runBlocking {
        val owner = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val rawClosed = CountDownLatch(1)
        val handshakeEntered = CountDownLatch(1)
        val serverReady = CountDownLatch(1)
        val acceptDelivered = AtomicBoolean(false)
        val acceptWait = CountDownLatch(1)

        val raw = javaMock(Socket::class.java)
        val tls = javaMock(SSLSocket::class.java)
        val factory = javaMock(SSLSocketFactory::class.java)
        val listener = javaMock(ServerSocket::class.java)

        `when`(listener.localPort).thenReturn(5299)
        `when`(listener.accept()).thenAnswer {
            serverReady.countDown()
            if (acceptDelivered.compareAndSet(false, true)) raw
            else {
                acceptWait.await(5, TimeUnit.SECONDS)
                throw IOException("closed")
            }
        }
        doAnswer { acceptWait.countDown(); null }.`when`(listener).close()
        `when`(raw.inetAddress).thenReturn(InetAddress.getByName("192.168.49.77"))
        `when`(raw.port).thenReturn(5299)
        `when`(factory.createSocket(raw, "192.168.49.77", 5299, true)).thenReturn(tls)
        doAnswer { rawClosed.countDown(); null }.`when`(raw).close()
        doAnswer {
            handshakeEntered.countDown()
            if (!rawClosed.await(3, TimeUnit.SECONDS)) throw AssertionError("raw.close() never unblocked stalled TLS")
            throw IOException("socket closed")
        }.`when`(tls).startHandshake()

        val server = WppTcpServer(
            RuntimeEnvironment.getApplication(),
            owner,
            baseCallbacks(),
            createServerSocket = { listener },
            createTlsFactory = { factory },
        )
        try {
            server.start()
            assertTrue(serverReady.await(3, TimeUnit.SECONDS))
            assertTrue("pre-TLS handshake must start", handshakeEntered.await(3, TimeUnit.SECONDS))

            val dropped = server.dropAllPendingExchanges("manual driver tap")
            assertEquals("stalled pre-TLS socket must be dropped immediately", 1, dropped)
            assertTrue("raw socket must be closed first to unblock startHandshake", rawClosed.await(2, TimeUnit.SECONDS))
        } finally {
            acceptWait.countDown()
            server.stop()
            owner.cancel()
        }
    }

    @Test
    fun `F15 cancelExecutiveAttempt for stale attempt N never clears newer same-phone attempt N+1`() = runBlocking {
        val realApp = RuntimeEnvironment.getApplication()
        val app = javaMock(App::class.java, AdditionalAnswers.delegatesTo<Any>(realApp))
        doReturn(app).whenever(app).applicationContext
        val settings = Settings(realApp)
        val commManager = mock<CommManager> {
            on { isConnected } doReturn false
            on { connectionState } doReturn MutableStateFlow<CommManager.ConnectionState>(
                CommManager.ConnectionState.Disconnected(),
            )
        }
        val component = mock<AppComponent> {
            on { this.settings } doReturn settings
            on { this.commManager } doReturn commManager
        }
        App::class.java.getDeclaredField("component\$delegate").apply {
            isAccessible = true
            set(app, lazyOf(component))
        }
        val service = javaMock(AapService::class.java, AdditionalAnswers.delegatesTo<Any>(realApp))
        doReturn(app).whenever(service).applicationContext
        val launcher = mock<WifiLauncherNative> {
            on { strategy } doReturn NativeStrategy.WIFI_DIRECT
            on { isWirelessServerListening() } doReturn true
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val manager = NativeAaHandshakeManager(service, launcher, scope).apply {
            setRunningForTest(true)
        }
        try {
            val mac = "02:11:22:33:44:55"
            // Attempt 2 is now active for MAC.
            manager.selectTargetPhoneForExecutive(mac, explicit = true, attemptId = 2L)
            val targetField = NativeAaHandshakeManager::class.java.getDeclaredField("pendingSelectionTargetMac").apply { isAccessible = true }
            val attemptField = NativeAaHandshakeManager::class.java.getDeclaredField("pendingExecutiveAttemptId").apply { isAccessible = true }
            assertEquals(mac, targetField.get(manager))
            assertEquals(2L, attemptField.get(manager))

            // Stale cancellation for attempt 1 with the SAME MAC arrives late -> MUST NOT clear attempt 2!
            manager.cancelExecutiveAttempt(expectedTargetMac = mac, expectedAttemptId = 1L)
            assertEquals("newer attempt 2 target must survive stale attempt 1 cancel", mac, targetField.get(manager))
            assertEquals("newer attempt 2 id must survive stale attempt 1 cancel", 2L, attemptField.get(manager))

            // Matching cancellation for attempt 2 DOES clear it.
            manager.cancelExecutiveAttempt(expectedTargetMac = mac, expectedAttemptId = 2L)
            assertEquals(null, targetField.get(manager))
            assertEquals(null, attemptField.get(manager))
        } finally {
            manager.stop()
            scope.cancel()
        }
    }

    // -------------------------------------------------------------------------
    // Finding 08 (P1): WirelessServer closes failed bind, unpublished server, and cancelled accept
    // -------------------------------------------------------------------------

    @Test
    fun `F08 WirelessServer closes unpublished ServerSocket on stop during bind and closes accepted socket on cancelled scope`() = runBlocking {
        val realApp = RuntimeEnvironment.getApplication()
        val app = javaMock(App::class.java, AdditionalAnswers.delegatesTo<Any>(realApp))
        doReturn(app).whenever(app).applicationContext
        val commManager = mock<CommManager> { on { isConnected } doReturn false }
        val component = mock<AppComponent> {
            on { this.commManager } doReturn commManager
            on { this.settings } doReturn Settings(realApp)
        }
        App::class.java.getDeclaredField("component\$delegate").apply {
            isAccessible = true
            set(app, lazyOf(component))
        }

        // Part A: stopServer() while bind() is blocked closes unpublished listener.
        val scopeA = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val serviceA = javaMock(AapService::class.java, AdditionalAnswers.delegatesTo<Any>(realApp))
        doReturn(app).whenever(serviceA).applicationContext
        doReturn(scopeA).whenever(serviceA).serviceScope
        doReturn(true).whenever(serviceA).isNativeWifiRouteActive()
        doReturn(false).whenever(serviceA).isDestroying

        val bindEntered = CountDownLatch(1)
        val releaseBind = CountDownLatch(1)
        val listenerClosed = CountDownLatch(1)
        val blockedListener = javaMock(ServerSocket::class.java)
        doAnswer {
            bindEntered.countDown()
            releaseBind.await(3, TimeUnit.SECONDS)
            null
        }.`when`(blockedListener).bind(any())
        doAnswer { listenerClosed.countDown(); null }.`when`(blockedListener).close()

        val serverA = WirelessServer(
            registerNsd = false,
            service = serviceA,
            history = WirelessServerHistory(),
            createServerSocket = { blockedListener },
        )
        try {
            serverA.start()
            assertTrue(bindEntered.await(3, TimeUnit.SECONDS))
            serverA.stopServer()
            releaseBind.countDown()
            assertTrue("unpublished ServerSocket must close on stop during bind", listenerClosed.await(3, TimeUnit.SECONDS))
            assertFalse(serverA.isListening)
            verify(blockedListener, never()).accept()
        } finally {
            releaseBind.countDown()
            serverA.stopServer()
            scopeA.cancel()
        }

        // Part B: bind failure closes failed candidate ServerSocket before throwing/retrying.
        val failedClosed = AtomicInteger(0)
        val failAttempts = AtomicInteger(0)
        val scopeB = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val serviceB = javaMock(AapService::class.java, AdditionalAnswers.delegatesTo<Any>(realApp))
        doReturn(app).whenever(serviceB).applicationContext
        doReturn(scopeB).whenever(serviceB).serviceScope
        doReturn(true).whenever(serviceB).isNativeWifiRouteActive()
        doReturn(false).whenever(serviceB).isDestroying

        val serverB = WirelessServer(
            registerNsd = false,
            service = serviceB,
            history = WirelessServerHistory(),
            createServerSocket = {
                javaMock(ServerSocket::class.java).also { s ->
                    doAnswer {
                        failAttempts.incrementAndGet()
                        throw IOException("EADDRINUSE")
                    }.`when`(s).bind(any())
                    doAnswer { failedClosed.incrementAndGet(); null }.`when`(s).close()
                }
            },
        )
        try {
            serverB.start()
            withTimeout(5_000L) {
                while (failAttempts.get() < 3) delay(25)
                while (serverB.isAlive) delay(25)
            }
            assertEquals("every failed bind candidate must be closed", 3, failedClosed.get())
        } finally {
            serverB.stopServer()
            scopeB.cancel()
        }

        // Part C: accepted raw socket is deterministically closed if serviceScope is cancelled before child runs.
        val runScopeC = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val cancelledChildScopeC = CoroutineScope(SupervisorJob() + Dispatchers.IO).apply { cancel() }
        val scopeCallCount = AtomicInteger(0)
        val serviceC = javaMock(AapService::class.java, AdditionalAnswers.delegatesTo<Any>(realApp))
        doReturn(app).whenever(serviceC).applicationContext
        doAnswer {
            if (scopeCallCount.getAndIncrement() == 0) runScopeC else cancelledChildScopeC
        }.whenever(serviceC).serviceScope
        doReturn(true).whenever(serviceC).isNativeWifiRouteActive()
        doReturn(false).whenever(serviceC).isDestroying

        val acceptedSocketClosed = CountDownLatch(1)
        val acceptedRaw = javaMock(Socket::class.java)
        `when`(acceptedRaw.inetAddress).thenReturn(InetAddress.getByName("192.168.49.99"))
        doAnswer { acceptedSocketClosed.countDown(); null }.`when`(acceptedRaw).close()

        val deliveredOnce = AtomicBoolean(false)
        val stopWait = CountDownLatch(1)
        val listenerC = javaMock(ServerSocket::class.java)
        `when`(listenerC.accept()).thenAnswer {
            if (deliveredOnce.compareAndSet(false, true)) acceptedRaw
            else {
                stopWait.await(5, TimeUnit.SECONDS)
                throw IOException("closed")
            }
        }
        doAnswer { stopWait.countDown(); null }.`when`(listenerC).close()

        val serverC = WirelessServer(
            registerNsd = false,
            service = serviceC,
            history = WirelessServerHistory(),
            createServerSocket = { listenerC },
        )
        try {
            serverC.start()
            assertTrue("accepted socket must close when serviceScope is cancelled before adoption", acceptedSocketClosed.await(3, TimeUnit.SECONDS))
        } finally {
            stopWait.countDown()
            serverC.stopServer()
            runScopeC.cancel()
        }
    }
}
