// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.connection.carplaynative.wireless

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Surface
import androidx.lifecycle.Lifecycle
import com.andrerinas.openheadunit.AapBroadcastReceiver
import com.andrerinas.openheadunit.App
import com.andrerinas.openheadunit.AppComponent
import com.andrerinas.openheadunit.aap.AapProjectionActivity
import com.andrerinas.openheadunit.aap.AapService
import com.andrerinas.openheadunit.aap.DecoderCoverPolicy
import com.andrerinas.openheadunit.app.ProjectionRaiseGate
import com.andrerinas.openheadunit.connection.CommManager
import com.andrerinas.openheadunit.connection.carplaybox.BoxAudioSink
import com.andrerinas.openheadunit.connection.carplaybox.BoxVideoSink
import com.andrerinas.openheadunit.connection.carplaybox.CarPlayBoxAudioFormat
import com.andrerinas.openheadunit.connection.carplaynative.BoxGate
import com.andrerinas.openheadunit.connection.carplaynative.CarPlayFpsPolicy
import com.andrerinas.openheadunit.connection.carplaynative.CarPlayNativeManager
import com.andrerinas.openheadunit.connection.carplaynative.CarPlayNativeOptions
import com.andrerinas.openheadunit.connection.carplaynative.ksw.KswModule
import com.andrerinas.openheadunit.connection.carplaynative.ksw.ZjSharedStream
import com.andrerinas.openheadunit.connection.projection.SocketProjectionConnection
import com.andrerinas.openheadunit.contract.ProjectionActivityRequest
import com.andrerinas.openheadunit.decoder.video.DecoderStopPolicy
import com.andrerinas.openheadunit.decoder.video.VideoDecoder
import com.andrerinas.openheadunit.device.ReverseCameraHold
import com.andrerinas.openheadunit.utils.ActivityState
import com.andrerinas.openheadunit.utils.AppLog
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.AdditionalAnswers
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.doReturn
import org.mockito.Mockito.doThrow
import org.mockito.Mockito.mock as javaMock
import org.mockito.Mockito.never
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doReturn as kDoReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.BindException
import java.net.DatagramPacket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Deterministic regression tests for all AVIN live-log audit findings (AVIN-01..09) and
 * independent re-audit findings (RE-01..05):
 * - AVIN-01 / AVIN-02 / RE-04: CarPlayMdnsResponder explicit-interface membership, null suppression,
 *   leaveGroup + EADDRINUSE socket reset, partial-socket cleanup on bind failure, concurrent close
 *   during start, receive IOException recovery, exact query reply & TTL-0 goodbye ordering, and
 *   bounded 2-second backoff + coalesced warning under persistent send failure with continuous traffic.
 * - AVIN-03 / RE-03: Production tearDownProjectionWatchdogsAndSurfaceForDestroy() (wired in onDestroy)
 *   settles pending focus cycle, detaches owned surface, cancels entire watchdog queue, blocks
 *   post-destroy reposts, and preserves API 16 / missing-Activity.isDestroyed ROM compatibility.
 * - AVIN-04 / AVIN-08: Instance-scoped front deduplication (real onTopResumedActivityChanged /
 *   releaseForegroundOwnershipIfCurrent, finishing/destroyed/multi-resume handling, no auto-raise
 *   timestamp on skip, reverse/foreign-cover/no_ui preserved).
 * - AVIN-05: SocketProjectionConnection real loopback INFO vs ERROR vs WARN and one-shot connect().
 * - AVIN-06 / RE-01 / RE-02 / RE-05: CarPlayWirelessManager lineage- and idle-scoped offer refresh:
 *   M4 admission race deferred without teardown, User Stop delayed in onBeforeUserExit retires
 *   already-admitted refresh descendant without touching newer manual start, Executive cancellation
 *   retires both pending and admitted refresh descendants, and mid-construction settings change
 *   triggers one coalesced lineage-scoped refresh.
 * - AVIN-07: CarPlayFpsPolicy explicit conservative 30fps fallback on false/false.
 * - AVIN-09: ZjSharedStream.Lease no longer exposes unguarded clearBuffered().
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [29])
class AvinLiveLogFixesTest {

    private var prevLogger: AppLog.Logger = AppLog.LOGGER
    private var prevForeground: Boolean = false
    private var prevScreenless: Boolean = false
    private var prevCoveredBy: String? = null
    private var prevHasIsDestroyed: Boolean = true
    private val logs = CopyOnWriteArrayList<Pair<Int, String>>()

    @Before
    fun setUp() {
        prevLogger = AppLog.LOGGER
        prevForeground = AapProjectionActivity.isForeground
        prevScreenless = getScreenless()
        prevCoveredBy = getCoveredBy()
        prevHasIsDestroyed = ActivityState.hasIsDestroyed
        logs.clear()
        AppLog.LOGGER = object : AppLog.Logger {
            override fun println(priority: Int, tag: String, msg: String) {
                logs += priority to msg
            }
        }
        AapProjectionActivity.isForeground = false
        AapProjectionActivity.registerForegroundInstanceForTest(null)
        setScreenless(false)
        setCoveredBy(null)
        ActivityState.hasIsDestroyed = true
        resetReverseHoldProcess()
    }

    @After
    fun tearDown() {
        AppLog.LOGGER = prevLogger
        AapProjectionActivity.isForeground = prevForeground
        AapProjectionActivity.registerForegroundInstanceForTest(null)
        setScreenless(prevScreenless)
        setCoveredBy(prevCoveredBy)
        ActivityState.hasIsDestroyed = prevHasIsDestroyed
        resetReverseHoldProcess()
    }

    private fun getScreenless(): Boolean =
        AapService::class.java.getDeclaredField("screenlessSession").apply { isAccessible = true }.getBoolean(null)

    private fun setScreenless(value: Boolean) {
        AapService::class.java.getDeclaredField("screenlessSession").apply {
            isAccessible = true
            setBoolean(null, value)
        }
    }

    private fun getCoveredBy(): String? =
        ProjectionRaiseGate::class.java.getDeclaredField("coveredBy").apply { isAccessible = true }.get(ProjectionRaiseGate) as String?

    private fun setCoveredBy(value: String?) {
        ProjectionRaiseGate::class.java.getDeclaredField("coveredBy").apply {
            isAccessible = true
            set(ProjectionRaiseGate, value)
        }
    }

    private fun resetReverseHoldProcess() {
        val hold = ReverseCameraHold.process
        hold.disarm()
        for (fieldName in listOf("lastStartAtMs", "lastAutoRaiseAtMs")) {
            ReverseCameraHold::class.java.getDeclaredField(fieldName).apply {
                isAccessible = true
                set(hold, null)
            }
        }
    }

    private fun mdnsConfig() = CarPlayMdnsResponder.Config(
        displayName = "OpenHU",
        deviceIdMac = "02:EE:00:00:00:20",
        model = "OpenHU1,1",
        pairingId = "00000000-0000-0000-0000-c49880c46ed7",
        publicKeyHex = "",
    )

    private fun mockIface(index: Int, name: String = "p2p0"): NetworkInterface =
        javaMock(NetworkInterface::class.java).also {
            doReturn(index).whenever(it).index
            doReturn(name).whenever(it).name
        }

