// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.connection.carplaynative.ksw

import android.app.Application
import com.andrerinas.openheadunit.connection.wifi.modes.nativeaa.NativeAaHandshakeManager
import com.andrerinas.openheadunit.connection.wifi.modes.nativeaa.zjsocket.ZjSocketCarrier
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.ArrayDeque
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Hardening verification tests for H-01 (pre-lease ZJ Executive admission gating without socket
 * churn or talking-phone force-close) and H-03 (serialized `/dev/goc_serial` AT writes with
 * minimum command gap and `STOP_CONTACTS` suppression during BT daemon startup).
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [29])
class ZjExecutiveAdmissionTest {

    private class FakeControl : ZjControlPort {
        val incoming = ArrayDeque<ByteArray>()
        val sent = StringBuilder()
        var closed = false
        override fun read(timeoutMs: Int): ByteArray = incoming.poll() ?: ByteArray(0)
        override fun write(bytes: ByteArray): Boolean {
            sent.append(String(bytes))
            return true
        }
        override fun close() { closed = true }
        fun say(text: String) { incoming.add(text.toByteArray()) }
    }

    private class FakeSocket {
        private val fromPhone = LinkedBlockingQueue<ByteArray>()
        val toPhone = ByteArrayOutputStream()
        @Volatile var closed = false
        val stream = ZjSharedStream(object : InputStream() {
            override fun read() = throw UnsupportedOperationException()
            override fun read(b: ByteArray, off: Int, len: Int): Int =
                fromPhone.take().let { ByteArrayInputStream(it).read(b, off, len) }
        }, toPhone) {
            closed = true
            hangUp()
        }

        fun talk() {
            val before = stream.received
            fromPhone.add(byteArrayOf(0x08))
            val until = System.nanoTime() + 2_000_000_000L
            while (stream.received == before && System.nanoTime() < until) Thread.sleep(1)
        }

        fun talkBurst(bytes: ByteArray) {
            val target = stream.received + bytes.size
            fromPhone.add(bytes)
            val until = System.nanoTime() + 2_000_000_000L
            while (stream.received < target && System.nanoTime() < until) Thread.sleep(1)
        }

        fun hangUp() { fromPhone.add(ByteArray(0)) }
    }

    @Test
    fun `H-01 ZjModuleRouter keeps socket open and leases AA on next 50ms tick when admission opens`() {
        val controls = ArrayList<FakeControl>()
        val sockets = ArrayList<FakeSocket>()
        val aaLeases = ArrayList<ZjSharedStream.Lease>()
        var aaAdmitted = false
        var now = 100_000L
        val android = "BA9876543210"
        val router = ZjModuleRouter(
            openControl = { FakeControl().also { controls += it } },
            openData = { FakeSocket().also { sockets += it }.stream },
            mayArm = { true },
            carPlayWanted = { true },
            onAndroidAuto = { aaLeases += it },
            onCarPlay = { _, _ -> },
            log = {},
            androidAutoWanted = { aaAdmitted },
        )
        try {
            // Let control finish draining and arm the data socket.
            repeat(60) { router.step(now); now += 50 }
            assertEquals("openData must be called once", 1, sockets.size)
            val socket = sockets.single()

            // Android phone connects while Executive admission is false (e.g. Manual Hold).
            controls.last().say("IS00${android}IE\r\n")
            // Drive 30 seconds of a talking phone sending bytes every second.
            val end = now + 30_000L
            while (now < end) {
                socket.talk()
                repeat(20) {
                    router.step(now)
                    now += 50
                }
            }

            assertEquals("openData must still be called only once across 30s", 1, sockets.size)
            assertFalse("data socket must NEVER be closed or disarmed under a talking phone", socket.closed)
            assertTrue("no AA lease may be issued while admission is false", aaLeases.isEmpty())
            assertEquals("BA:98:76:54:32:10", router.androidAddress)
            assertTrue("androidConnected stays true for Bluetooth-ready cue", router.androidConnected)

            // User taps the driver tile -> admission flips true -> leased on the VERY NEXT 50 ms step!
            aaAdmitted = true
            router.step(now)
            assertEquals("AA must receive a fresh lease on the very next 50ms tick", 1, aaLeases.size)
            assertTrue("issued lease must be active", aaLeases.single().active)
            assertFalse("socket stayed open across admission transition", socket.closed)
        } finally {
            aaLeases.forEach { it.close() }
            router.close()
            sockets.forEach { it.hangUp() }
        }
    }

