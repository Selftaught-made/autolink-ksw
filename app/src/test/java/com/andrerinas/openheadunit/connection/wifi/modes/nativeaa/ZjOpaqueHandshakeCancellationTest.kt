// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.connection.wifi.modes.nativeaa

import android.app.Application
import android.net.LocalSocket
import com.andrerinas.openheadunit.App
import com.andrerinas.openheadunit.AppComponent
import com.andrerinas.openheadunit.aap.AapService
import com.andrerinas.openheadunit.aap.protocol.proto.Wireless
import com.andrerinas.openheadunit.connection.CommManager
import com.andrerinas.openheadunit.connection.carplaynative.ksw.ZjLeaseHandshakeLink
import com.andrerinas.openheadunit.connection.carplaynative.ksw.ZjSharedStream
import com.andrerinas.openheadunit.connection.wifi.direct.GroupIdentityStability
import com.andrerinas.openheadunit.connection.wifi.modes.WifiLauncherNative
import com.andrerinas.openheadunit.connection.wifi.modes.nativeaa.zjsocket.ZjSocketHandshakeLink
import com.andrerinas.openheadunit.utils.Settings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.AdditionalAnswers
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Integration tests for R4-02: cancelling an enrolled Android Auto attempt over an opaque ZJ
 * transport (`peerAddress == null` on both [ZjLeaseHandshakeLink] and [ZjSocketHandshakeLink])
 * MUST close the underlying link, unblock its reader, cancel and join the handshake job BEFORE
 * teardown completes, and fence all late WPP messages and peer-candidate publications.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [29])
class ZjOpaqueHandshakeCancellationTest {

    private lateinit var realApp: Application
    private lateinit var app: App
    private lateinit var service: AapService
    private lateinit var settings: Settings
    private lateinit var commManager: CommManager
    private lateinit var launcher: WifiLauncherNative
    private lateinit var scope: CoroutineScope
    private lateinit var manager: NativeAaHandshakeManager

