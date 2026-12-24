// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.connection.carplaynative.ksw

import android.app.Application
import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import com.andrerinas.openheadunit.utils.AppLog
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.mock
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.io.ByteArrayOutputStream
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Deterministic integration & unit tests for:
 * - R4-03: Unified serial command arbiter in [KswBluetoothLine] enforcing fresh pre-write checks
 *   after acquiring `serialLock` and waiting [KswBluetoothLine.MIN_COMMAND_GAP_MS] for:
 *   * `AT#CC` ([KswCallBack]) against CALLING=1, CALLING=null, vendor callStatus 4/6 / UNKNOWN_OR_STALE,
 *     and target-already-active;
 *   * `AT#DA` -> `AT#SE` individually in real [KswCallRelease] (`UnitFacts`);
 *   * `STOP_CONTACTS` (`AT#PS`) against startup and call transitions.
 * - R4-12: Structured port write progress (`NONE_WRITTEN`, `PARTIAL_FAILED`, `COMPLETE`),
 *   guaranteed fd closure, no overlapping writes, no blind retry of failed partial writes,
 *   and controlled framing recovery (`\r\n` + gap + fresh pre-write re-evaluation) before the next command.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class KswSerialArbiterTest {

    private val app: Application = RuntimeEnvironment.getApplication()
    private val previousLogger = AppLog.LOGGER
    private var previousModule: KswModule? = null

    private val origPortOpener = KswBluetoothLine.portOpener
    private val origPortNanoClock = KswBluetoothLine.portNanoClock
    private val origPortRetrySleepMs = KswBluetoothLine.portRetrySleepMs
    private val origStructuredWriter = KswBluetoothLine.structuredWriter
    private val origWriter = KswBluetoothLine.writer
    private val origClockMs = KswBluetoothLine.clockMs
    private val origSleepMs = KswBluetoothLine.sleepMs
    private val origStartingCheck = KswBluetoothLine.startingCheck

    private val currentModuleField = KswModule::class.java.getDeclaredField("current").apply { isAccessible = true }

    private fun getCurrentModule(): KswModule? = currentModuleField.get(null) as? KswModule
    private fun setCurrentModule(value: KswModule?) { currentModuleField.set(null, value) }

    // Made before the contention starts: the first mock of a cold JVM takes seconds.
    private val fake: KswModule = mock()

    private fun installFakeModule(activeAndroid: String? = null, activeIphone: String? = null) {
        val snapshotField = KswModule::class.java.getDeclaredField("snapshot").apply { isAccessible = true }
        val snapshotClass = snapshotField.type
        val ctor = snapshotClass.getDeclaredConstructor(
            Boolean::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType,
            String::class.java,
            String::class.java,
            Boolean::class.javaPrimitiveType,
            String::class.java,
            Long::class.javaPrimitiveType,
        ).apply { isAccessible = true }
        val snap = ctor.newInstance(
            activeIphone != null,
            activeAndroid != null,
            activeIphone,
            activeAndroid,
            false,
            null,
            0L,
        )
        snapshotField.set(fake, snap)
        setCurrentModule(fake)
    }

    @Before
    fun setUp() {
        AppLog.LOGGER = object : AppLog.Logger {
            override fun println(priority: Int, tag: String, msg: String) = Unit
        }
        app.getSharedPreferences("carplay_ksw", Context.MODE_PRIVATE).edit()
            .putString("phones", "021122334455,02AABBCCDDEE")
            .putStringSet("iphones", setOf("02AABBCCDDEE"))
            .commit()
        Settings.System.putInt(app.contentResolver, KswCallCover.CALLING, 0)
        Settings.System.putInt(app.contentResolver, KswCallRelease.ON_PHONE, 0)
        previousModule = getCurrentModule()
        setCurrentModule(null)
        KswStatus.resetCallStatusForTest()
        KswBluetoothLine.resetForTest()
        KswBluetoothLine.startingCheck = { false }
    }

    @After
    fun tearDown() {
        KswBluetoothLine.portOpener = origPortOpener
        KswBluetoothLine.portNanoClock = origPortNanoClock
        KswBluetoothLine.portRetrySleepMs = origPortRetrySleepMs
        KswBluetoothLine.structuredWriter = origStructuredWriter
        KswBluetoothLine.writer = origWriter
        KswBluetoothLine.clockMs = origClockMs
        KswBluetoothLine.sleepMs = origSleepMs
        KswBluetoothLine.startingCheck = origStartingCheck
        KswBluetoothLine.resetForTest()
        KswStatus.resetCallStatusForTest()
        setCurrentModule(previousModule)
        AppLog.LOGGER = previousLogger
    }

    private fun newCallBack(): KswCallBack = KswCallBack(app, object : KswCallBack.Host {
        override fun busy() = false
        override fun live(): KswSession? = null
        override fun stopped() = false
        override fun stoppedByUser() = false
        override fun arriving() = false
        override fun mayStartAndroidAuto() = false
        override fun onOtherPhone() = false
        override fun androidAutoUp() = true
        override fun onAndroidAutoDown() = false
    })

    /**
     * Blocks command A inside `serialLock`, starts a worker dispatching `AT#CC` via [KswCallBack.callForButton]
     * until it is deterministically blocked on `serialLock`, invokes [mutateDuringContention], releases command A,
     * and asserts ZERO `AT#CC` bytes were written.
     */
    private fun assertAtCcVetoedUnderSerialContention(
        targetAddress: String = "02:11:22:33:44:55",
        iphone: Boolean = false,
        mutateDuringContention: () -> Unit,
    ) {
        val writes = Collections.synchronizedList(ArrayList<String>())
        val cmdAInWriter = CountDownLatch(1)
        val releaseCmdA = CountDownLatch(1)
        val doneLatch = CountDownLatch(1)
        val sentOutcome = AtomicReference<Boolean?>(null)
        val workerError = AtomicReference<Throwable?>(null)
        val fakeClock = AtomicLong(50_000L)

        KswBluetoothLine.clockMs = { fakeClock.get() }
        KswBluetoothLine.sleepMs = { ms -> fakeClock.addAndGet(ms) }
        KswBluetoothLine.writer = { _, bytes ->
            val line = String(bytes)
            writes += line
            if (line == "AT#DA029988776655\r\n") {
                cmdAInWriter.countDown()
                if (!releaseCmdA.await(2, TimeUnit.SECONDS)) workerError.set(AssertionError("command A was let go before the change was made"))
            }
            true
        }

        val calls = newCallBack()
        val cmdAThread = Thread({
            try {
                assertTrue(KswBluetoothLine.send(KswBluetoothLine.RELEASE_MEDIA + "029988776655"))
            } catch (t: Throwable) {
                workerError.set(t)
            }
        }, "test-r4-03-cmdA")
        val ccThread = Thread({
            try {
                calls.callForButton(SystemClock.elapsedRealtime())
            } catch (t: Throwable) {
                workerError.set(t)
            }
        }, "test-r4-03-cc")

        try {
            cmdAThread.start()
            assertTrue("command A must reach writer and hold serialLock", cmdAInWriter.await(2, TimeUnit.SECONDS))

            assertTrue(calls.callAddress(targetAddress, iphone = iphone) {
                sentOutcome.set(it)
                doneLatch.countDown()
            })
            ccThread.start()

            // Deterministically wait until ccThread has passed fast-path checks and blocked on serialLock.
            val deadlineNs = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (ccThread.state != Thread.State.BLOCKED && System.nanoTime() < deadlineNs) {
                Thread.sleep(1L)
            }
            assertEquals("AT#CC worker must be blocked on serialLock behind command A", Thread.State.BLOCKED, ccThread.state)

            mutateDuringContention()
            releaseCmdA.countDown()

            assertTrue("done callback must fire after release", doneLatch.await(2, TimeUnit.SECONDS))
            cmdAThread.join(2_000L)
            ccThread.join(2_000L)
            assertFalse(cmdAThread.isAlive)
            assertFalse(ccThread.isAlive)
            workerError.get()?.let { throw it }

            assertEquals("AT#CC must be vetoed", false, sentOutcome.get())
            assertEquals("only command A may hit the UART; zero AT#CC bytes allowed", listOf("AT#DA029988776655\r\n"), writes)
        } finally {
            releaseCmdA.countDown()
            cmdAThread.join(2_000L)
            ccThread.join(2_000L)
            calls.stop()
        }
    }

    @Test
    fun `R4-03 AT#CC queued behind blocked command A is vetoed when CALLING flips to 1`() {
        assertAtCcVetoedUnderSerialContention {
            Settings.System.putInt(app.contentResolver, KswCallCover.CALLING, 1)
        }
    }

    @Test
    fun `R4-03 AT#CC queued behind blocked command A is vetoed when CALLING becomes null`() {
        assertAtCcVetoedUnderSerialContention {
            Settings.System.putString(app.contentResolver, KswCallCover.CALLING, null)
        }
    }

    @Test
    fun `R4-03 AT#CC queued behind blocked command A is vetoed when vendor callStatus becomes ACTIVE (4 or 6)`() {
        assertAtCcVetoedUnderSerialContention {
            KswStatus.setCallStatusOverrideForTest(KswStatus.VendorCallState.ACTIVE)
        }
    }

    @Test
    fun `R4-03 AT#CC queued behind blocked command A is vetoed when vendor callStatus becomes UNKNOWN_OR_STALE`() {
        assertAtCcVetoedUnderSerialContention {
            KswStatus.setCallStatusOverrideForTest(KswStatus.VendorCallState.UNKNOWN_OR_STALE)
        }
    }

    @Test
    fun `R4-03 AT#CC queued behind blocked command A is vetoed when target Android phone becomes active`() {
        assertAtCcVetoedUnderSerialContention(targetAddress = "02:11:22:33:44:55", iphone = false) {
            installFakeModule(activeAndroid = "02:11:22:33:44:55")
        }
    }

    @Test
    fun `R4-03 AT#CC queued behind blocked command A is vetoed when target iPhone becomes active`() {
        assertAtCcVetoedUnderSerialContention(targetAddress = "02:AA:BB:CC:DD:EE", iphone = true) {
            installFakeModule(activeIphone = "02:AA:BB:CC:DD:EE")
        }
    }

    @Test
    fun `R4-03 AT#CC pre-write check inside serialLock consults lock-free isBusyReadOnly instead of mutating busy`() {
        val writes = Collections.synchronizedList(ArrayList<String>())
        val cmdAInWriter = CountDownLatch(1)
        val releaseCmdA = CountDownLatch(1)
        val doneLatch = CountDownLatch(1)
        val sentOutcome = AtomicReference<Boolean?>(null)
        val workerError = AtomicReference<Throwable?>(null)
        val fakeClock = AtomicLong(60_000L)
        val busyCalls = AtomicInteger(0)
        val readOnlyBusyCalls = AtomicInteger(0)
        val readOnlyBusy = AtomicBoolean(false)

        KswBluetoothLine.clockMs = { fakeClock.get() }
        KswBluetoothLine.sleepMs = { ms -> fakeClock.addAndGet(ms) }
        KswBluetoothLine.writer = { _, bytes ->
            val line = String(bytes)
            writes += line
            if (line == "AT#DA029988776655\r\n") {
                cmdAInWriter.countDown()
                releaseCmdA.await(2, TimeUnit.SECONDS)
            }
            true
        }

        val calls = KswCallBack(app, object : KswCallBack.Host {
            override fun busy(): Boolean {
                busyCalls.incrementAndGet()
                return false
            }
            override fun isBusyReadOnly(): Boolean {
                readOnlyBusyCalls.incrementAndGet()
                return readOnlyBusy.get()
            }
            override fun live(): KswSession? = null
            override fun stopped() = false
            override fun stoppedByUser() = false
            override fun arriving() = false
            override fun mayStartAndroidAuto() = false
            override fun onOtherPhone() = false
            override fun androidAutoUp() = true
            override fun onAndroidAutoDown() = false
        })

        val cmdAThread = Thread({
            try {
                assertTrue(KswBluetoothLine.send(KswBluetoothLine.RELEASE_MEDIA + "029988776655"))
            } catch (t: Throwable) {
                workerError.set(t)
            }
        }, "test-r5-cmdA")
        val ccThread = Thread({
            try {
                calls.callForButton(SystemClock.elapsedRealtime())
            } catch (t: Throwable) {
                workerError.set(t)
            }
        }, "test-r5-cc")

        try {
            cmdAThread.start()
            assertTrue(cmdAInWriter.await(2, TimeUnit.SECONDS))
            assertTrue(calls.callAddress("02:11:22:33:44:55", iphone = false) {
                sentOutcome.set(it)
                doneLatch.countDown()
            })
            ccThread.start()

            val deadlineNs = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (ccThread.state != Thread.State.BLOCKED && System.nanoTime() < deadlineNs) {
                Thread.sleep(1L)
            }
            assertEquals(Thread.State.BLOCKED, ccThread.state)
            val busyBeforeRelease = busyCalls.get()
            readOnlyBusy.set(true)
            releaseCmdA.countDown()

            assertTrue(doneLatch.await(2, TimeUnit.SECONDS))
            cmdAThread.join(2_000L)
            ccThread.join(2_000L)
            assertFalse(cmdAThread.isAlive)
            assertFalse(ccThread.isAlive)
            workerError.get()?.let { throw it }

            assertEquals("pre-write check must veto via isBusyReadOnly", false, sentOutcome.get())
            assertEquals("mutating host.busy() must never be called inside serialLock", busyBeforeRelease, busyCalls.get())
            assertTrue("isBusyReadOnly() must be consulted inside serialLock", readOnlyBusyCalls.get() >= 1)
            assertEquals(listOf("AT#DA029988776655\r\n"), writes)
        } finally {
            releaseCmdA.countDown()
            cmdAThread.join(2_000L)
            ccThread.join(2_000L)
            calls.stop()
        }
    }

    /**
     * Runs the real [KswCallRelease] (`UnitFacts`) with `CALLS_AND_MEDIA` (`AT#DA` then `AT#SE`),
     * flips call state right inside the gap wait between `AT#DA` and `AT#SE`, and asserts
     * `AT#DA` went out while ZERO `AT#SE` bytes were written.
     */
    private fun assertKswCallReleaseVetoesAtSeBetweenDaAndSe(mutateBetweenDaAndSe: () -> Unit) {
        val writes = Collections.synchronizedList(ArrayList<String>())
        val daWritten = CountDownLatch(1)
        val gapBetweenEntered = CountDownLatch(1)
        val mutated = AtomicBoolean(false)
        val fakeClock = AtomicLong(20_000L)

        KswBluetoothLine.clockMs = { fakeClock.get() }
        KswBluetoothLine.sleepMs = { ms ->
            fakeClock.addAndGet(ms)
            if (daWritten.count == 0L && mutated.compareAndSet(false, true)) {
                mutateBetweenDaAndSe()
                gapBetweenEntered.countDown()
            }
        }
        KswBluetoothLine.writer = { _, bytes ->
            val line = String(bytes)
            writes += line
            if (line == "AT#DA021122334455\r\n") {
                daWritten.countDown()
            }
            true
        }

        val release = KswCallRelease(app)
        try {
            release.begin(carPlay = false, peer = "02:11:22:33:44:55", releaseMedia = true)
            ShadowLooper.idleMainLooper(0, TimeUnit.MILLISECONDS)
            ShadowLooper.idleMainLooper(CallReleasePolicy.FIRST_MS, TimeUnit.MILLISECONDS)

            assertTrue("AT#DA must be written first", daWritten.await(2, TimeUnit.SECONDS))
            assertTrue("25ms gap before AT#SE must execute pre-write mutation", gapBetweenEntered.await(2, TimeUnit.SECONDS))
            // Deterministic barrier: acquires serialLock strictly after AT#SE's sendIf() exits.
            assertEquals(
                SerialSendOutcome.VETOED,
                KswBluetoothLine.sendIf(KswBluetoothLine.RELEASE_MEDIA + "020000000000", beforeWrite = { false }),
            )
            ShadowLooper.idleMainLooper(0, TimeUnit.MILLISECONDS)

            assertEquals(
                "AT#DA must be written once and AT#SE must be vetoed with zero bytes",
                listOf("AT#DA021122334455\r\n"),
                writes,
            )
        } finally {
            release.end()
            ShadowLooper.idleMainLooper(0, TimeUnit.MILLISECONDS)
        }
    }

    @Test
    fun `R4-03 KswCallRelease vetoes AT#SE when CALLING flips to 1 between AT#DA and AT#SE`() {
        assertKswCallReleaseVetoesAtSeBetweenDaAndSe {
            Settings.System.putInt(app.contentResolver, KswCallCover.CALLING, 1)
        }
    }

    @Test
    fun `R4-03 KswCallRelease vetoes AT#SE when CALLING becomes null between AT#DA and AT#SE`() {
        assertKswCallReleaseVetoesAtSeBetweenDaAndSe {
            Settings.System.putString(app.contentResolver, KswCallCover.CALLING, null)
        }
    }

    @Test
    fun `R4-03 KswCallRelease vetoes AT#SE when vendor callStatus flips ACTIVE between AT#DA and AT#SE`() {
        assertKswCallReleaseVetoesAtSeBetweenDaAndSe {
            KswStatus.setCallStatusOverrideForTest(KswStatus.VendorCallState.ACTIVE)
        }
    }

    @Test
    fun `R4-03 KswCallRelease vetoes AT#SE when vendor callStatus flips UNKNOWN_OR_STALE between AT#DA and AT#SE`() {
        assertKswCallReleaseVetoesAtSeBetweenDaAndSe {
            KswStatus.setCallStatusOverrideForTest(KswStatus.VendorCallState.UNKNOWN_OR_STALE)
        }
    }

    @Test
    fun `R4-12 concurrent senders during partial failure and framing recovery never overlap open fds`() {
        val fakeClockMs = AtomicLong(9_000L)
        val activeOpen = AtomicInteger(0)
        val maxConcurrent = AtomicInteger(0)
        val sessions = Collections.synchronizedList(ArrayList<ScriptedSession>())
        val partialEntered = CountDownLatch(1)
        val releasePartial = CountDownLatch(1)
        val workerError = AtomicReference<Throwable?>(null)
        val outcome1 = AtomicReference<SerialSendOutcome?>(null)
        val outcome2 = AtomicReference<SerialSendOutcome?>(null)
        val openCount = AtomicInteger(0)

        KswBluetoothLine.clockMs = { fakeClockMs.get() }
        KswBluetoothLine.sleepMs = { ms -> fakeClockMs.addAndGet(ms) }
        KswBluetoothLine.portOpener = {
            val idx = openCount.getAndIncrement()
            val script = when (idx) {
                0 -> listOf(5, -1) // Thread 1: partial write then fatal error
                1 -> listOf(2)     // Thread 2: framing recovery "\r\n"
                else -> listOf(100) // Thread 2: full AT#DA command
            }
            val inner = ScriptedSession(script, activeOpen, maxConcurrent)
            sessions += inner
            if (idx == 0) {
                object : SerialPortSession {
                    override fun writeOnce(bytes: ByteArray, offset: Int, length: Int): Int {
                        val n = inner.writeOnce(bytes, offset, length)
                        if (n > 0) {
                            partialEntered.countDown()
                            releasePartial.await(2, TimeUnit.SECONDS)
                        }
                        return n
                    }
                    override fun close() = inner.close()
                }
            } else {
                inner
            }
        }

        val t1 = Thread({
            try {
                outcome1.set(KswBluetoothLine.sendIf(KswBluetoothLine.CALL_PHONE + "021122334455"))
            } catch (t: Throwable) {
                workerError.set(t)
            }
        }, "test-r4-12-t1")
        val t2 = Thread({
            try {
                outcome2.set(KswBluetoothLine.sendIf(KswBluetoothLine.RELEASE_MEDIA + "02AABBCCDDEE"))
            } catch (t: Throwable) {
                workerError.set(t)
            }
        }, "test-r4-12-t2")

        try {
            t1.start()
            assertTrue(partialEntered.await(2, TimeUnit.SECONDS))
            t2.start()
            val deadlineNs = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (t2.state != Thread.State.BLOCKED && System.nanoTime() < deadlineNs) {
                Thread.sleep(1L)
            }
            assertEquals("second sender must wait on serialLock while partial write holds fd", Thread.State.BLOCKED, t2.state)
            releasePartial.countDown()
            t1.join(2_000L)
            t2.join(2_000L)
            assertFalse(t1.isAlive)
            assertFalse(t2.isAlive)
            workerError.get()?.let { throw it }

            assertEquals(SerialSendOutcome.FAILED_PARTIAL, outcome1.get())
            assertEquals(SerialSendOutcome.SENT, outcome2.get())
            assertEquals("no overlapping fd writes allowed", 1, maxConcurrent.get())
            assertEquals("all fds must be closed", 0, activeOpen.get())
            assertEquals(3, sessions.size)
            assertTrue(sessions.all { it.closed })
            assertEquals("AT#CC", sessions[0].captured.toString())
            assertEquals("\r\n", sessions[1].captured.toString())
            assertEquals("AT#DA02AABBCCDDEE\r\n", sessions[2].captured.toString())
            assertFalse(KswBluetoothLine.isLineDirty)
        } finally {
            releasePartial.countDown()
            t1.join(2_000L)
            t2.join(2_000L)
        }
    }

    @Test
    fun `R4-03 STOP_CONTACTS queued behind blocked command A is vetoed when starting or call state flips`() {
        val writes = Collections.synchronizedList(ArrayList<String>())
        val fakeClock = AtomicLong(30_000L)
        KswBluetoothLine.clockMs = { fakeClock.get() }
        KswBluetoothLine.sleepMs = { ms -> fakeClock.addAndGet(ms) }
        KswBluetoothLine.registerCallingResolver(this, app.contentResolver)

        fun runStopContactsCase(mutate: () -> Unit) {
            writes.clear()
            val cmdAEntered = CountDownLatch(1)
            val releaseCmdA = CountDownLatch(1)
            val psResult = AtomicReference<Boolean?>(null)
            val err = AtomicReference<Throwable?>(null)

            KswBluetoothLine.writer = { _, bytes ->
                val line = String(bytes)
                writes += line
                if (line == "AT#DA029988776655\r\n") {
                    cmdAEntered.countDown()
                    releaseCmdA.await(2, TimeUnit.SECONDS)
                }
                true
            }
            val cmdA = Thread({
                try {
                    assertTrue(KswBluetoothLine.send(KswBluetoothLine.RELEASE_MEDIA + "029988776655"))
                } catch (t: Throwable) {
                    err.set(t)
                }
            }, "test-ps-cmdA")
            val psThread = Thread({
                try {
                    psResult.set(KswBluetoothLine.send(KswBluetoothLine.STOP_CONTACTS))
                } catch (t: Throwable) {
                    err.set(t)
                }
            }, "test-ps")
            try {
                cmdA.start()
                assertTrue(cmdAEntered.await(2, TimeUnit.SECONDS))
                psThread.start()
                val deadlineNs = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
                while (psThread.state != Thread.State.BLOCKED && System.nanoTime() < deadlineNs) {
                    Thread.sleep(1L)
                }
                assertEquals(Thread.State.BLOCKED, psThread.state)
                mutate()
                releaseCmdA.countDown()
                cmdA.join(2_000L)
                psThread.join(2_000L)
                assertFalse(cmdA.isAlive)
                assertFalse(psThread.isAlive)
                err.get()?.let { throw it }

                assertEquals("STOP_CONTACTS must be vetoed", false, psResult.get())
                assertEquals(listOf("AT#DA029988776655\r\n"), writes)
            } finally {
                releaseCmdA.countDown()
                cmdA.join(2_000L)
                psThread.join(2_000L)
            }
        }

        // Case 1: BT daemon starts restarting during contention
        runStopContactsCase { KswBluetoothLine.startingCheck = { true } }
        KswBluetoothLine.startingCheck = { false }

        // Case 2: CALLING flips to 1 during contention
        runStopContactsCase { Settings.System.putInt(app.contentResolver, KswCallCover.CALLING, 1) }
        Settings.System.putInt(app.contentResolver, KswCallCover.CALLING, 0)

        // Case 3: vendor callStatus flips to ACTIVE during contention
        runStopContactsCase { KswStatus.setCallStatusOverrideForTest(KswStatus.VendorCallState.ACTIVE) }
        KswStatus.resetCallStatusForTest()
    }

    // -------------------------------------------------------------------------
    // R4-12: Partial UART writes, fd closure, no blind retry, framing recovery
    // -------------------------------------------------------------------------

    private class ScriptedSession(
        private val steps: List<Int>, // >0 = write up to N bytes, 0 = EAGAIN/EINTR, -1 = fatal error
        private val activeOpenCount: AtomicInteger,
        private val maxConcurrentOpen: AtomicInteger,
    ) : SerialPortSession {
        private var index = 0
        val captured = ByteArrayOutputStream()
        var closed = false
            private set

        init {
            val depth = activeOpenCount.incrementAndGet()
            maxConcurrentOpen.accumulateAndGet(depth) { cur, next -> maxOf(cur, next) }
        }

        override fun writeOnce(bytes: ByteArray, offset: Int, length: Int): Int {
            val step = if (index < steps.size) steps[index++] else steps.lastOrNull() ?: length
            if (step <= 0) return step
            val count = minOf(step, length)
            captured.write(bytes, offset, count)
            return count
        }

        override fun close() {
            if (!closed) {
                closed = true
                activeOpenCount.decrementAndGet()
            }
        }
    }

    @Test
    fun `R4-12 short write then fatal error closes fd avoids blind retry and recovers framing before next command`() {
        val fakeClockMs = AtomicLong(1_000L)
        val sleptMs = ArrayList<Long>()
        val activeOpen = AtomicInteger(0)
        val maxConcurrent = AtomicInteger(0)
        val sessions = ArrayList<ScriptedSession>()
        val scripts = ArrayDeque<List<Int>>(
            listOf(
                listOf(6, -1),       // Command 1: writes "AT#CC0" then fatal error (-1)
                listOf(2),           // Framing recovery: writes "\r\n"
                listOf(100),         // Command 2: writes full "AT#DA021122334455\r\n"
            )
        )

        KswBluetoothLine.clockMs = { fakeClockMs.get() }
        KswBluetoothLine.sleepMs = { ms -> sleptMs += ms; fakeClockMs.addAndGet(ms) }
        KswBluetoothLine.portOpener = {
            ScriptedSession(scripts.removeFirst(), activeOpen, maxConcurrent).also { sessions += it }
        }

        // Command 1 fails mid-frame -> PARTIAL_FAILED, fd closed, line dirty, zero blind retry.
        val first = KswBluetoothLine.sendIf(KswBluetoothLine.CALL_PHONE + "021122334455")
        assertEquals(SerialSendOutcome.FAILED_PARTIAL, first)
        assertEquals("must not blindly retry failed partial command", 1, sessions.size)
        assertTrue("fd must close cleanly after partial fatal error", sessions[0].closed)
        assertEquals("AT#CC0", sessions[0].captured.toString())
        assertTrue("line must be marked dirty after partial write", KswBluetoothLine.isLineDirty)

        // Command 2 performs controlled framing recovery (\r\n) with gap before AND after, then writes Command 2.
        val second = KswBluetoothLine.sendIf(KswBluetoothLine.RELEASE_MEDIA + "021122334455")
        assertEquals(SerialSendOutcome.SENT, second)
        assertEquals(3, sessions.size)
        assertTrue(sessions[1].closed)
        assertTrue(sessions[2].closed)
        assertEquals("\r\n", sessions[1].captured.toString())
        assertEquals("AT#DA021122334455\r\n", sessions[2].captured.toString())
        assertFalse("line must be clean after recovery + complete write", KswBluetoothLine.isLineDirty)
        assertEquals("gap must be enforced before recovery AND before next command", listOf(25L, 25L), sleptMs)
        assertEquals(1, maxConcurrent.get())
        assertEquals(0, activeOpen.get())
    }

    @Test
    fun `R4-12 repeated EAGAIN to deadline distinguishes partial failure from zero-byte failure and closes fd`() {
        val fakeClockMs = AtomicLong(2_000L)
        val fakeNano = AtomicLong(1_000_000_000L)
        val activeOpen = AtomicInteger(0)
        val maxConcurrent = AtomicInteger(0)
        val sessions = ArrayList<ScriptedSession>()
        val scripts = ArrayDeque<List<Int>>(
            listOf(
                listOf(0),        // Case A: EAGAIN from byte 0 until deadline -> NONE_WRITTEN
                listOf(4, 0),     // Case B: writes "AT#C", then EAGAIN until deadline -> PARTIAL_FAILED
                listOf(2),        // Recovery "\r\n"
                listOf(100),      // Next command succeeds cleanly
            )
        )

        KswBluetoothLine.clockMs = { fakeClockMs.get() }
        KswBluetoothLine.sleepMs = { ms -> fakeClockMs.addAndGet(ms) }
        KswBluetoothLine.portNanoClock = { fakeNano.get() }
        KswBluetoothLine.portRetrySleepMs = { ms -> fakeNano.addAndGet(ms * 1_000_000L) }
        KswBluetoothLine.portOpener = {
            ScriptedSession(scripts.removeFirst(), activeOpen, maxConcurrent).also { sessions += it }
        }

        // Case A: EAGAIN from byte 0 -> FAILED_NONE_WRITTEN, fd closed, line stays clean!
        val zeroWritten = KswBluetoothLine.sendIf(KswBluetoothLine.CALL_PHONE + "021122334455")
        assertEquals(SerialSendOutcome.FAILED_NONE_WRITTEN, zeroWritten)
        assertEquals(1, sessions.size)
        assertTrue(sessions[0].closed)
        assertEquals("", sessions[0].captured.toString())
        assertFalse("zero-byte failure must not mark line dirty", KswBluetoothLine.isLineDirty)

        // Case B: short write then repeated EAGAIN to deadline -> FAILED_PARTIAL, fd closed, line dirty!
        val partial = KswBluetoothLine.sendIf(KswBluetoothLine.CALL_PHONE + "021122334455")
        assertEquals(SerialSendOutcome.FAILED_PARTIAL, partial)
        assertEquals(2, sessions.size)
        assertTrue(sessions[1].closed)
        assertEquals("AT#C", sessions[1].captured.toString())
        assertTrue(KswBluetoothLine.isLineDirty)

        // Next command recovers framing before writing.
        val next = KswBluetoothLine.sendIf(KswBluetoothLine.RELEASE_CALLS + "021122334455")
        assertEquals(SerialSendOutcome.SENT, next)
        assertEquals(4, sessions.size)
        assertEquals("\r\n", sessions[2].captured.toString())
        assertEquals("AT#SE021122334455\r\n", sessions[3].captured.toString())
        assertTrue(sessions.all { it.closed })
        assertFalse(KswBluetoothLine.isLineDirty)
        assertEquals(0, activeOpen.get())
    }

    @Test
    fun `R4-12 interrupt during EAGAIN retry after short write closes fd preserves interrupt and marks line dirty`() {
        val activeOpen = AtomicInteger(0)
        val maxConcurrent = AtomicInteger(0)
        val sessions = ArrayList<ScriptedSession>()

        KswBluetoothLine.portRetrySleepMs = { throw InterruptedException("simulated cancel") }
        KswBluetoothLine.portOpener = {
            ScriptedSession(listOf(5, 0), activeOpen, maxConcurrent).also { sessions += it }
        }

        try {
            val outcome = KswBluetoothLine.sendIf(KswBluetoothLine.CALL_PHONE + "021122334455")
            assertEquals(SerialSendOutcome.FAILED_PARTIAL, outcome)
            assertTrue("interrupt status must be preserved", Thread.currentThread().isInterrupted)
            assertEquals(1, sessions.size)
            assertTrue("fd must close on interrupt", sessions[0].closed)
            assertEquals("AT#CC", sessions[0].captured.toString())
            assertTrue(KswBluetoothLine.isLineDirty)
        } finally {
            Thread.interrupted() // clear interrupt flag for test runner hygiene
        }
    }

    @Test
    fun `R4-12 successful short writes across EAGAIN complete intact with fd closed and clean line`() {
        val fakeNano = AtomicLong(10_000_000_000L)
        val activeOpen = AtomicInteger(0)
        val maxConcurrent = AtomicInteger(0)
        val sessions = ArrayList<ScriptedSession>()

        KswBluetoothLine.portNanoClock = { fakeNano.get() }
        KswBluetoothLine.portRetrySleepMs = { ms -> fakeNano.addAndGet(ms * 1_000_000L) }
        KswBluetoothLine.portOpener = {
            ScriptedSession(listOf(3, 0, 5, 0, 100), activeOpen, maxConcurrent).also { sessions += it }
        }

        val outcome = KswBluetoothLine.sendIf(KswBluetoothLine.RELEASE_MEDIA + "021122334455")
        assertEquals(SerialSendOutcome.SENT, outcome)
        assertEquals(1, sessions.size)
        assertTrue(sessions[0].closed)
        assertEquals("AT#DA021122334455\r\n", sessions[0].captured.toString())
        assertFalse(KswBluetoothLine.isLineDirty)
        assertEquals(0, activeOpen.get())
    }

    @Test
    fun `R4-12 pre-write veto after framing recovery gap prevents command write and skips claim`() {
        val fakeClockMs = AtomicLong(5_000L)
        val activeOpen = AtomicInteger(0)
        val maxConcurrent = AtomicInteger(0)
        val sessions = ArrayList<ScriptedSession>()
        val scripts = ArrayDeque<List<Int>>(
            listOf(
                listOf(4, -1), // Partial write fails
                listOf(2),     // Recovery "\r\n" succeeds
            )
        )
        val allowWrite = AtomicBoolean(true)
        val claimCalls = AtomicInteger(0)
        var sleepCount = 0

        KswBluetoothLine.clockMs = { fakeClockMs.get() }
        KswBluetoothLine.sleepMs = { ms ->
            fakeClockMs.addAndGet(ms)
            sleepCount++
            // Second gap wait is AFTER "\r\n" recovery, right before command 2 re-check!
            if (sleepCount == 2) {
                allowWrite.set(false)
            }
        }
        KswBluetoothLine.portOpener = {
            ScriptedSession(scripts.removeFirst(), activeOpen, maxConcurrent).also { sessions += it }
        }

        assertEquals(SerialSendOutcome.FAILED_PARTIAL, KswBluetoothLine.sendIf(KswBluetoothLine.CALL_PHONE + "021122334455"))
        assertTrue(KswBluetoothLine.isLineDirty)

        val second = KswBluetoothLine.sendIf(
            command = KswBluetoothLine.CALL_PHONE + "02AABBCCDDEE",
            beforeWrite = { allowWrite.get() },
            claim = { claimCalls.incrementAndGet(); true },
        )
        assertEquals("call starting during recovery gap must veto command 2", SerialSendOutcome.VETOED, second)
        assertEquals("claim must not be consumed when vetoed after recovery", 0, claimCalls.get())
        assertEquals("only partial failure + recovery delimiter may touch UART", 2, sessions.size)
        assertEquals("\r\n", sessions[1].captured.toString())
        assertFalse("line is clean after recovery succeeded", KswBluetoothLine.isLineDirty)
        assertTrue(sessions.all { it.closed })
        assertEquals(1, maxConcurrent.get())
        assertEquals(0, activeOpen.get())
    }
}