    @Test
    fun `H-01 ZjSocketCarrier does not dial socket or report phone evidence while mayAdmitBeforeDial is false`() = runBlocking {
        val tempSocket = File.createTempFile("zj-exec-test-", ".sock").apply { deleteOnExit() }
        try {
            val running = AtomicBoolean(true)
            val serveCalls = AtomicInteger(0)
            val evidenceCalls = AtomicInteger(0)
            val gateChecks = AtomicInteger(0)
            val carrier = ZjSocketCarrier(
                socketPath = tempSocket.absolutePath,
                serve = { serveCalls.incrementAndGet() },
                isRunning = { running.get() },
                isSessionConnected = { false },
                isHandshakeInFlight = { false },
                isSettling = { false },
                mayServeHandshake = { true },
                onPhoneEvidence = { evidenceCalls.incrementAndGet() },
                servedRefusals = { 0 },
                mayAdmitBeforeDial = {
                    gateChecks.incrementAndGet()
                    false
                },
            )
            val job = launch { carrier.run() }
            delay(400L)
            assertTrue("carrier should consult mayAdmitBeforeDial before dialing", gateChecks.get() > 0)
            assertEquals("carrier must not invoke serve while gate is false", 0, serveCalls.get())
            assertEquals("carrier must not report phone evidence while gate is false", 0, evidenceCalls.get())
            assertTrue("KswModule.androidAutoAdmitted must reflect carrier predicate", KswModule.androidAutoAdmitted?.invoke(null) == false)
            running.set(false)
            carrier.close()
            job.cancelAndJoin()
            assertEquals("carrierStopped must clear androidAutoAdmitted", null, KswModule.androidAutoAdmitted)
        } finally {
            tempSocket.delete()
        }
    }