    private fun newWirelessManager(
        optionsProvider: () -> CarPlayNativeOptions,
        gate: BoxGate = object : BoxGate {
            override fun begin(what: String, aaSessionLive: Boolean) = true
            override fun end() = Unit
        },
        onAudioClose: () -> Unit = {},
    ): CarPlayWirelessManager {
        val fakeAudio = object : BoxAudioSink {
            override fun open() = Unit
            override fun configure(channel: Int, format: CarPlayBoxAudioFormat.Format) = Unit
            override fun write(channel: Int, buf: ByteArray, off: Int, len: Int) = Unit
            override fun close() = onAudioClose()
        }
        val fakeVideo = object : BoxVideoSink {
            override fun decode(buf: ByteArray, off: Int, len: Int) = Unit
            override fun hookKeyframeRequests(request: (reason: String) -> Unit) = Unit
            override fun unhookKeyframeRequests() = Unit
            override fun stop(reason: String) = Unit
        }
        return CarPlayWirelessManager(
            context = RuntimeEnvironment.getApplication(),
            video = fakeVideo,
            audio = fakeAudio,
            gate = gate,
            aaSessionLive = { false },
            displaySize = { 1920 to 720 },
            densityDpi = { 240 },
            onRaiseScreen = {},
            options = optionsProvider,
        )
    }

    // -------------------------------------------------------------------------
    // AVIN-01 & AVIN-02 & RE-04: CarPlayMdnsResponder membership, lifecycle & backoff
    // -------------------------------------------------------------------------

    @Test
    fun `AVIN-01 null interface never falls back to default join and 11-null-11 and 11-17-11 retire memberships and reset socket on EADDRINUSE`() {
        val addr = InetAddress.getByName("192.168.49.1") as Inet4Address
        val iface11 = mockIface(11)
        val iface17 = mockIface(17)
        val currentIface = AtomicReference<NetworkInterface?>(null)

        val sock1 = javaMock(MulticastSocket::class.java)
        val sock2 = javaMock(MulticastSocket::class.java)
        val sock3 = javaMock(MulticastSocket::class.java)
        val createdSockets = ArrayDeque(listOf(sock2, sock3))

        val responder = CarPlayMdnsResponder(mdnsConfig(), addr).apply {
            interfaceProvider = { currentIface.get() }
            socketFactory = { createdSockets.removeFirst() }
        }

        val nullRes = responder.syncMulticastMembership(sock1, logFailure = true)
        assertFalse(nullRes.newlyJoined)
        assertFalse(nullRes.joined)
        @Suppress("DEPRECATION")
        verify(sock1, never()).joinGroup(any<InetAddress>())
        verify(sock1, never()).joinGroup(any(), any())

        currentIface.set(iface11)
        val sock1Joins = AtomicInteger(0)
        doAnswer {
            when (sock1Joins.incrementAndGet()) {
                1 -> throw IOException("ENODEV")
                2 -> null
                else -> throw IOException("EADDRINUSE")
            }
        }.whenever(sock1).joinGroup(any(), any())

        assertFalse(responder.syncMulticastMembership(sock1).joined)
        val joined11 = responder.syncMulticastMembership(sock1)
        assertTrue(joined11.newlyJoined)
        assertTrue(joined11.joined)
        verify(sock1, times(2)).networkInterface = iface11
        assertFalse(responder.syncMulticastMembership(sock1).newlyJoined)

        // 11 -> null -> 11 with EADDRINUSE -> resets UDP socket cleanly.
        currentIface.set(null)
        assertFalse(responder.syncMulticastMembership(sock1).joined)
        verify(sock1, times(1)).leaveGroup(any(), any())

        currentIface.set(iface11)
        val recovered11 = responder.syncMulticastMembership(sock1)
        assertTrue(recovered11.newlyJoined)
        assertSame(sock2, recovered11.socket)
        verify(sock1).close()
        verify(sock2, times(1)).joinGroup(any(), any())

        // 11 -> 17 with leaveGroup failure -> resets UDP socket to sock3.
        doThrow(IOException("ENODEV")).whenever(sock2).leaveGroup(any(), any())
        currentIface.set(iface17)
        val moved17 = responder.syncMulticastMembership(sock2)
        assertTrue(moved17.newlyJoined)
        assertSame(sock3, moved17.socket)
        verify(sock2).close()
        verify(sock3, times(1)).joinGroup(any(), any())

        // 17 -> 11 leaves 17 and joins 11 on sock3.
        currentIface.set(iface11)
        val back11 = responder.syncMulticastMembership(sock3)
        assertTrue(back11.newlyJoined)
        assertSame(sock3, back11.socket)
        verify(sock3, times(1)).leaveGroup(any(), any())
        verify(sock3, times(2)).joinGroup(any(), any())
    }

    @Test
    fun `AVIN-02 runLoop answers incoming query, recovers after receive IOException, and emits no positive packets after close goodbye`() {
        val addr = InetAddress.getByName("192.168.49.1") as Inet4Address
        val iface11 = mockIface(11)
        val currentIface = AtomicReference<NetworkInterface?>(null)
        val fakeClock = AtomicLong(1_000L)

        val queryDelivered = AtomicBoolean(false)
        val queryReplySentLatch = CountDownLatch(1)
        val recoveredAnnounceSentLatch = CountDownLatch(1)
        val sawGoodbye = AtomicBoolean(false)
        val positiveAfterGoodbye = AtomicBoolean(false)
        val sock1Announcements = AtomicInteger(0)
        val sock2Announcements = AtomicInteger(0)
        val sockIndex = AtomicInteger(0)

        val airplayQuery = buildMdnsQuery("_airplay._tcp.local")

        fun buildFakeSocket(id: Int): MulticastSocket {
            val s = javaMock(MulticastSocket::class.java)
            val closedLocally = AtomicBoolean(false)
            val recvCount = AtomicInteger(0)
            doAnswer {
                closedLocally.set(true)
                null
            }.whenever(s).close()

            doAnswer { inv ->
                val p = inv.getArgument<DatagramPacket>(0)
                val bytes = p.data.copyOfRange(p.offset, p.offset + p.length)
                val isResponse = isMdnsResponse(bytes)
                val ttlZero = isTtlZeroAnnouncement(bytes)
                if (ttlZero) {
                    sawGoodbye.set(true)
                } else if (isResponse) {
                    if (sawGoodbye.get()) positiveAfterGoodbye.set(true)
                    if (id == 1) {
                        sock1Announcements.incrementAndGet()
                        if (queryDelivered.get()) {
                            queryReplySentLatch.countDown()
                        }
                    } else if (id == 2) {
                        sock2Announcements.incrementAndGet()
                        recoveredAnnounceSentLatch.countDown()
                    }
                }
                null
            }.whenever(s).send(any())

            doAnswer { inv ->
                if (closedLocally.get()) throw SocketException("Socket closed")
                val n = recvCount.incrementAndGet()
                if (id == 1) {
                    when (n) {
                        1 -> {
                            // Interface still null -> advance past 2s and confirm zero sends occur.
                            fakeClock.addAndGet(2_500L)
                            throw SocketTimeoutException()
                        }
                        2 -> {
                            assertEquals("no announcements while interface is null", 0, sock1Announcements.get())
                            currentIface.set(iface11)
                            fakeClock.addAndGet(2_500L)
                            throw SocketTimeoutException()
                        }
                        3 -> {
                            // Deliver an AirPlay PTR query; send() must emit an explicit reply before next receive.
                            val p = inv.getArgument<DatagramPacket>(0)
                            System.arraycopy(airplayQuery, 0, p.data, 0, airplayQuery.size)
                            p.length = airplayQuery.size
                            queryDelivered.set(true)
                            return@doAnswer null
                        }
                        4 -> {
                            // Trigger a non-timeout receive IOException -> must recreate socket #2.
                            throw IOException("Network is down")
                        }
                        else -> throw SocketTimeoutException()
                    }
                } else {
                    // Socket #2 stays responsive until responder.close() closes it.
                    Thread.sleep(10)
                    throw SocketTimeoutException()
                }
            }.whenever(s).receive(any())

            return s
        }

        val responder = CarPlayMdnsResponder(mdnsConfig(), addr).apply {
            interfaceProvider = { currentIface.get() }
            clockMs = { fakeClock.get() }
            retryWaitMs = 5L
            socketFactory = { buildFakeSocket(sockIndex.incrementAndGet()) }
        }

        responder.start()
        try {
            assertTrue("responder must actually send reply to incoming AirPlay query", queryReplySentLatch.await(3, TimeUnit.SECONDS))
            assertTrue("responder must recover on socket #2 and send positive announcement", recoveredAnnounceSentLatch.await(3, TimeUnit.SECONDS))
            assertEquals("must create exactly 2 sockets (initial + recovered)", 2, sockIndex.get())
            assertTrue("sock1 must have sent join announcement + explicit query reply", sock1Announcements.get() >= 2)
            assertTrue("sock2 must have sent post-recovery announcement", sock2Announcements.get() >= 1)
        } finally {
            // Close only AFTER socket #2 has joined and sent a positive announcement, using real close() boundary.
            responder.close()
        }

        assertTrue("close() must send TTL-0 goodbye when joined", sawGoodbye.get())
        assertFalse("worker must NEVER emit positive packets after close()/goodbye", positiveAfterGoodbye.get())
    }