    @Before
    fun setUp() {
        ShadowSystemClock.advanceBy(10_000L, TimeUnit.MILLISECONDS)
        realApp = RuntimeEnvironment.getApplication()
        app = mock(defaultAnswer = AdditionalAnswers.delegatesTo<Any>(realApp))
        doReturn(app).whenever(app).applicationContext
        settings = Settings(realApp)
        commManager = mock {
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
        service = mock(defaultAnswer = AdditionalAnswers.delegatesTo<Any>(realApp))
        doReturn(app).whenever(service).applicationContext
        launcher = mock {
            on { strategy } doReturn NativeStrategy.WIFI_DIRECT
            on { isWirelessServerListening() } doReturn true
        }
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        manager = NativeAaHandshakeManager(service, launcher, scope).apply {
            setRunningForTest(true)
            updateWifiCredentials(
                ssid = "DIRECT-AA-TEST",
                psk = "12345678",
                ip = "192.168.49.1",
                bssid = "02:AA:BB:CC:DD:EE",
                identity = GroupIdentityStability.STABLE,
            )
        }
    }

    @After
    fun tearDown() {
        manager.stop()
        scope.cancel()
    }

    /** Records WPP frames written by the head unit and allows inspecting types before/after cancel. */
    private class FrameRecorderOutputStream : OutputStream() {
        private val raw = ByteArrayOutputStream()
        val frameTypes = CopyOnWriteArrayList<Int>()
        val firstFrameWritten = CountDownLatch(1)
        val startRequestWritten = CountDownLatch(1)
        @Volatile var writesAfterFreeze = AtomicInteger(0)
        @Volatile private var frozen = false

        @Synchronized
        override fun write(b: Int) {
            write(byteArrayOf(b.toByte()), 0, 1)
        }

        @Synchronized
        override fun write(b: ByteArray, off: Int, len: Int) {
            if (frozen) writesAfterFreeze.incrementAndGet()
            raw.write(b, off, len)
            parseCompleteFramesLocked()
        }

        @Synchronized
        fun freezeForNoMoreWrites() {
            frozen = true
        }

        private var parsedOffset = 0
        private fun parseCompleteFramesLocked() {
            val all = raw.toByteArray()
            while (all.size - parsedOffset >= WppFraming.HEADER_SIZE) {
                val hdr = all.copyOfRange(parsedOffset, parsedOffset + WppFraming.HEADER_SIZE)
                val payloadLen = WppFraming.decodePayloadSize(hdr)
                val type = WppFraming.decodeType(hdr)
                if (all.size - parsedOffset < WppFraming.HEADER_SIZE + payloadLen) break
                parsedOffset += WppFraming.HEADER_SIZE + payloadLen
                frameTypes += type
                firstFrameWritten.countDown()
                if (type == WppMessageType.START_REQUEST) startRequestWritten.countDown()
            }
        }
    }

    private fun versionResponseFrame(mac: String, deviceId: String): ByteArray {
        val payload = Wireless.WifiVersionResponse.newBuilder()
            .setMajor(4)
            .setMinor(2)
            .setStatus(0)
            .setDeviceInfo(
                Wireless.WppWifiDeviceInfo.newBuilder()
                    .setDeviceId(deviceId)
                    .setBluetoothAddress(mac),
            )
            .build()
            .toByteArray()
        return WppFraming.encodeFrame(payload, WppMessageType.VERSION_RESPONSE)
    }

    private fun infoRequestFrame(): ByteArray =
        WppFraming.encodeFrame(ByteArray(0), WppMessageType.INFO_REQUEST)

    private fun makeMockLocalSocket(
        fromPhone: LinkedBlockingQueue<ByteArray>,
        toPhone: OutputStream,
        readerBlocked: CountDownLatch,
        readerExited: CountDownLatch,
        closedFlag: AtomicBoolean,
    ): LocalSocket {
        val input = object : InputStream() {
            private var current: ByteArray = ByteArray(0)
            private var pos = 0

            override fun read(): Int {
                val b = ByteArray(1)
                val n = read(b, 0, 1)
                return if (n < 0) -1 else b[0].toInt() and 0xFF
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (len == 0) return 0
                while (pos >= current.size) {
                    if (closedFlag.get()) {
                        readerExited.countDown()
                        return -1
                    }
                    readerBlocked.countDown()
                    val next = try {
                        fromPhone.take()
                    } catch (_: InterruptedException) {
                        readerExited.countDown()
                        throw IOException("interrupted")
                    }
                    if (next.isEmpty()) {
                        readerExited.countDown()
                        return -1
                    }
                    current = next
                    pos = 0
                }
                val n = minOf(len, current.size - pos)
                System.arraycopy(current, pos, b, off, n)
                pos += n
                return n
            }
        }
        return mock {
            on { inputStream } doReturn input
            on { outputStream } doReturn toPhone
            on { shutdownInput() } doAnswer {
                if (closedFlag.compareAndSet(false, true)) {
                    fromPhone.add(ByteArray(0))
                }
                Unit
            }
            on { close() } doAnswer {
                closedFlag.set(true)
                fromPhone.add(ByteArray(0))
                Unit
            }
        }
    }

    @Test
    fun `R4-02 ZjLeaseHandshakeLink with blocked reader and credential-send barrier cancels, closes, joins, and emits zero later traffic or candidates`() = runBlocking {
        val enrolledMac = "02:11:22:33:44:55"
        val attemptId = 42L
        val fromPhone = LinkedBlockingQueue<ByteArray>()
        val toPhone = FrameRecorderOutputStream()
        val stream = ZjSharedStream(
            input = object : InputStream() {
                override fun read() = throw UnsupportedOperationException()
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    val next = fromPhone.take()
                    if (next.isEmpty()) return -1
                    next.copyInto(b, off, 0, minOf(len, next.size))
                    return minOf(len, next.size)
                }
            },
            output = toPhone,
            drains = false,
            shut = { fromPhone.add(ByteArray(0)) },
        )
        val lease = stream.lease()
        val link = ZjLeaseHandshakeLink(lease, observedModuleMac = null, offerGeneration = 1L)
        assertNull("opaque ZJ lease link must have null peerAddress", link.peerAddress)

        val handoffPeers = CopyOnWriteArrayList<String>()
        manager.handoffPeerListener = { handoffPeers += it }

        val reachedCredentialBarrier = CountDownLatch(1)
        val releaseCredentialBarrier = CountDownLatch(1)
        manager.beforeSendCredentialsForTest = {
            reachedCredentialBarrier.countDown()
            // Wait until cancel/teardown runs; verifies both cancellation and post-barrier ownership fence!
            releaseCredentialBarrier.await(5, TimeUnit.SECONDS)
        }

        val handshakeJob = launch(Dispatchers.IO) {
            manager.handleHandshakeForTest(
                link = link,
                executiveAttemptId = attemptId,
                observedPeerMac = null,
            )
        }
        try {
            // Wait for HU -> Type 4 (WifiVersionRequest), then send Type 5 + Type 2 so the handshake
            // reaches the credential-send barrier while its reader remains blocked on subsequent reads!
            assertTrue("HU must send opening Type 4", toPhone.firstFrameWritten.await(5, TimeUnit.SECONDS))
            fromPhone.add(versionResponseFrame(enrolledMac, "11111111-2222-3333-4444-555555555555"))
            assertTrue("HU must send Type 1 after Type 5", toPhone.startRequestWritten.await(5, TimeUnit.SECONDS))
            fromPhone.add(infoRequestFrame())
            assertTrue("handshake must reach Type 3 credential-send barrier", reachedCredentialBarrier.await(5, TimeUnit.SECONDS))
            assertTrue("isHandshakeInFlight must be true before cancellation", manager.isHandshakeInFlight())

            // Simulate Executive Cancel + Switch to CarPlay (passes enrolled MAC + attemptId).
            val cancelJob = launch(Dispatchers.IO) {
                manager.cancelExecutiveAttempt(expectedTargetMac = enrolledMac, expectedAttemptId = attemptId)
            }
            // Wait briefly for cancelExecutiveAttempt to revoke ownership & close link, then release barrier.
            val closedDeadline = System.nanoTime() + 5_000_000_000L
            while (lease.active && System.nanoTime() < closedDeadline) delay(5L)
            assertFalse("cancelExecutiveAttempt must close ZjLeaseHandshakeLink even with peerAddress == null", lease.active)
            toPhone.freezeForNoMoreWrites()
            releaseCredentialBarrier.countDown()

            cancelJob.join()
            // Handshake job MUST be completely terminated/joined before teardown completes!
            handshakeJob.join()
            assertFalse("handshake job must be terminated after cancelExecutiveAttempt", handshakeJob.isActive)
            assertFalse("isHandshakeInFlight must be false", manager.isHandshakeInFlight())
            assertFalse("isHandoffSettling must be false", manager.isHandoffSettling())

            assertFalse(
                "Type 3 credentials must NEVER be written after cancellation",
                toPhone.frameTypes.contains(WppMessageType.INFO_RESPONSE),
            )
            assertEquals("zero WPP writes after cancellation", 0, toPhone.writesAfterFreeze.get())
            assertNull(
                "zero peer candidates may survive or be published after cancellation",
                manager.consumeSessionPeerForSocket("192.168.49.10"),
            )
            assertTrue("zero handoffPeerListener callbacks for cancelled opaque owner", handoffPeers.isEmpty())
        } finally {
            releaseCredentialBarrier.countDown()
            handshakeJob.cancel()
            lease.close()
            stream.close()
        }
    }