    @Test
    fun `H-03 KswBluetoothLine serializes concurrent writes respects minimum gap and skips STOP_CONTACTS while starting`() {
        val origWriter = KswBluetoothLine.writer
        val origClock = KswBluetoothLine.clockMs
        val origSleep = KswBluetoothLine.sleepMs
        val origStarting = KswBluetoothLine.startingCheck
        KswBluetoothLine.resetForTest()
        try {
            val activeWriters = AtomicInteger(0)
            val maxConcurrentWriters = AtomicInteger(0)
            val writes = java.util.Collections.synchronizedList(ArrayList<String>())
            val slept = java.util.Collections.synchronizedList(ArrayList<Long>())
            val fakeClock = AtomicLong(1_000L)
            var isStarting = true

            KswBluetoothLine.startingCheck = { isStarting }
            KswBluetoothLine.clockMs = { fakeClock.get() }
            KswBluetoothLine.sleepMs = { ms ->
                slept += ms
                fakeClock.addAndGet(ms)
            }
            KswBluetoothLine.writer = { _, bytes ->
                val depth = activeWriters.incrementAndGet()
                maxConcurrentWriters.accumulateAndGet(depth) { cur, next -> maxOf(cur, next) }
                try {
                    Thread.sleep(10L)
                    writes += String(bytes)
                } finally {
                    activeWriters.decrementAndGet()
                }
                true
            }

            // STOP_CONTACTS is skipped while BT daemon is starting.
            assertFalse(KswBluetoothLine.send(KswBluetoothLine.STOP_CONTACTS))
            assertTrue("no write may reach serial port while starting", writes.isEmpty())

            // Once up, two concurrent threads must serialize with MIN_COMMAND_GAP_MS spacing.
            isStarting = false
            val ready = CountDownLatch(2)
            val start = CountDownLatch(1)
            val workerFailure = AtomicReference<Throwable?>(null)
            fun recordWorkerFailure(t: Throwable) {
                workerFailure.compareAndSet(null, t)
            }
            val t1 = Thread({
                try {
                    ready.countDown()
                    assertTrue("worker t1 start latch timed out", start.await(2, TimeUnit.SECONDS))
                    assertTrue(KswBluetoothLine.send(KswBluetoothLine.RELEASE_MEDIA + "021122334455"))
                } catch (t: Throwable) {
                    recordWorkerFailure(t)
                }
            }, "ksw-serial-test-1")
            val t2 = Thread({
                try {
                    ready.countDown()
                    assertTrue("worker t2 start latch timed out", start.await(2, TimeUnit.SECONDS))
                    assertTrue(KswBluetoothLine.send(KswBluetoothLine.CALL_PHONE + "02AABBCCDDEE"))
                } catch (t: Throwable) {
                    recordWorkerFailure(t)
                }
            }, "ksw-serial-test-2")
            try {
                t1.start(); t2.start()
                assertTrue("workers failed to reach ready barrier", ready.await(2, TimeUnit.SECONDS))
                start.countDown()
            } finally {
                // Always release and join worker threads BEFORE restoring global writer hooks (R4-14).
                start.countDown()
                t1.join(2_000L)
                t2.join(2_000L)
            }
            assertFalse("worker t1 must finish before restoring global hooks", t1.isAlive)
            assertFalse("worker t2 must finish before restoring global hooks", t2.isAlive)
            workerFailure.get()?.let { throw AssertionError("Serial concurrency worker failed", it) }

            assertEquals("writes must never overlap concurrently", 1, maxConcurrentWriters.get())
            assertEquals(2, writes.size)
            assertTrue("both full AT lines must be intact", writes.contains("AT#DA021122334455\r\n"))
            assertTrue("both full AT lines must be intact", writes.contains("AT#CC02AABBCCDDEE\r\n"))
            assertTrue("second write must wait at least MIN_COMMAND_GAP_MS", slept.any { it == KswBluetoothLine.MIN_COMMAND_GAP_MS })
        } finally {
            KswBluetoothLine.writer = origWriter
            KswBluetoothLine.clockMs = origClock
            KswBluetoothLine.sleepMs = origSleep
            KswBluetoothLine.startingCheck = origStarting
            KswBluetoothLine.resetForTest()
        }
    }

    @Test
    fun `R3-04 KswBluetoothLine enforces minimum command gap even when monotonic clock is negative`() {
        val origWriter = KswBluetoothLine.writer
        val origClock = KswBluetoothLine.clockMs
        val origSleep = KswBluetoothLine.sleepMs
        val origStarting = KswBluetoothLine.startingCheck
        KswBluetoothLine.resetForTest()
        try {
            val fakeClock = AtomicLong(-5_000L)
            val slept = ArrayList<Long>()
            val writes = ArrayList<String>()

            KswBluetoothLine.startingCheck = { false }
            KswBluetoothLine.clockMs = { fakeClock.get() }
            KswBluetoothLine.sleepMs = { ms ->
                slept += ms
                fakeClock.addAndGet(ms)
            }
            KswBluetoothLine.writer = { _, bytes ->
                writes += String(bytes)
                true
            }

            assertTrue(KswBluetoothLine.send(KswBluetoothLine.RELEASE_MEDIA + "021122334455"))
            // Only 5 ms elapsed on a negative monotonic clock -> must still sleep 20 ms!
            fakeClock.addAndGet(5L)
            assertTrue(KswBluetoothLine.send(KswBluetoothLine.RELEASE_CALLS + "021122334455"))

            assertEquals(2, writes.size)
            assertEquals(listOf(KswBluetoothLine.MIN_COMMAND_GAP_MS - 5L), slept)
        } finally {
            KswBluetoothLine.writer = origWriter
            KswBluetoothLine.clockMs = origClock
            KswBluetoothLine.sleepMs = origSleep
            KswBluetoothLine.startingCheck = origStarting
            KswBluetoothLine.resetForTest()
        }
    }