    @Test
    fun `AVIN-02 failed bind closes partial socket and concurrent close during start leaks no orphan`() {
        val addr = InetAddress.getByName("192.168.49.1") as Inet4Address

        // 1. Failing bind inside configureSocket closes the partial socket and does not start worker.
        val partialSock = javaMock(MulticastSocket::class.java)
        doThrow(BindException("Address already in use")).whenever(partialSock).bind(any())
        val failResponder = CarPlayMdnsResponder(mdnsConfig(), addr).apply {
            socketFactory = { configureSocket(partialSock) }
        }
        try {
            failResponder.start()
            fail("expected BindException from start()")
        } catch (_: BindException) {
            // expected
        }
        verify(partialSock, times(1)).close()
        verify(partialSock, never()).receive(any())

        // 2. Concurrent close() while socketFactory is blocked closes returned socket and starts no worker.
        val inFactory = CountDownLatch(1)
        val allowReturn = CountDownLatch(1)
        val raceSock = javaMock(MulticastSocket::class.java)
        val raceResponder = CarPlayMdnsResponder(mdnsConfig(), addr).apply {
            socketFactory = {
                inFactory.countDown()
                allowReturn.await(3, TimeUnit.SECONDS)
                raceSock
            }
        }
        val startThread = Thread { raceResponder.start() }.apply { start() }
        assertTrue(inFactory.await(3, TimeUnit.SECONDS))
        raceResponder.close()
        allowReturn.countDown()
        startThread.join(3_000)

        verify(raceSock, times(1)).close()
        verify(raceSock, never()).receive(any())
    }

    @Test
    fun `RE-04 persistent send failures with continuous receive traffic enforce bounded 2s backoff, coalesce warnings, suppress discovery, and recover when healthy`() {
        val addr = InetAddress.getByName("192.168.49.1") as Inet4Address
        val iface11 = mockIface(11)
        val fakeClock = AtomicLong(10_000L)
        val sendsFail = AtomicBoolean(true)
        val socketsCreated = AtomicInteger(0)
        val joinCalls = AtomicInteger(0)
        val discoveredPhoneCount = AtomicInteger(0)
        val discoveredLatch = CountDownLatch(1)
        val tenTicksDuringOutage = CountDownLatch(10)
        val releaseBackoffPhase = CountDownLatch(1)
        val thirdSocketJoined = CountDownLatch(1)
        val phoneResponsePkt = buildPhoneCtrlResponse()

        fun buildSocket(id: Int): MulticastSocket {
            val s = javaMock(MulticastSocket::class.java)
            val closedLocally = AtomicBoolean(false)
            val tick = AtomicInteger(0)
            doAnswer { closedLocally.set(true); null }.whenever(s).close()
            doAnswer {
                val c = joinCalls.incrementAndGet()
                if (c >= 3) thirdSocketJoined.countDown()
                null
            }.whenever(s).joinGroup(any(), any())
            doAnswer {
                if (sendsFail.get()) throw IOException("ENETUNREACH")
                null
            }.whenever(s).send(any())
            doAnswer { inv ->
                if (closedLocally.get()) throw SocketException("Socket closed")
                val n = tick.incrementAndGet()
                val p = inv.getArgument<DatagramPacket>(0)
                System.arraycopy(phoneResponsePkt, 0, p.data, 0, phoneResponsePkt.size)
                p.length = phoneResponsePkt.size
                if (id == 2 && n <= 10) {
                    // Continuous incoming traffic every 10ms within the 2-second backoff window!
                    fakeClock.addAndGet(10L)
                    tenTicksDuringOutage.countDown()
                    return@doAnswer null
                }
                if (id == 2 && n == 11) {
                    releaseBackoffPhase.await(3, TimeUnit.SECONDS)
                    // Heal sends and advance past 2-second retry interval.
                    sendsFail.set(false)
                    fakeClock.addAndGet(2_500L)
                    throw SocketTimeoutException()
                }
                if (id >= 3 && n == 1) {
                    return@doAnswer null
                }
                Thread.sleep(10)
                throw SocketTimeoutException()
            }.whenever(s).receive(any())
            return s
        }

        val responder = CarPlayMdnsResponder(mdnsConfig(), addr) {
            discoveredPhoneCount.incrementAndGet()
            discoveredLatch.countDown()
        }.apply {
            interfaceProvider = { iface11 }
            clockMs = { fakeClock.get() }
            retryWaitMs = 5L
            socketFactory = { buildSocket(socketsCreated.incrementAndGet()) }
        }

        responder.start()
        try {
            // Wait until 10 continuous incoming packets have been processed during the send outage!
            assertTrue(tenTicksDuringOutage.await(3, TimeUnit.SECONDS))
            // Must have done ONLY initial socket (#1) + ONE prompt recovery (#2), NOT 10 resets!
            assertEquals("persistent send failure must perform at most 1 prompt recovery inside 2s window", 2, socketsCreated.get())
            assertEquals("join calls must remain bounded to 2 inside 2s window", 2, joinCalls.get())
            assertEquals("incoming phone records must NOT be discovered while membership is invalidated", 0, discoveredPhoneCount.get())
            val sendWarnCount = logs.count { (prio, msg) -> prio == android.util.Log.WARN && "mDNS send failed" in msg }
            assertEquals("repeated send failures must coalesce to a single warning", 1, sendWarnCount)

            // Now heal sends and advance past 2s backoff -> socket #3 recovers and discovers phone!
            releaseBackoffPhase.countDown()
            assertTrue("bounded 2s retry must join socket #3", thirdSocketJoined.await(3, TimeUnit.SECONDS))
            assertTrue("validly recovered membership must discover incoming phone service", discoveredLatch.await(3, TimeUnit.SECONDS))
            assertEquals(1, discoveredPhoneCount.get())
        } finally {
            responder.close()
        }
    }

    // -------------------------------------------------------------------------
    // AVIN-06, RE-01, RE-02, RE-05: CarPlayWirelessManager lineage-scoped refresh
    // -------------------------------------------------------------------------