    @Test
    fun `R4-02 ZjSocketHandshakeLink with blocked reader and credential-send barrier cancels, closes socket, joins, and fences candidates`() = runBlocking {
        val enrolledMac = "02:AA:BB:CC:DD:EE"
        val attemptId = 77L
        val fromPhone = LinkedBlockingQueue<ByteArray>()
        val toPhone = FrameRecorderOutputStream()
        val readerBlocked = CountDownLatch(1)
        val readerExited = CountDownLatch(1)
        val socketClosed = AtomicBoolean(false)
        val localSocket = makeMockLocalSocket(fromPhone, toPhone, readerBlocked, readerExited, socketClosed)
        val link = ZjSocketHandshakeLink(localSocket)
        assertNull("opaque ZJ socket link must have null peerAddress", link.peerAddress)

        val handoffPeers = CopyOnWriteArrayList<String>()
        manager.handoffPeerListener = { handoffPeers += it }

        val reachedCredentialBarrier = CountDownLatch(1)
        val releaseCredentialBarrier = CountDownLatch(1)
        manager.beforeSendCredentialsForTest = {
            reachedCredentialBarrier.countDown()
            releaseCredentialBarrier.await(5, TimeUnit.SECONDS)
        }

        val handshakeJob = launch(Dispatchers.IO) {
            manager.handleHandshakeForTest(
                link = link,
                executiveAttemptId = attemptId,
                observedPeerMac = null,
            )
        }
        try {
            assertTrue("reader must block on socket input", readerBlocked.await(5, TimeUnit.SECONDS))
            assertTrue("HU must send opening Type 4", toPhone.firstFrameWritten.await(5, TimeUnit.SECONDS))
            fromPhone.add(versionResponseFrame(enrolledMac, "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee"))
            assertTrue("HU must send Type 1", toPhone.startRequestWritten.await(5, TimeUnit.SECONDS))
            fromPhone.add(infoRequestFrame())
            assertTrue("handshake must reach credential-send barrier", reachedCredentialBarrier.await(5, TimeUnit.SECONDS))
            assertTrue("isHandshakeInFlight must be true before cancellation", manager.isHandshakeInFlight())

            val cancelJob = launch(Dispatchers.IO) {
                manager.cancelExecutiveAttempt(expectedTargetMac = enrolledMac, expectedAttemptId = attemptId)
            }
            val closedDeadline = System.nanoTime() + 5_000_000_000L
            while (!socketClosed.get() && System.nanoTime() < closedDeadline) delay(5L)
            assertTrue("cancelExecutiveAttempt must close ZjSocketHandshakeLink LocalSocket", socketClosed.get())
            assertTrue("blocked socket reader must unblock and exit immediately on close", readerExited.await(5, TimeUnit.SECONDS))
            toPhone.freezeForNoMoreWrites()
            releaseCredentialBarrier.countDown()

            cancelJob.join()
            handshakeJob.join()
            assertFalse("handshake job must be terminated before teardown completes", handshakeJob.isActive)
            assertFalse("isHandshakeInFlight must be false", manager.isHandshakeInFlight())
            assertFalse("Type 3 credentials must NEVER be sent", toPhone.frameTypes.contains(WppMessageType.INFO_RESPONSE))
            assertEquals("zero WPP writes after cancellation", 0, toPhone.writesAfterFreeze.get())
            assertNull(
                "zero candidates from cancelled ZjSocketHandshakeLink",
                manager.consumeSessionPeerForSocket("192.168.49.20"),
            )
            assertTrue("zero handoffPeerListener callbacks after cancel", handoffPeers.isEmpty())
        } finally {
            releaseCredentialBarrier.countDown()
            handshakeJob.cancel()
            fromPhone.add(ByteArray(0))
        }
    }