    @Test
    fun `R3-01 shouldServeZjHandshake forwards null MAC and shared control line flag to zjExecutiveAdmissionGate`() {
        var seenMac: String? = "unset"
        var seenShared: Boolean? = null
        val allowed = NativeAaHandshakeManager.shouldServeZjHandshake(
            moduleAndroidMac = "   ",
            hasSharedControlLine = true,
            zjExecutiveAdmissionGate = { mac, shared ->
                seenMac = mac
                seenShared = shared
                true
            },
            executiveAdmissionGate = { false },
        )
        assertTrue("zjExecutiveAdmissionGate takes precedence over strict RFCOMM gate for opaque ZJ", allowed)
        assertEquals(null, seenMac)
        assertEquals(true, seenShared)

        assertTrue(
            "Executive OFF (both gates null) always allows ZJ handshake",
            NativeAaHandshakeManager.shouldServeZjHandshake(null, false, null, null),
        )
    }

    @Test
    fun `R4-01 real KswModule passes exact observed MAC and immutable offer across pause before snapshot publication`() = runBlocking {
        val targetBare = "AABBCCDDEE01"
        val targetCanon = "AA:BB:CC:DD:EE:01"
        val wrongBare = "BA9876543210"
        val wrongCanon = "BA:98:76:54:32:10"

        val lines = LinkedBlockingQueue<String>()
        val sockets = CopyOnWriteArrayList<FakeSocket>()
        val time = AtomicLong(100_000L)
        val servedPeers = CopyOnWriteArrayList<String?>()
        val seenAdmissionMacs = CopyOnWriteArrayList<String?>()
        val pausedBeforeSnapshot = CountDownLatch(1)
        val releaseSnapshot = CountDownLatch(1)
        val armPauseOnNextOffer = AtomicBoolean(false)
        val servedTarget = CountDownLatch(1)
        val releaseServed = CountDownLatch(1)
        val running = AtomicBoolean(true)

        // Mimics ExecutiveLauncherController.allowsOpaqueZjArrival with an active AA attempt for targetCanon:
        // null MAC passes (opaque attempt), exact targetCanon passes, any other non-null MAC is REFUSED!
        val admitTarget: (String?, Boolean) -> Boolean = { observedMac, _ ->
            seenAdmissionMacs += observedMac
            observedMac == null || observedMac.equals(targetCanon, ignoreCase = true)
        }

        val module = KswModule(
            openControl = {
                object : ZjControlPort {
                    override fun read(timeoutMs: Int): ByteArray =
                        lines.poll(2, TimeUnit.MILLISECONDS)?.toByteArray() ?: ByteArray(0)
                    override fun write(bytes: ByteArray): Boolean = true
                    override fun close() = Unit
                }
            },
            openData = { FakeSocket().also { sockets += it }.stream },
            busy = { false },
            onCarPlay = {},
            log = {},
            clock = time::get,
        )
        val carrier = ZjSocketCarrier(
            serve = { link ->
                val observed = (link as? ZjLeaseHandshakeLink)?.observedModuleMac
                servedPeers += observed
                if (observed == targetCanon) servedTarget.countDown()
                // Hold the active lease open until the test verifies snapshot publication too.
                val holdDeadline = System.nanoTime() + 5_000_000_000L
                while (releaseServed.count > 0L && running.get() && System.nanoTime() < holdDeadline) {
                    delay(10L)
                }
            },
            isRunning = { running.get() },
            isSessionConnected = { false },
            isHandshakeInFlight = { false },
            isSettling = { false },
            mayServeHandshake = { true },
            onPhoneEvidence = {},
            servedRefusals = { 0 },
            mayAdmitForRoute = admitTarget,
        )
        val carrierJob = launch(Dispatchers.IO) { carrier.run() }
        try {
            // Wait for carrier to register androidAuto callbacks on KswModule.
            val regDeadline = System.nanoTime() + 5_000_000_000L
            while (KswModule.androidAuto == null && System.nanoTime() < regDeadline) delay(5L)
            assertNotNull("carrier must register KswModule.androidAuto", KswModule.androidAuto)

            module.ready()
            val armDeadline = System.nanoTime() + 5_000_000_000L
            while (!module.socketOpened && System.nanoTime() < armDeadline) delay(5L)
            assertTrue("KswModule must open data socket once ready", module.socketOpened)
            assertEquals(1, sockets.size)

            // 1) Wrong Android phone connects while KswModule.activeAndroidAddress is STILL null.
            lines.add("IS00${wrongBare}IE\r\n")
            val wrongDeadline = System.nanoTime() + 5_000_000_000L
            while (KswModule.activeAndroidAddress != wrongCanon && System.nanoTime() < wrongDeadline) {
                delay(5L)
            }
            assertEquals("activeAndroidAddress must publish wrong phone", wrongCanon, KswModule.activeAndroidAddress)
            // Keep wrong phone talking for a moment; zero WPP must ever start for wrong phone!
            sockets.single().talk()
            delay(250L)
            assertTrue("ZERO wrong-peer WPP may start for incorrect IS00: $servedPeers", servedPeers.isEmpty())
            assertTrue("router must pass exact wrong MAC into admission", seenAdmissionMacs.contains(wrongCanon))
            assertFalse("data socket must stay open under wrong phone", sockets.single().closed)
            assertEquals("no socket churn under wrong phone", 1, sockets.size)

            // 2) Correct Android phone connects WITHOUT DT; pause module thread RIGHT BETWEEN
            //    onAndroidAutoOffered and snapshot publication (Scheduling Order 1: carrier polls
            //    while global activeAndroidAddress is STILL stale wrongCanon!).
            module.onBeforeSnapshotPublishForTest = {
                if (armPauseOnNextOffer.get() && KswModule.activeAndroidAddress == wrongCanon &&
                    seenAdmissionMacs.contains(targetCanon)
                ) {
                    armPauseOnNextOffer.set(false)
                    pausedBeforeSnapshot.countDown()
                    releaseSnapshot.await(5, TimeUnit.SECONDS)
                }
            }
            armPauseOnNextOffer.set(true)
            lines.add("IS00${targetBare}IE\r\n")
            assertTrue("module must pause before publishing new snapshot", pausedBeforeSnapshot.await(5, TimeUnit.SECONDS))

            // Verify global snapshot is STILL stale (wrongCanon) while carrier claims the immutable offer!
            assertEquals(wrongCanon, KswModule.activeAndroidAddress)
            assertTrue(
                "carrier must claim immutable LeaseOffer for targetCanon even before snapshot publication",
                servedTarget.await(5, TimeUnit.SECONDS),
            )
            assertEquals(listOf<String?>(targetCanon), servedPeers.toList())

            // Release snapshot publication and confirm snapshot + sessionPhone converge cleanly.
            releaseSnapshot.countDown()
            val snapDeadline = System.nanoTime() + 5_000_000_000L
            while ((KswModule.activeAndroidAddress != targetCanon || KswModule.sessionPhone(carPlay = false) != targetCanon) &&
                System.nanoTime() < snapDeadline
            ) {
                delay(5L)
            }
            assertEquals(targetCanon, KswModule.activeAndroidAddress)
            assertEquals(targetCanon, KswModule.sessionPhone(carPlay = false))
            assertEquals("no socket churn across wrong -> right IS00 without DT", 1, sockets.size)
        } finally {
            releaseSnapshot.countDown()
            releaseServed.countDown()
            module.onBeforeSnapshotPublishForTest = null
            running.set(false)
            carrier.close()
            carrierJob.cancelAndJoin()
            module.close()
            sockets.forEach { it.hangUp() }
            val goneDeadline = System.nanoTime() + 5_000_000_000L
            while (!module.gone && System.nanoTime() < goneDeadline) Thread.sleep(5L)
            KswModule.androidAuto = null
            KswModule.androidAutoLive = null
            KswModule.androidAutoAdmitted = null
        }
    }