    @Test
    fun `AVIN-06 settings refresh defers without tearing down concurrently admitting M4 session`() {
        var disableAudio = false
        val enteredOpen = CountDownLatch(1)
        val allowOpenFinish = CountDownLatch(1)
        val mediaClosed = AtomicInteger(0)
        val refreshAdmitted = AtomicInteger(0)

        val mgr = newWirelessManager(
            optionsProvider = { CarPlayNativeOptions(disableAudioOutput = disableAudio, fps = 60) },
            gate = object : BoxGate {
                override fun begin(what: String, aaSessionLive: Boolean): Boolean {
                    enteredOpen.countDown()
                    allowOpenFinish.await(3, TimeUnit.SECONDS)
                    return true
                }
                override fun end() = Unit
            },
            onAudioClose = { mediaClosed.incrementAndGet() },
        )
        try {
            val gen = mgr.installActiveGenerationForTest(activeOffer = mgr.currentOfferConfig())
            mgr.onRefreshAdmittedForTest = { refreshAdmitted.incrementAndGet(); true }
            val events = mgr.createAirPlayEventsForTest(gen)

            val m4Accepted = AtomicBoolean(false)
            val m4Thread = Thread {
                m4Accepted.set(events.onControlConnectionAccepted("192.168.49.42", 1, "ctrl-1"))
            }.apply { start() }
            assertTrue(enteredOpen.await(3, TimeUnit.SECONDS))

            disableAudio = true
            val refreshThread = Thread { mgr.onAudioOrDisplaySettingsChanged() }.apply { start() }
            // Wait deterministically until refreshThread is parked waiting on SessionSlot.lock!
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (refreshThread.state != Thread.State.WAITING && refreshThread.state != Thread.State.BLOCKED && System.nanoTime() < deadline) {
                Thread.yield()
            }
            allowOpenFinish.countDown()
            m4Thread.join(3_000)
            refreshThread.join(3_000)

            assertTrue("M4 session must be accepted", m4Accepted.get())
            assertTrue("live session must NOT be torn down", mgr.isLive)
            assertEquals("generation must remain unchanged while live", gen, mgr.currentStartGeneration)
            assertEquals("media must NOT have been closed", 0, mediaClosed.get())
            assertEquals("idle refresh must NOT fire during live session", 0, refreshAdmitted.get())
            val pendingRefresh = CarPlayWirelessManager::class.java
                .getDeclaredField("restartListenerAfterSessionEnd")
                .apply { isAccessible = true }
                .getBoolean(mgr)
            assertTrue("refresh must be deferred until session end", pendingRefresh)
        } finally {
            mgr.shutDown()
        }
    }

    @Test
    fun `RE-01 user Stop delayed in onBeforeUserExit retires already-admitted refresh descendant without touching genuine newer manual start`() {
        var disableAudio = false
        val mgr = newWirelessManager({ CarPlayNativeOptions(disableAudioOutput = disableAudio, fps = 60) })
        try {
            val mdns1 = javaMock(CarPlayMdnsResponder::class.java)
            val mdns2 = javaMock(CarPlayMdnsResponder::class.java)
            val gen1 = mgr.installActiveGenerationForTest(mdns = mdns1, activeOffer = mgr.currentOfferConfig())

            val inBeforeUserExit = CountDownLatch(1)
            val allowUserExitResume = CountDownLatch(1)
            val admittedRefreshGen = AtomicInteger(-1)
            val partsField = CarPlayWirelessManager::class.java.getDeclaredField("parts").apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            val parts = partsField.get(mgr) as StartParts<java.io.Closeable, CarPlayMdnsResponder, java.io.Closeable, StartParts.Runner>

            mgr.onBeforeUserExit = {
                inBeforeUserExit.countDown()
                allowUserExitResume.await(3, TimeUnit.SECONDS)
            }
            mgr.onRefreshAdmittedForTest = { newGen ->
                admittedRefreshGen.set(newGen)
                // Publish a real resource on the admitted refresh successor G+1!
                parts.publishMdns(newGen, mdns2)
                true
            }

            // 1. User Stop enters endSession(USER_EXIT), snapshots startAtRequest=gen1, pauses in onBeforeUserExit.
            val stopThread = Thread { mgr.stopSession(CarPlayNativeManager.USER_EXIT) }.apply { start() }
            assertTrue("User Stop must pause in onBeforeUserExit", inBeforeUserExit.await(3, TimeUnit.SECONDS))

            // 2. While Stop is paused, settings change retires gen1 -> advances to gen2 AND ADMITS gen2!
            disableAudio = true
            mgr.onAudioOrDisplaySettingsChanged()
            val gen2 = admittedRefreshGen.get()
            assertTrue("automatic refresh must have admitted gen2 > gen1", gen2 > gen1)
            assertTrue("listener is running at gen2 before Stop resumes", mgr.isListening)
            verify(mdns1, times(1)).close()

            // 3. Release User Stop -> MUST retire refresh descendant gen2, close mdns2, and set stoppedByUser!
            allowUserExitResume.countDown()
            stopThread.join(3_000)

            assertTrue("stoppedByUser must be true after delayed Stop completes", mgr.stoppedByUser)
            assertFalse("admitted refresh descendant gen2 must NOT survive deliberate Stop", mgr.isListening)
            verify(mdns2, times(1)).close()
            assertTrue("generation must have advanced past gen2", mgr.currentStartGeneration > gen2)

            // 4. Genuine later independent start is NOT touched by any stale stop for gen1 or gen2!
            mgr.onBeforeUserExit = null
            val mdnsIndependent = javaMock(CarPlayMdnsResponder::class.java)
            val genIndependent = mgr.installActiveGenerationForTest(mdns = mdnsIndependent, activeOffer = mgr.currentOfferConfig())
            assertFalse("stale stopExecutiveStart(gen1) must NOT touch newer independent start", mgr.stopExecutiveStart(gen1))
            assertFalse("stale stopExecutiveStart(gen2) must NOT touch newer independent start", mgr.stopExecutiveStart(gen2))
            assertTrue("newer independent start must remain listening", mgr.isListening)
            assertEquals(genIndependent, mgr.currentStartGeneration)
            verify(mdnsIndependent, never()).close()
        } finally {
            mgr.shutDown()
        }
    }

    @Test
    fun `RE-02 Executive stopExecutiveStart cancels both pending and already-admitted settings refresh descendants`() {
        var disableAudio = false
        val mgr = newWirelessManager({ CarPlayNativeOptions(disableAudioOutput = disableAudio, fps = 60) })
        try {
            val partsField = CarPlayWirelessManager::class.java.getDeclaredField("parts").apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            val parts = partsField.get(mgr) as StartParts<java.io.Closeable, CarPlayMdnsResponder, java.io.Closeable, StartParts.Runner>

            // Case A: Settings refresh is PENDING (retired gen1 -> gen2, paused before admission).
            val mdnsA1 = javaMock(CarPlayMdnsResponder::class.java)
            val genA1 = mgr.installActiveGenerationForTest(mdns = mdnsA1, activeOffer = mgr.currentOfferConfig())
            val pendingLatch = CountDownLatch(1)
            val allowPendingResume = CountDownLatch(1)
            val refreshAdmittedCount = AtomicInteger(0)
            mgr.onBeforeRefreshStartForTest = {
                pendingLatch.countDown()
                allowPendingResume.await(3, TimeUnit.SECONDS)
            }
            mgr.onRefreshAdmittedForTest = { refreshAdmittedCount.incrementAndGet(); true }

            disableAudio = true
            val refreshThread = Thread { mgr.onAudioOrDisplaySettingsChanged() }.apply { start() }
            assertTrue(pendingLatch.await(3, TimeUnit.SECONDS))

            // Executive cancels using original recorded genA1!
            assertTrue("stopExecutiveStart(genA1) must cancel pending refresh descendant", mgr.stopExecutiveStart(genA1))
            allowPendingResume.countDown()
            refreshThread.join(3_000)

            assertFalse("listener must NOT admit after Executive cancel", mgr.isListening)
            assertEquals("pending refresh must fail closed with zero admissions", 0, refreshAdmittedCount.get())

            // Case B: Settings refresh ALREADY ADMITTED at genB2 with published mdnsB2.
            mgr.onBeforeRefreshStartForTest = null
            disableAudio = false
            val mdnsB1 = javaMock(CarPlayMdnsResponder::class.java)
            val mdnsB2 = javaMock(CarPlayMdnsResponder::class.java)
            val genB1 = mgr.installActiveGenerationForTest(mdns = mdnsB1, activeOffer = mgr.currentOfferConfig())
            val genB2Ref = AtomicInteger(-1)
            mgr.onRefreshAdmittedForTest = { newGen ->
                genB2Ref.set(newGen)
                parts.publishMdns(newGen, mdnsB2)
                true
            }

            disableAudio = true
            mgr.onAudioOrDisplaySettingsChanged()
            assertTrue("refresh genB2 must be admitted and listening", mgr.isListening && genB2Ref.get() > genB1)

            // Executive cancels using original recorded genB1 -> MUST retire admitted genB2 and close mdnsB2!
            assertTrue("stopExecutiveStart(genB1) must retire admitted refresh descendant", mgr.stopExecutiveStart(genB1))
            assertFalse("listener must stop after Executive cancel of original token", mgr.isListening)
            verify(mdnsB2, times(1)).close()

            // Case C: Newer independent Executive start unaffected by stale cancel of genB1.
            val mdnsC = javaMock(CarPlayMdnsResponder::class.java)
            val genC = mgr.installActiveGenerationForTest(mdns = mdnsC, activeOffer = mgr.currentOfferConfig())
            assertFalse("stale cancel of genB1 must NOT affect newer independent genC", mgr.stopExecutiveStart(genB1))
            assertTrue(mgr.isListening)
            assertEquals(genC, mgr.currentStartGeneration)
            verify(mdnsC, never()).close()
        } finally {
            mgr.shutDown()
        }
    }