    @Test
    fun `R4-02 cancelExecutiveAttempt is strictly scoped by attemptId and blocks late start of a cancelled attempt`() = runBlocking {
        val fromPhone = LinkedBlockingQueue<ByteArray>()
        val toPhone = FrameRecorderOutputStream()
        val readerBlocked = CountDownLatch(1)
        val readerExited = CountDownLatch(1)
        val socketClosed = AtomicBoolean(false)
        val localSocket = makeMockLocalSocket(fromPhone, toPhone, readerBlocked, readerExited, socketClosed)
        val link = ZjSocketHandshakeLink(localSocket)

        // Start attempt #99.
        val job99 = launch(Dispatchers.IO) {
            manager.handleHandshakeForTest(link = link, executiveAttemptId = 99L, observedPeerMac = null)
        }
        try {
            assertTrue("attempt #99 must start and send Type 4", toPhone.firstFrameWritten.await(5, TimeUnit.SECONDS))

            // Cancelling an OLD attempt #98 MUST NOT cancel or close live attempt #99!
            manager.cancelExecutiveAttempt(expectedTargetMac = "02:11:22:33:44:55", expectedAttemptId = 98L)
            assertFalse("cancelling stale attempt #98 must not close attempt #99", socketClosed.get())
            assertTrue("attempt #99 must remain active", job99.isActive)

            // A late-arriving handleHandshake for already-cancelled attempt #98 must close immediately with zero TX!
            val lateClosed = AtomicBoolean(false)
            val lateOut = FrameRecorderOutputStream()
            val lateSocket = makeMockLocalSocket(
                LinkedBlockingQueue(), lateOut, CountDownLatch(1), CountDownLatch(1), lateClosed,
            )
            manager.handleHandshakeForTest(
                link = ZjSocketHandshakeLink(lateSocket),
                executiveAttemptId = 98L,
                observedPeerMac = null,
            )
            assertTrue("late link for cancelled attempt #98 must close immediately", lateClosed.get())
            assertTrue("late link for cancelled attempt #98 must emit zero WPP frames", lateOut.frameTypes.isEmpty())

            // Now cancel attempt #99 cleanly.
            manager.cancelExecutiveAttempt(expectedTargetMac = "02:11:22:33:44:55", expectedAttemptId = 99L)
            job99.join()
            assertTrue("attempt #99 socket must close on matching cancel", socketClosed.get())
            assertTrue("attempt #99 reader must exit cleanly", readerExited.await(5, TimeUnit.SECONDS))
        } finally {
            job99.cancel()
            fromPhone.add(ByteArray(0))
        }
    }

    @Test
    fun `pausePokeForArbiter cancels active pokeJob without marking user selection cancel`() {
        val canceledField = NativeAaHandshakeManager::class.java.getDeclaredField("isSelectionCanceled").apply {
            isAccessible = true
        }
        val pokeJobField = NativeAaHandshakeManager::class.java.getDeclaredField("pokeJob").apply {
            isAccessible = true
        }
        val dummyPoke = scope.launch(Dispatchers.IO) { kotlinx.coroutines.delay(60_000L) }
        pokeJobField.set(manager, dummyPoke)

        manager.pausePokeForArbiter("wireless CarPlay session")

        assertFalse("pausePokeForArbiter must NOT set isSelectionCanceled=true", canceledField.getBoolean(manager))
        assertTrue("pausePokeForArbiter must cancel the active pokeJob", dummyPoke.isCancelled)
        assertTrue("shouldAcceptHandshake must stay open after arbiter pause", manager.shouldAcceptHandshake("02:AA:00:00:00:01"))

        // Contrast with cancelPoke(), which still marks explicit user cancel.
        manager.cancelPoke()
        assertTrue("cancelPoke must still set isSelectionCanceled=true", canceledField.getBoolean(manager))
    }
}