    @Test
    fun `R4-01 denied claim-time offer retires cleanly without closing talking socket or blocking pump and allows next IS00`() = runBlocking {
        val phoneABare = "AABBCCDDEE11"
        val phoneACanon = "AA:BB:CC:DD:EE:11"
        val phoneBBare = "AABBCCDDEE22"
        val phoneBCanon = "AA:BB:CC:DD:EE:22"

        val lines = LinkedBlockingQueue<String>()
        val sockets = CopyOnWriteArrayList<FakeSocket>()
        val time = AtomicLong(100_000L)
        val allowAtRouter = AtomicReference<String?>(phoneACanon)
        val allowAtClaim = AtomicReference<String?>(phoneBCanon)

        KswModule.carrierStarted(
            holds = { false },
            live = { false },
            admitted = { mac -> mac != null && mac.equals(allowAtRouter.get(), ignoreCase = true) },
        )
        val module = KswModule(
            openControl = {
                object : ZjControlPort {
                    override fun read(timeoutMs: Int): ByteArray =
                        lines.poll(2, TimeUnit.MILLISECONDS)?.toByteArray() ?: ByteArray(0)
                    override fun write(bytes: ByteArray): Boolean = true
                    override fun close() = Unit
                }
            },
            openData = { FakeSocket().also { sockets += it }.stream },
            busy = { false },
            onCarPlay = {},
            log = {},
            clock = time::get,
        )
        try {
            module.ready()
            val armDeadline = System.nanoTime() + 5_000_000_000L
            while (!module.socketOpened && System.nanoTime() < armDeadline) delay(5L)
            val socket = sockets.single()

            // Scheduling Order 2: phone A is offered and snapshot publishes BEFORE carrier polls.
            lines.add("IS00${phoneABare}IE\r\n")
            val pubDeadline = System.nanoTime() + 5_000_000_000L
            while (KswModule.sessionPhone(carPlay = false) != phoneACanon && System.nanoTime() < pubDeadline) {
                delay(5L)
            }
            assertEquals(phoneACanon, KswModule.activeAndroidAddress)
            assertEquals(phoneACanon, KswModule.sessionPhone(carPlay = false))

            // Flood >64KB (80KB) while the offer is still unclaimed to prove ZjSharedStream.pump never deadlocks!
            val beforeRx = socket.stream.received
            val chunk = ByteArray(4096) { 0x5A }
            repeat(20) { socket.talkBurst(chunk) }
            assertTrue("pump must absorb >64KB without blocking while offer is unclaimed", socket.stream.received >= beforeRx + 80 * 1024L)

            // Policy switches to phone B right before claim: claim revalidation denies phone A's offer!
            allowAtRouter.set(phoneBCanon)
            val denied = module.takeAndroidAutoOffer { offer ->
                offer.observedMac.equals(allowAtClaim.get(), ignoreCase = true)
            }
            assertNull("claim-time revalidation must reject stale phone A offer", denied)

            // Wait for router to retire the discarded offer cleanly without closing the talking socket.
            val retireDeadline = System.nanoTime() + 5_000_000_000L
            while (KswModule.sessionPhone(carPlay = false) != null && System.nanoTime() < retireDeadline) {
                socket.talk()
                delay(10L)
            }
            assertNull("discarded offer must clear sessionPhone", KswModule.sessionPhone(carPlay = false))
            assertFalse("retiring denied offer must NOT close talking data socket", socket.closed)
            assertEquals(1, sockets.size)

            // Subsequent correct IS00 for phone B arrives WITHOUT DT -> immediately gets fresh active lease!
            lines.add("IS00${phoneBBare}IE\r\n")
            var claimedB: KswModule.LeaseOffer? = null
            val bDeadline = System.nanoTime() + 5_000_000_000L
            while (claimedB == null && System.nanoTime() < bDeadline) {
                claimedB = module.takeAndroidAutoOffer { offer ->
                    offer.observedMac.equals(phoneBCanon, ignoreCase = true)
                }
                if (claimedB == null) delay(10L)
            }
            assertNotNull("phone B must receive a fresh lease without DT", claimedB)
            assertEquals(phoneBCanon, claimedB!!.observedMac)
            assertTrue("phone B lease must be active", claimedB.active)
            assertFalse("data socket stayed open throughout", socket.closed)
            assertEquals(1, sockets.size)
            claimedB.lease.close()
        } finally {
            module.close()
            sockets.forEach { it.hangUp() }
            val goneDeadline = System.nanoTime() + 5_000_000_000L
            while (!module.gone && System.nanoTime() < goneDeadline) Thread.sleep(5L)
            KswModule.androidAuto = null
            KswModule.androidAutoLive = null
            KswModule.androidAutoAdmitted = null
        }
    }