    @Test
    fun `AVIN-06 RE-05 deferred refresh after session end and post-publish mid-construction flip both respect Stop and coalesce`() {
        var disableAudio = false
        val mgr = newWirelessManager({ CarPlayNativeOptions(disableAudioOutput = disableAudio, fps = 60) })
        try {
            // 1. Deferred refresh after natural session end vs user Stop (synchronized with completion latch, no sleep!).
            val deferredEntered = CountDownLatch(1)
            val allowDeferredProceed = CountDownLatch(1)
            val deferredDone = CountDownLatch(1)
            val refreshAdmitted = AtomicInteger(0)

            val gen1 = mgr.installActiveGenerationForTest(activeOffer = mgr.currentOfferConfig())
            mgr.onRefreshAdmittedForTest = { refreshAdmitted.incrementAndGet(); true }
            mgr.onBeforeDeferredRefreshForTest = {
                deferredEntered.countDown()
                allowDeferredProceed.await(3, TimeUnit.SECONDS)
            }
            mgr.onAfterDeferredRefreshForTest = { deferredDone.countDown() }

            val events = mgr.createAirPlayEventsForTest(gen1)
            assertTrue(events.onControlConnectionAccepted("192.168.49.42", 1, "ctrl-1"))
            disableAudio = true
            mgr.onAudioOrDisplaySettingsChanged()
            events.onEnded("peer disconnected", 1)
            assertTrue(deferredEntered.await(3, TimeUnit.SECONDS))

            mgr.stopSession(CarPlayNativeManager.USER_EXIT)
            allowDeferredProceed.countDown()
            assertTrue("deferred thread must complete cleanly", deferredDone.await(3, TimeUnit.SECONDS))
            assertTrue(mgr.stoppedByUser)
            assertFalse(mgr.isListening)
            assertEquals(0, refreshAdmitted.get())

            // 2. RE-05: Settings flip between options() snapshot and publishServer triggers one coalesced refresh!
            mgr.onBeforeDeferredRefreshForTest = null
            disableAudio = false
            val snapshotOffer = mgr.currentOfferConfig()
            val gen2 = mgr.installActiveGenerationForTest(activeOffer = snapshotOffer)
            val postPublishDone = CountDownLatch(1)
            val postPublishAdmittedGen = AtomicInteger(-1)
            mgr.onAfterDeferredRefreshForTest = { postPublishDone.countDown() }
            mgr.onRefreshAdmittedForTest = { newGen ->
                postPublishAdmittedGen.set(newGen)
                true
            }
            // Flip settings after snapshotOffer was captured, before post-publish check runs:
            disableAudio = true
            val t = mgr.maybeSchedulePostPublishOfferRefresh(gen2, snapshotOffer)
            assertTrue("mid-construction settings change must schedule coalesced refresh", t != null)
            assertTrue(postPublishDone.await(3, TimeUnit.SECONDS))
            assertTrue("coalesced refresh must admit fresh generation > gen2", postPublishAdmittedGen.get() > gen2)
        } finally {
            mgr.shutDown()
        }
    }

    @Test
    fun `R2-01 obsolete startup failure cleanup is exact-generation and cannot retire admitted refresh successor`() {
        var disableAudio = false
        val mgr = newWirelessManager({ CarPlayNativeOptions(disableAudioOutput = disableAudio, fps = 60) })
        try {
            val partsField = CarPlayWirelessManager::class.java.getDeclaredField("parts").apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            val parts = partsField.get(mgr) as StartParts<java.io.Closeable, CarPlayMdnsResponder, java.io.Closeable, StartParts.Runner>

            val module = javaMock(KswModule::class.java)
            val mdnsSuccessor = javaMock(CarPlayMdnsResponder::class.java)
            val unpublishedOldMdns = javaMock(CarPlayMdnsResponder::class.java)

            // 1. G publishes its offer identity (before G's mDNS finishes starting).
            val gen1 = mgr.installActiveGenerationForTest(
                module = module,
                activeOffer = mgr.currentOfferConfig(),
            )
            val gen2Ref = AtomicInteger(-1)
            mgr.onRefreshAdmittedForTest = { newGen ->
                gen2Ref.set(newGen)
                parts.publishMdns(newGen, mdnsSuccessor)
                true
            }

            // 2. Real settings refresh retires G -> G+1 (G stays in activeLineageGens) and admits G+1.
            disableAudio = true
            mgr.onAudioOrDisplaySettingsChanged()
            val gen2 = gen2Ref.get()
            assertTrue("settings refresh must admit successor gen2 > gen1", gen2 > gen1)
            assertTrue(mgr.isListening)

            // 3. Old G's mDNS fails and invokes exact-generation failure cleanup + unpublished resource close.
            val retiredByObsoleteFailure = mgr.retireFailedStart(gen1)
            unpublishedOldMdns.close()

            assertFalse("obsolete startup failure for gen1 must NOT retire refresh successor gen2", retiredByObsoleteFailure)
            assertEquals("gen2 must remain current generation", gen2, mgr.currentStartGeneration)
            assertTrue("gen2 must remain listening", mgr.isListening)
            verify(mdnsSuccessor, never()).close()
            verify(module, never()).close()
            verify(module, never()).hold()
            verify(unpublishedOldMdns, times(1)).close()

            // 4. Exact-generation failure cleanup for the actual current gen2 still cleans up properly.
            assertTrue("exact-generation failure cleanup for current gen2 must succeed", mgr.retireFailedStart(gen2))
            assertFalse(mgr.isListening)
            verify(mdnsSuccessor, times(1)).close()
            verify(module, times(1)).close()
        } finally {
            mgr.shutDown()
        }
    }

    @Test
    fun `R2-02 delayed idle user Stop does not hold replacement KSW module on newer independent start but still holds own refresh descendant`() {
        var disableAudio = false
        val mgr = newWirelessManager({ CarPlayNativeOptions(disableAudioOutput = disableAudio, fps = 60) })
        try {
            val partsField = CarPlayWirelessManager::class.java.getDeclaredField("parts").apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            val parts = partsField.get(mgr) as StartParts<java.io.Closeable, CarPlayMdnsResponder, java.io.Closeable, StartParts.Runner>

            // Part A: Stale delayed idle User Stop must NOT hold or close replacement module/resources.
            val modOld = javaMock(KswModule::class.java)
            val mdnsOld = javaMock(CarPlayMdnsResponder::class.java)
            val genOld = mgr.installActiveGenerationForTest(
                mdns = mdnsOld,
                module = modOld,
                activeOffer = mgr.currentOfferConfig(),
            )
            val inUserExitA = CountDownLatch(1)
            val allowUserExitA = CountDownLatch(1)
            mgr.onBeforeUserExit = {
                inUserExitA.countDown()
                allowUserExitA.await(3, TimeUnit.SECONDS)
            }

            val staleStopThread = Thread { mgr.stopSession(CarPlayNativeManager.USER_EXIT) }.apply { start() }
            assertTrue(inUserExitA.await(3, TimeUnit.SECONDS))

            // Retire genOld via separate cancellation and admit a genuine independent start with modNew & mdnsNew!
            assertTrue(mgr.stopExecutiveStart(genOld))
            val modNew = javaMock(KswModule::class.java)
            val mdnsNew = javaMock(CarPlayMdnsResponder::class.java)
            val genNew = mgr.installActiveGenerationForTest(
                mdns = mdnsNew,
                module = modNew,
                activeOffer = mgr.currentOfferConfig(),
            )

            // Resume old delayed Stop -> MUST be rejected with ZERO hold/close side effects on modNew/mdnsNew!
            allowUserExitA.countDown()
            staleStopThread.join(3_000)

            verify(modNew, never()).hold()
            verify(modNew, never()).close()
            verify(mdnsNew, never()).close()
            assertEquals("newer independent generation must remain current", genNew, mgr.currentStartGeneration)
            assertTrue("newer independent generation must remain listening", mgr.isListening)
            assertFalse("rejected stale Stop must NOT set stoppedByUser", mgr.stoppedByUser)

            // Part B: Authorized delayed idle User Stop on genNew STILL holds modNew and retires automatic refresh descendant!
            val inUserExitB = CountDownLatch(1)
            val allowUserExitB = CountDownLatch(1)
            val mdnsDescendant = javaMock(CarPlayMdnsResponder::class.java)
            val descendantGenRef = AtomicInteger(-1)
            mgr.onBeforeUserExit = {
                inUserExitB.countDown()
                allowUserExitB.await(3, TimeUnit.SECONDS)
            }
            mgr.onRefreshAdmittedForTest = { newGen ->
                descendantGenRef.set(newGen)
                parts.publishMdns(newGen, mdnsDescendant)
                true
            }

            val authorizedStopThread = Thread { mgr.stopSession(CarPlayNativeManager.USER_EXIT) }.apply { start() }
            assertTrue(inUserExitB.await(3, TimeUnit.SECONDS))

            // Automatic refresh advances genNew -> genDescendant while Stop is paused in onBeforeUserExit.
            disableAudio = true
            mgr.onAudioOrDisplaySettingsChanged()
            assertTrue(descendantGenRef.get() > genNew)

            allowUserExitB.countDown()
            authorizedStopThread.join(3_000)

            verify(modNew, times(1)).hold()
            verify(mdnsDescendant, times(1)).close()
            assertTrue("authorized Stop must set stoppedByUser", mgr.stoppedByUser)
            assertFalse("authorized Stop must retire automatic descendant", mgr.isListening)
        } finally {
            mgr.shutDown()
        }
    }

    // -------------------------------------------------------------------------
    // AVIN-03 & RE-03: Production destroy teardown helper + ActivityState compat
    // -------------------------------------------------------------------------

    @Test
    fun `AVIN-03 RE-03 production destroy teardown settles focus cycle, detaches owned surface, clears entire watchdog queue, and guards SDK 16 or broken ROMs`() {
        val mainLooper = Looper.getMainLooper()
        val shadowLooper = Shadows.shadowOf(mainLooper)

        val decoder = javaMock(VideoDecoder::class.java)
        val commManager = javaMock(CommManager::class.java)
        val stateFlow = MutableStateFlow<CommManager.ConnectionState>(
            CommManager.ConnectionState.Disconnected(isClean = false),
        )
        whenever(commManager.connectionState).thenReturn(stateFlow)
        val cycle = javaMock(CommManager.VideoFocusCycle::class.java)
        whenever(commManager.retakeVideoFocusForKeyframe(cycle)).thenReturn(true)

        val realApp = RuntimeEnvironment.getApplication()
        val app = javaMock(App::class.java, AdditionalAnswers.delegatesTo<Any>(realApp))
        doReturn(app).whenever(app).applicationContext
        val component = mock<AppComponent> {
            on { this.commManager } kDoReturn commManager
            on { this.videoDecoder } kDoReturn decoder
        }
        App::class.java.getDeclaredField("component\$delegate").apply {
            isAccessible = true
            set(app, lazyOf(component))
        }

        val surface1 = javaMock(Surface::class.java)
        val activity = AapProjectionActivity()
        ContextWrapper::class.java.getDeclaredMethod("attachBaseContext", Context::class.java)
            .apply { isAccessible = true }
            .invoke(activity, app)
        val handler = AapProjectionActivity::class.java.getDeclaredField("watchdogHandler")
            .apply { isAccessible = true }.get(activity) as Handler

        fun setField(name: String, value: Any?) {
            AapProjectionActivity::class.java.getDeclaredField(name).apply {
                isAccessible = true
                set(activity, value)
            }
        }
        setField("ownedSurface", surface1)
        setField("videoDecoder\$delegate", lazyOf(decoder))
        setField("focusCycle", cycle)
        setField("focusCycleGainPending", true)

        val focusCycleGainRunnable = AapProjectionActivity::class.java.getDeclaredField("focusCycleGainRunnable")
            .apply { isAccessible = true }.get(activity) as Runnable
        val releaseCoverRunnable = AapProjectionActivity::class.java.getDeclaredField("releaseDecoderAfterCoverRunnable")
            .apply { isAccessible = true }.get(activity) as Runnable
        val exitRunnable = AapProjectionActivity::class.java.getDeclaredField("exitRunnable")
            .apply { isAccessible = true }.get(activity) as Runnable
        val shapeCheckRunnable = AapProjectionActivity::class.java.getDeclaredField("shapeCheckRunnable")
            .apply { isAccessible = true }.get(activity) as Runnable
        val scheduleShapeCheck = AapProjectionActivity::class.java.getDeclaredMethod("scheduleShapeCheck")
            .apply { isAccessible = true }

        // 1. Covered (not destroyed): releaseDecoderAfterCoverRunnable fires after KEEP_DECODER_MS.
        handler.postDelayed(releaseCoverRunnable, DecoderCoverPolicy.KEEP_DECODER_MS)
        shadowLooper.idleFor(DecoderCoverPolicy.KEEP_DECODER_MS + 1_000L, TimeUnit.MILLISECONDS)
        verify(decoder, times(1)).stopIfCurrentSurface(surface1, "activity_stopped")

        // 2. Queue pending focus cycle + cover + exit + shape + USB notice, then call REAL production destroy helper!
        val usbNoticeRan = AtomicBoolean(false)
        handler.postDelayed(focusCycleGainRunnable, 500L)
        handler.postDelayed(releaseCoverRunnable, DecoderCoverPolicy.KEEP_DECODER_MS)
        handler.postDelayed(exitRunnable, 2_000L)
        handler.postDelayed(shapeCheckRunnable, 1_000L)
        handler.postDelayed({ usbNoticeRan.set(true) }, 1_500L)

        activity.tearDownProjectionWatchdogsAndSurfaceForDestroy()

        // Post-destroy producer repost must be ignored!
        scheduleShapeCheck.invoke(activity)

        shadowLooper.idleFor(30_000L, TimeUnit.MILLISECONDS)
        verify(commManager, times(1)).retakeVideoFocusForKeyframe(cycle)
        verify(decoder, times(1)).detachSurfaceIfCurrent(surface1, DecoderStopPolicy.REASON_SURFACE_DESTROYED)
        verify(decoder, times(1)).stopIfCurrentSurface(any(), any()) // still only the 1 pre-destroy cover stop
        assertFalse("queued USB notice must be cleared by production destroy helper", usbNoticeRan.get())
        verify(commManager, never()).disconnect(any(), any(), any(), any(), any(), anyOrNull(), anyOrNull())

        // 3. RE-03 compatibility: API 16 must NEVER invoke Activity.isDestroyed; missing-method ROM falls back cleanly.
        assertFalse(
            "API 16 must bypass isDestroyed and read lifecycle",
            ActivityState.isGone(
                finishing = false,
                sdkInt = 16,
                isDestroyed = { throw AssertionError("must not call Activity.isDestroyed on API 16") },
                lifecycleState = { Lifecycle.State.RESUMED },
            ),
        )
        assertTrue(
            "API 16 DESTROYED lifecycle must report gone",
            ActivityState.isGone(
                finishing = false,
                sdkInt = 16,
                isDestroyed = { throw AssertionError("must not call Activity.isDestroyed on API 16") },
                lifecycleState = { Lifecycle.State.DESTROYED },
            ),
        )
        ActivityState.hasIsDestroyed = true
        assertFalse(
            "missing Activity.isDestroyed NoSuchMethodError must fall back to lifecycle cleanly",
            ActivityState.isGone(
                finishing = false,
                sdkInt = 29,
                isDestroyed = { throw NoSuchMethodError("isDestroyed") },
                lifecycleState = { Lifecycle.State.RESUMED },
            ),
        )
        assertFalse("hasIsDestroyed must latch false after NoSuchMethodError", ActivityState.hasIsDestroyed)
    }