    @Test
    fun `R4-08 unadmitted talking iPhone in MANUAL, active call, and unknown call has zero lease churn, zero close, and strict AA fence`() {
        val iphoneBare = "0123456789AB"
        val iphoneCanon = "01:23:45:67:89:AB"

        for (scenario in listOf("IDLE_MANUAL", "ACTIVE_CALL", "UNKNOWN_CALL")) {
            val controls = ArrayList<FakeControl>()
            val sockets = ArrayList<FakeSocket>()
            val aaLeases = ArrayList<ZjSharedStream.Lease>()
            val cpLeases = ArrayList<Pair<ZjSharedStream.Lease, String>>()
            val seenCpMacs = ArrayList<String?>()
            var authorizedTap = false
            var activeCallState: Boolean? = when (scenario) {
                "ACTIVE_CALL" -> true
                "UNKNOWN_CALL" -> null
                else -> false
            }
            var now = 100_000L

            val router = ZjModuleRouter(
                openControl = { FakeControl().also { controls += it } },
                openData = { FakeSocket().also { sockets += it }.stream },
                mayArm = { true },
                carPlayWanted = { observedMac ->
                    seenCpMacs += observedMac
                    // Denied in idle MANUAL, active call (true), and unknown call (null); allowed only once
                    // call is known clear (false) and user authorizes the observed iPhone MAC.
                    activeCallState == false && authorizedTap && observedMac == iphoneCanon
                },
                onAndroidAuto = { aaLeases += it },
                onCarPlay = { lease, address -> cpLeases += lease to address },
                log = {},
                // Keep AA enabled to prove the strict routing fence prevents any AA leak onto the iPhone!
                androidAutoWanted = { true },
            )
            try {
                // Drain control and let AA_FALLBACK_MS elapse so a guessing AA lease is active BEFORE iPhone arrives.
                val armEnd = now + ZjModuleRouter.AA_FALLBACK_MS + 1_000L
                while (now < armEnd) {
                    router.step(now)
                    now += 50
                }
                assertEquals("$scenario: single data socket opened", 1, sockets.size)
                assertEquals("$scenario: speculative AA lease existed before iPhone", 1, aaLeases.size)
                assertTrue(aaLeases.single().active)

                // Unadmitted iPhone connects!
                controls.last().say("IS10${iphoneBare}IE\r\n")
                router.step(now); now += 50

                // Strict routing fence: guessing AA lease MUST be immediately retired and cannot write to iPhone!
                assertFalse("$scenario: guessing AA lease must be revoked immediately on iPhone arrival", aaLeases.single().active)
                var sendFailed = false
                try {
                    aaLeases.single().send(byteArrayOf(0x01))
                } catch (_: IOException) {
                    sendFailed = true
                }
                assertTrue("$scenario: revoked AA lease must reject writes to iPhone", sendFailed)
                assertEquals("$scenario: zero CP lease while unadmitted", 0, cpLeases.size)
                assertTrue("$scenario: exact observed iPhone MAC passed to carPlayWanted", seenCpMacs.contains(iphoneCanon))

                // Continuous fake iPhone traffic for 35 seconds (> 3x LET_GO_MAX_MS).
                val socket = sockets.single()
                val end = now + 35_000L
                while (now < end) {
                    socket.talk()
                    repeat(20) {
                        router.step(now)
                        now += 50
                    }
                }
                assertEquals("$scenario: zero CP lease churn over 35s", 0, cpLeases.size)
                assertEquals("$scenario: zero additional AA leases leaked over 35s", 1, aaLeases.size)
                assertEquals("$scenario: zero socket reopen over 35s", 1, sockets.size)
                assertFalse("$scenario: talking iPhone socket must NEVER be disarmed or force-closed", socket.closed)
                assertTrue("$scenario: iphoneConnected remains true", router.iphoneConnected)
                assertEquals("$scenario: activeIphoneAddress remains accurate", iphoneCanon, router.activeIphoneAddress)

                // Call clears and user taps the iPhone tile -> authorized CP lease on VERY NEXT 50ms tick!
                activeCallState = false
                authorizedTap = true
                router.step(now)
                assertEquals("$scenario: CP must receive lease on next tick once authorized", 1, cpLeases.size)
                assertEquals(iphoneCanon, cpLeases.single().second)
                assertTrue("$scenario: authorized CP lease must be active", cpLeases.single().first.active)
                assertEquals("$scenario: socket stayed open across authorization", 1, sockets.size)
                assertFalse("$scenario: socket stayed open without close", socket.closed)
            } finally {
                aaLeases.forEach { it.close() }
                cpLeases.forEach { it.first.close() }
                router.close()
                sockets.forEach { it.hangUp() }
            }
        }
    }