    // -------------------------------------------------------------------------
    // AVIN-04 & AVIN-08: Instance-scoped raise dedup & ProjectionRaiseGate
    // -------------------------------------------------------------------------

    @Test
    fun `AVIN-04 AVIN-08 broadcast receiver uses real instance front evidence, preserves replacement ownership, and skips autoRaise stamp`() {
        val realApp = RuntimeEnvironment.getApplication()
        val app = javaMock(App::class.java, AdditionalAnswers.delegatesTo<Any>(realApp))
        doReturn(app).whenever(app).applicationContext
        val startedIntents = CopyOnWriteArrayList<Intent>()
        doAnswer { inv ->
            startedIntents += inv.getArgument<Intent>(0)
            null
        }.whenever(app).startActivity(any<Intent>())

        val stateFlow = MutableStateFlow<CommManager.ConnectionState>(
            CommManager.ConnectionState.TransportStarted,
        )
        val commManager = mock<CommManager> {
            on { connectionState } kDoReturn stateFlow
        }
        val component = mock<AppComponent> {
            on { this.commManager } kDoReturn commManager
        }
        App::class.java.getDeclaredField("component\$delegate").apply {
            isAccessible = true
            set(app, lazyOf(component))
        }

        fun realProjection(): AapProjectionActivity = AapProjectionActivity().also { act ->
            ContextWrapper::class.java.getDeclaredMethod("attachBaseContext", Context::class.java)
                .apply { isAccessible = true }
                .invoke(act, app)
        }

        val receiver = AapBroadcastReceiver()

        // 1. Real instance: resumed + topResumed -> skips redundant launch AND does NOT stamp lastAutoRaiseAtMs!
        val inst1 = realProjection()
        AapProjectionActivity.isForeground = true
        AapProjectionActivity.registerForegroundInstanceForTest(inst1)
        inst1.onTopResumedActivityChanged(true)
        assertTrue("real isFrontConfirmed() must be true after onTopResumedActivityChanged(true)", inst1.isFrontConfirmed())

        receiver.onReceive(app, ProjectionActivityRequest())
        assertTrue("must skip redundant raise when active instance is front", startedIntents.isEmpty())
        assertEquals(
            "skipped raise must NOT stamp lastAutoRaiseAtMs as OURS",
            ReverseCameraHold.ReturnCause.UNIT,
            ReverseCameraHold.process.returnCause(SystemClock.elapsedRealtime()),
        )

        // 2. Real instance loses top-resumed (API 29 multi-resume unfocused task) -> MUST allow gated raise!
        inst1.onTopResumedActivityChanged(false)
        assertFalse("unfocused non-top-resumed instance must return false", inst1.isFrontConfirmed())
        receiver.onReceive(app, ProjectionActivityRequest())
        assertEquals("unfocused multi-resume projection must launch via gated raise", 1, startedIntents.size)
        assertEquals(AapProjectionActivity::class.java.name, startedIntents[0].component?.className)
        assertTrue((startedIntents[0].flags and Intent.FLAG_ACTIVITY_NEW_TASK) != 0)
        assertTrue(startedIntents[0].getBooleanExtra(AapProjectionActivity.EXTRA_FOCUS, false))
        assertEquals(
            "dispatched raise MUST stamp lastAutoRaiseAtMs as OURS",
            ReverseCameraHold.ReturnCause.OURS,
            ReverseCameraHold.process.returnCause(SystemClock.elapsedRealtime()),
        )

        // 3. Replacement instance ownership: new inst2 takes foreground, then old inst1 runs REAL
        // releaseForegroundOwnershipIfCurrent() (from onPause/onDestroy) -> MUST NOT clear inst2!
        startedIntents.clear()
        resetReverseHoldProcess()
        val inst2 = realProjection()
        AapProjectionActivity.isForeground = true
        AapProjectionActivity.registerForegroundInstanceForTest(inst2)
        inst2.onTopResumedActivityChanged(true)

        inst1.releaseForegroundOwnershipIfCurrent()
        assertTrue("old instance pause/destroy must NOT clear newer instance isForeground", AapProjectionActivity.isForeground)
        assertTrue("newer active instance must remain front for dedup", AapProjectionActivity.isActivelyFrontForRaiseDedup())
        receiver.onReceive(app, ProjectionActivityRequest())
        assertTrue("newer front instance must still skip redundant raise", startedIntents.isEmpty())

        // 4. Finishing instance -> MUST launch!
        val finishingInst = javaMock(AapProjectionActivity::class.java).also {
            doReturn(true).whenever(it).isFinishing
            doReturn(false).whenever(it).isDestroyed
        }
        AapProjectionActivity.registerForegroundInstanceForTest(finishingInst)
        receiver.onReceive(app, ProjectionActivityRequest())
        assertEquals("finishing instance must not suppress legitimate raise", 1, startedIntents.size)

        // 5. Reverse hold active -> MUST suppress launch AND mark projection owed!
        startedIntents.clear()
        val now = SystemClock.elapsedRealtime()
        ReverseCameraHold.process.arm(now, freshMs = 5_000L)
        ReverseCameraHold.process.record(1, now)
        AapProjectionActivity.isForeground = false
        AapProjectionActivity.registerForegroundInstanceForTest(null)
        receiver.onReceive(app, ProjectionActivityRequest())
        assertTrue("reverse hold must suppress launch", startedIntents.isEmpty())
        assertEquals(ReverseCameraHold.Owed.PROJECTION, ReverseCameraHold.process.owed)
        ReverseCameraHold.process.disarm()

        // 6. Foreign cover active -> MUST suppress launch!
        setCoveredBy("AapProjectionActivity")
        receiver.onReceive(app, ProjectionActivityRequest())
        assertTrue("foreign cover must suppress launch", startedIntents.isEmpty())
        setCoveredBy(null)

        // 7. no_ui screenless session -> MUST suppress launch!
        setScreenless(true)
        receiver.onReceive(app, ProjectionActivityRequest())
        assertTrue("screenless no_ui must suppress launch", startedIntents.isEmpty())
    }