    @Test
    fun `R4-08 KswModule setCarPlayAdmitted gates real KswModule pre-lease without socket churn`() {
        val iphoneBare = "0123456789AB"
        val iphoneCanon = "01:23:45:67:89:AB"
        val lines = LinkedBlockingQueue<String>()
        val sockets = CopyOnWriteArrayList<FakeSocket>()
        val cpLeases = CopyOnWriteArrayList<ZjSharedStream.Lease>()
        val time = AtomicLong(100_000L)
        val allowCp = AtomicBoolean(false)
        val seenMacs = CopyOnWriteArrayList<String?>()
        val gate: (String?) -> Boolean = { mac ->
            seenMacs += mac
            allowCp.get() && mac == iphoneCanon
        }
        KswModule.setCarPlayAdmitted(gate)
        val module = KswModule(
            openControl = {
                object : ZjControlPort {
                    override fun read(timeoutMs: Int): ByteArray =
                        lines.poll(2, TimeUnit.MILLISECONDS)?.toByteArray() ?: ByteArray(0)
                    override fun write(bytes: ByteArray): Boolean = true
                    override fun close() = Unit
                }
            },
            openData = { FakeSocket().also { sockets += it }.stream },
            busy = { false },
            onCarPlay = { cpLeases += it },
            log = {},
            clock = time::get,
        )
        try {
            module.ready()
            val armDeadline = System.nanoTime() + 5_000_000_000L
            while (!module.socketOpened && System.nanoTime() < armDeadline) Thread.sleep(5L)
            lines.add("IS10${iphoneBare}IE\r\n")
            val seenDeadline = System.nanoTime() + 5_000_000_000L
            while (KswModule.activeIphoneAddress != iphoneCanon && System.nanoTime() < seenDeadline) Thread.sleep(5L)
            sockets.single().talk()
            time.addAndGet(35_000L)
            Thread.sleep(150L)
            assertTrue("exact iPhone MAC must reach KswModule.carPlayAdmitted", seenMacs.contains(iphoneCanon))
            assertTrue("zero CP lease while carPlayAdmitted is false", cpLeases.isEmpty())
            assertFalse("data socket stayed open", sockets.single().closed)
            assertEquals(1, sockets.size)

            allowCp.set(true)
            val leaseDeadline = System.nanoTime() + 5_000_000_000L
            while (cpLeases.isEmpty() && System.nanoTime() < leaseDeadline) Thread.sleep(5L)
            assertEquals(1, cpLeases.size)
            assertTrue(cpLeases.single().active)
            assertEquals(1, sockets.size)
        } finally {
            cpLeases.forEach { it.close() }
            module.close()
            sockets.forEach { it.hangUp() }
            val goneDeadline = System.nanoTime() + 5_000_000_000L
            while (!module.gone && System.nanoTime() < goneDeadline) Thread.sleep(5L)
            KswModule.clearCarPlayAdmitted(gate)
            assertNull("clearCarPlayAdmitted must clear matching gate", KswModule.carPlayAdmitted)
        }
    }
}