    // -------------------------------------------------------------------------
    // AVIN-05: SocketProjectionConnection real loopback + one-shot contract
    // -------------------------------------------------------------------------

    @Test
    fun `AVIN-05 real loopback distinguishes local disconnect INFO from peer reset WARN or ERROR and enforces one-shot connect`() {
        val ctx = RuntimeEnvironment.getApplication()

        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            val client = Socket(InetAddress.getLoopbackAddress(), server.localPort)
            val peer = server.accept()
            try {
                val conn = SocketProjectionConnection(client, ctx, inbound = false)
                val recvResult = AtomicInteger(99)
                val recvStarted = CountDownLatch(1)
                val reader = Thread {
                    recvStarted.countDown()
                    recvResult.set(conn.recvBlocking(ByteArray(16), 16, 5_000, readFully = true))
                }.apply { start() }

                assertTrue(recvStarted.await(2, TimeUnit.SECONDS))
                Thread.sleep(30)
                conn.disconnect()
                reader.join(3_000)

                assertEquals(-1, recvResult.get())
                assertFalse(conn.isConnected)
                assertTrue(logs.any { (prio, msg) -> prio == android.util.Log.INFO && "deliberate disconnect" in msg })
                assertFalse(logs.any { (prio, msg) -> prio == android.util.Log.ERROR && "Socket broken" in msg })
            } finally {
                runCatching { client.close() }
                runCatching { peer.close() }
            }
        }

        logs.clear()
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            val client = Socket(InetAddress.getLoopbackAddress(), server.localPort)
            val peer = server.accept()
            try {
                val conn = SocketProjectionConnection(client, ctx, inbound = false)
                peer.setSoLinger(true, 0)
                peer.close()
                val res = conn.recvBlocking(ByteArray(16), 16, 2_000, readFully = true)
                assertEquals(-1, res)
                assertFalse(conn.isConnected)
                assertTrue(logs.any { (prio, msg) -> prio == android.util.Log.ERROR && "Socket broken" in msg })
            } finally {
                runCatching { client.close() }
                runCatching { peer.close() }
            }
        }

        logs.clear()
        val conn3 = SocketProjectionConnection("127.0.0.1", 5288, ctx)
        val handleBroken = SocketProjectionConnection::class.java
            .getDeclaredMethod("handleBrokenTransport", SocketException::class.java)
            .apply { isAccessible = true }
        conn3.disconnect()
        handleBroken.invoke(conn3, SocketException("Connection reset"))
        assertTrue(logs.any { (prio, msg) -> prio == android.util.Log.WARN && "possible peer reset" in msg })
        assertFalse(logs.any { (prio, msg) -> prio == android.util.Log.INFO && "deliberate disconnect" in msg })

        val unopened = SocketProjectionConnection("127.0.0.1", 5288, ctx)
        unopened.disconnect()
        assertFalse("one-shot connection must reject connect() after disconnect()", runBlocking { unopened.connect() })
    }

    // -------------------------------------------------------------------------
    // AVIN-07 & AVIN-09: FPS policy false/false fallback & ZjSharedStream.Lease cleanup
    // -------------------------------------------------------------------------

    @Test
    fun `AVIN-07 CarPlayFpsPolicy steps down to conservative best-effort 30fps with explicit reason when both 60 and 30 report false`() {
        val bothFalse = CarPlayFpsPolicy.decide(60, sustainsRequestedFps = false, sustainsCapFps = false)
        assertEquals(30, bothFalse.fps)
        assertEquals(CarPlayFpsPolicy.Reason.CAPPED_BEST_EFFORT_UNPROVEN_30, bothFalse.reason)

        val sustains30 = CarPlayFpsPolicy.decide(60, sustainsRequestedFps = false, sustainsCapFps = true)
        assertEquals(30, sustains30.fps)
        assertEquals(CarPlayFpsPolicy.Reason.CAPPED_SUSTAINS_30, sustains30.reason)

        val unknown = CarPlayFpsPolicy.decide(60, sustainsRequestedFps = null, sustainsCapFps = null)
        assertEquals(60, unknown.fps)
        assertEquals(CarPlayFpsPolicy.Reason.CAPABILITY_UNKNOWN, unknown.reason)
    }

    @Test
    fun `AVIN-09 ZjSharedStream Lease does not expose unguarded clearBuffered`() {
        val leaseMethods = ZjSharedStream.Lease::class.java.declaredMethods.map { it.name }
        assertFalse("ZjSharedStream.Lease must not have unguarded duplicate clearBuffered()", "clearBuffered" in leaseMethods)
        val stream = ZjSharedStream(ByteArrayInputStream(ByteArray(0)), ByteArrayOutputStream(), drains = false, shut = {})
        try {
            stream.clearBuffered()
        } finally {
            stream.close()
        }
    }

    private fun buildMdnsQuery(name: String): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0, 0, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0))
        out.write(CarPlayMdnsResponder.encodeName(name))
        out.write(byteArrayOf(0, 12, 0, 1))
        return out.toByteArray()
    }

    private fun buildPhoneCtrlResponse(): ByteArray {
        val out = ByteArrayOutputStream()
        // Header: ID=0, Flags=0x8400, QD=0, AN=2, NS=0, AR=0
        out.write(byteArrayOf(0, 0, 0x84.toByte(), 0, 0, 0, 0, 2, 0, 0, 0, 0))
        val srvName = "iPhone._carplay-ctrl._tcp.local"
        val phoneHost = "iPhone.local"
        val srvRdata = ByteArrayOutputStream().apply {
            write(byteArrayOf(0, 0, 0, 0, (49152 ushr 8).toByte(), (49152 and 0xff).toByte()))
            write(CarPlayMdnsResponder.encodeName(phoneHost))
        }.toByteArray()
        writeRr(out, srvName, 33, srvRdata)
        writeRr(out, phoneHost, 1, byteArrayOf(192.toByte(), 168.toByte(), 49, 42))
        return out.toByteArray()
    }

    private fun writeRr(out: ByteArrayOutputStream, name: String, type: Int, rdata: ByteArray) {
        out.write(CarPlayMdnsResponder.encodeName(name))
        out.write(byteArrayOf((type ushr 8).toByte(), (type and 0xff).toByte(), 0, 1, 0, 0, 0, 120))
        out.write(byteArrayOf((rdata.size ushr 8).toByte(), (rdata.size and 0xff).toByte()))
        out.write(rdata)
    }

    private fun isMdnsResponse(bytes: ByteArray): Boolean {
        if (bytes.size < 12) return false
        val flags = ((bytes[2].toInt() and 0xff) shl 8) or (bytes[3].toInt() and 0xff)
        return (flags and 0x8000) != 0
    }

    private fun isTtlZeroAnnouncement(bytes: ByteArray): Boolean {
        if (!isMdnsResponse(bytes) || bytes.size < 24) return false
        val (_, afterName) = CarPlayMdnsResponder.decodeName(bytes, 12)
        if (afterName < 0 || afterName + 8 > bytes.size) return false
        val ttl = ((bytes[afterName + 4].toInt() and 0xff) shl 24) or
            ((bytes[afterName + 5].toInt() and 0xff) shl 16) or
            ((bytes[afterName + 6].toInt() and 0xff) shl 8) or
            (bytes[afterName + 7].toInt() and 0xff)
        return ttl == 0
    }
}
