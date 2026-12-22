// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.connection.carplaynative.ksw

import android.app.Application
import android.content.Context
import android.os.SystemClock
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
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Targeted tests for RC10.6 audit findings AUD-04 and AUD-05:
 * - [ButtonCalls.Request.skipIfActive] defaults to false (legacy [KswCallBack.callOther] unchanged)
 * - [KswCallBack.callAddress] re-checks [KswModule.activeAndroidAddress] / [KswModule.activeIphoneAddress]
 *   at dispatch time inside [KswCallBack.callForButton] so an in-flight connection is never hung up on
 * - [KswCallBack.cancelOther] retires a queued [KswCallBack.callAddress] request before dispatch
 * - Active call (`CALLING != 0`) and missing `CALLING` still veto `AT#CC`
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class KswCallBackCallAddressTest {

    private val app: Application = RuntimeEnvironment.getApplication()
    private val logs = ArrayList<String>()
    private val previousLogger = AppLog.LOGGER
    private var busy = false

    private lateinit var calls: KswCallBack
    private var previousModule: KswModule? = null

    private val currentField = KswModule::class.java.getDeclaredField("current").apply { isAccessible = true }

    private fun getCurrentModule(): KswModule? = currentField.get(null) as? KswModule
    private fun setCurrentModule(value: KswModule?) { currentField.set(null, value) }

    @Before
    fun setUp() {
        AppLog.LOGGER = object : AppLog.Logger {
            override fun println(priority: Int, tag: String, msg: String) {
                logs += msg
            }
        }
        app.getSharedPreferences("carplay_ksw", Context.MODE_PRIVATE).edit()
            .putString("phones", "021122334455,02AABBCCDDEE")
            .putStringSet("iphones", setOf("02AABBCCDDEE"))
            .commit()
        android.provider.Settings.System.putInt(app.contentResolver, KswCallCover.CALLING, 0)
        KswStatus.resetCallStatusForTest()
        KswBluetoothLine.resetForTest()

        previousModule = getCurrentModule()
        setCurrentModule(null)

        calls = KswCallBack(app, object : KswCallBack.Host {
            override fun busy() = busy
            override fun live(): KswSession? = null
            override fun stopped() = false
            override fun stoppedByUser() = false
            override fun arriving() = false
            override fun mayStartAndroidAuto() = false
            override fun onOtherPhone() = false
            override fun androidAutoUp() = true
            override fun onAndroidAutoDown() = false
        })
    }

    @After
    fun tearDown() {
        calls.stop()
        KswStatus.resetCallStatusForTest()
        KswBluetoothLine.resetForTest()
        setCurrentModule(previousModule)
        AppLog.LOGGER = previousLogger
    }

    private fun installFakeModule(activeAndroid: String? = null, activeIphone: String? = null) {
        val fake = mock<KswModule>()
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

    @Test
    fun `ButtonCalls Request skipIfActive defaults to false`() {
        val legacy = ButtonCalls.Request("021122334455", iphone = false, done = {})
        val executive = ButtonCalls.Request("021122334455", iphone = false, done = {}, skipIfActive = true)
        assertFalse(legacy.skipIfActive)
        assertTrue(executive.skipIfActive)
    }

    @Test
    fun `AUD-05 callAddress skips dispatch when target Android phone becomes active before tick`() {
        var sent: Boolean? = null
        assertTrue(calls.callAddress("02:11:22:33:44:55", iphone = false) { sent = it })

        // Phone connects to KSW module between enqueue and dispatch.
        installFakeModule(activeAndroid = "02:11:22:33:44:55")
        calls.callForButton(SystemClock.elapsedRealtime())

        assertEquals(false, sent)
        assertTrue(
            "expected active-target skip log, got: $logs",
            logs.any { "the target Android phone is not called: already active on the module" in it },
        )
    }

    @Test
    fun `AUD-05 callAddress skips dispatch when target iPhone becomes active before tick`() {
        var sent: Boolean? = null
        assertTrue(calls.callAddress("02:AA:BB:CC:DD:EE", iphone = true) { sent = it })

        installFakeModule(activeIphone = "02:AA:BB:CC:DD:EE")
        calls.callForButton(SystemClock.elapsedRealtime())

        assertEquals(false, sent)
        assertTrue(
            "expected active-target skip log, got: $logs",
            logs.any { "the target iPhone is not called: already active on the module" in it },
        )
    }

    @Test
    fun `AUD-05 callOther preserves legacy behavior even when target phone is already active`() {
        var sent: Boolean? = null
        assertTrue(calls.callOther(iphone = true) { sent = it })

        installFakeModule(activeIphone = "02:AA:BB:CC:DD:EE")
        calls.callForButton(SystemClock.elapsedRealtime())

        assertEquals(false, sent)
        assertTrue(
            "legacy callOther must reach line attempt rather than active-target skip; logs: $logs",
            logs.any { "calls the last iPhone for the WiFi button: the line does not open" in it },
        )
    }

    @Test
    fun `AUD-04 cancelOther prevents queued callAddress from being dispatched`() {
        var sent: Boolean? = null
        assertTrue(calls.callAddress("02:AA:BB:CC:DD:EE", iphone = true) { sent = it })

        calls.cancelOther()
        calls.callForButton(SystemClock.elapsedRealtime())

        assertEquals(false, sent)
        assertTrue("cancelled request must not reach the Bluetooth line; logs: $logs", logs.none { "for the WiFi button" in it })
    }

    @Test
    fun `AUD-05 active call and missing CALLING status still veto callAddress`() {
        android.provider.Settings.System.putInt(app.contentResolver, KswCallCover.CALLING, 1)
        var sentDuringCall: Boolean? = null
        assertTrue(calls.callAddress("02:11:22:33:44:55", iphone = false) { sentDuringCall = it })
        calls.callForButton(SystemClock.elapsedRealtime())
        assertEquals(false, sentDuringCall)
        assertTrue(logs.any { "not sent (a call is on or its status is unavailable" in it })

        logs.clear()
        android.provider.Settings.System.putString(app.contentResolver, KswCallCover.CALLING, null)
        var sentUnknown: Boolean? = null
        assertTrue(calls.callAddress("02:11:22:33:44:55", iphone = false) { sentUnknown = it })
        calls.callForButton(SystemClock.elapsedRealtime())
        assertEquals(false, sentUnknown)
        assertTrue(logs.any { "not sent (a call is on or its status is unavailable" in it })
    }

    @Test
    fun `H-06 callAddress wakes sleeping KswCallBack thread in under 500ms`() {
        val dispatched = java.util.concurrent.CountDownLatch(1)
        calls.start()
        // Allow worker thread to enter wakeLock.wait(TICK_MS).
        Thread.sleep(60L)
        val startedNs = System.nanoTime()
        assertTrue(calls.callAddress("02:11:22:33:44:55", iphone = false) { dispatched.countDown() })
        assertTrue("callAddress must wake KswCallBack immediately", dispatched.await(500L, java.util.concurrent.TimeUnit.MILLISECONDS))
        val elapsedMs = (System.nanoTime() - startedNs) / 1_000_000L
        assertTrue("expected < 500ms wakeup latency, got ${elapsedMs}ms", elapsedMs < 500L)
    }

    @Test
    fun `R3-03 throwing host busy backs off instead of spinning KswCallBack thread`() {
        val busyCalls = java.util.concurrent.atomic.AtomicInteger(0)
        val throwingCalls = KswCallBack(app, object : KswCallBack.Host {
            override fun busy(): Boolean {
                busyCalls.incrementAndGet()
                throw IllegalStateException("simulated host fault")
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
        try {
            assertTrue(throwingCalls.callAddress("02:11:22:33:44:55", iphone = false))
            throwingCalls.start()
            Thread.sleep(200L)
            val count = busyCalls.get()
            assertTrue("expected 1..2 invocations during 200ms backoff (no CPU spin), got $count", count in 1..2)
        } finally {
            throwingCalls.stop()
        }
    }

    @Test
    fun `R4-07 retiring token while start job pauses after active check prevents late AT#CC write before join`() {
        val origWriter = KswBluetoothLine.writer
        val origStarting = KswBluetoothLine.startingCheck
        val writes = Collections.synchronizedList(ArrayList<String>())
        val passedActiveCheck = CountDownLatch(1)
        val allowEnqueue = CountDownLatch(1)
        val enqueuedResult = AtomicReference<Boolean?>(null)
        val doneCalled = AtomicBoolean(false)
        val workerError = AtomicReference<Throwable?>(null)
        val token = KswCallRetirementToken(attemptId = 42L)

        KswBluetoothLine.startingCheck = { false }
        KswBluetoothLine.writer = { _, bytes ->
            writes += String(bytes)
            true
        }
        calls.start()
        try {
            // Simulate Executive start IO job: passes active check, pauses right before callAddress().
            val ioJob = Thread({
                try {
                    val activeBeforePause = !token.isRetired
                    assertTrue(activeBeforePause)
                    passedActiveCheck.countDown()
                    assertTrue(allowEnqueue.await(2, TimeUnit.SECONDS))
                    // Resume late enqueue after retirement, BEFORE cancel/join finishes.
                    val accepted = calls.callAddress("02:AA:BB:CC:DD:EE", iphone = true, retirement = token) {
                        doneCalled.set(true)
                    }
                    enqueuedResult.set(accepted)
                } catch (t: Throwable) {
                    workerError.set(t)
                }
            }, "test-r4-07-io")
            ioJob.start()

            assertTrue(passedActiveCheck.await(2, TimeUnit.SECONDS))
            // Retiring thread marks token retired BEFORE cancelOther/join.
            calls.retireCall(token)
            calls.cancelOther()
            // Unpause the racing IO job and let real KswCallBack worker run BEFORE join completes.
            allowEnqueue.countDown()
            ioJob.join(2_000L)
            assertFalse("IO job must finish cleanly", ioJob.isAlive)
            workerError.get()?.let { throw it }

            // Give the real KswCallBack worker a chance to run if anything had been woken.
            Thread.sleep(80L)

            assertEquals("late enqueue with retired token must be rejected", false, enqueuedResult.get())
            assertFalse("rejected enqueue must not invoke done", doneCalled.get())
            assertTrue("zero AT#CC bytes may be written after retirement, got: $writes", writes.isEmpty())
        } finally {
            calls.stop()
            KswBluetoothLine.writer = origWriter
            KswBluetoothLine.startingCheck = origStarting
        }
    }

    @Test
    fun `R4-07 retiring token while callback worker waits on serialLock vetoes AT#CC at pre-write claim boundary`() {
        val origWriter = KswBluetoothLine.writer
        val origClock = KswBluetoothLine.clockMs
        val origSleep = KswBluetoothLine.sleepMs
        val origStarting = KswBluetoothLine.startingCheck
        val writes = Collections.synchronizedList(ArrayList<String>())
        val cmdAEntered = CountDownLatch(1)
        val releaseCmdA = CountDownLatch(1)
        val doneLatch = CountDownLatch(1)
        val sentResult = AtomicReference<Boolean?>(null)
        val threadError = AtomicReference<Throwable?>(null)
        val token = KswCallRetirementToken(attemptId = 77L)
        val fakeClock = java.util.concurrent.atomic.AtomicLong(10_000L)

        KswBluetoothLine.startingCheck = { false }
        KswBluetoothLine.clockMs = { fakeClock.get() }
        KswBluetoothLine.sleepMs = { ms -> fakeClock.addAndGet(ms) }
        KswBluetoothLine.writer = { _, bytes ->
            val line = String(bytes)
            writes += line
            if (line == "AT#DA021122334455\r\n") {
                cmdAEntered.countDown()
                releaseCmdA.await(2, TimeUnit.SECONDS)
            }
            true
        }
        val cmdAThread = Thread({
            try {
                assertTrue(KswBluetoothLine.send(KswBluetoothLine.RELEASE_MEDIA + "021122334455"))
            } catch (t: Throwable) {
                threadError.set(t)
            }
        }, "test-r4-07-cmdA")
        val callbackThread = Thread({
            try {
                calls.callForButton(SystemClock.elapsedRealtime())
            } catch (t: Throwable) {
                threadError.set(t)
            }
        }, "test-r4-07-cb")
        try {
            cmdAThread.start()
            assertTrue("command A must hold serialLock", cmdAEntered.await(2, TimeUnit.SECONDS))

            assertTrue(calls.callAddress("02:AA:BB:CC:DD:EE", iphone = true, retirement = token) {
                sentResult.set(it)
                doneLatch.countDown()
            })
            callbackThread.start()

            // Wait deterministically until callbackThread has taken the request and blocked on serialLock.
            val deadlineNs = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (callbackThread.state != Thread.State.BLOCKED && System.nanoTime() < deadlineNs) {
                Thread.sleep(1L)
            }
            assertEquals("callback worker should be blocked on serialLock", Thread.State.BLOCKED, callbackThread.state)

            // Retire the token while command A still holds serialLock (without even needing cancelOther).
            token.retire()
            releaseCmdA.countDown()

            assertTrue(doneLatch.await(2, TimeUnit.SECONDS))
            cmdAThread.join(2_000L)
            callbackThread.join(2_000L)
            assertFalse(cmdAThread.isAlive)
            assertFalse(callbackThread.isAlive)
            threadError.get()?.let { throw it }

            assertEquals(false, sentResult.get())
            assertEquals(listOf("AT#DA021122334455\r\n"), writes)
        } finally {
            releaseCmdA.countDown()
            cmdAThread.join(2_000L)
            callbackThread.join(2_000L)
            KswBluetoothLine.writer = origWriter
            KswBluetoothLine.clockMs = origClock
            KswBluetoothLine.sleepMs = origSleep
            KswBluetoothLine.startingCheck = origStarting
        }
    }

    @Test
    fun `R4-07 retireCall drops only matching token without disturbing newer queued request`() {
        val origWriter = KswBluetoothLine.writer
        val origStarting = KswBluetoothLine.startingCheck
        val writes = Collections.synchronizedList(ArrayList<String>())
        KswBluetoothLine.startingCheck = { false }
        KswBluetoothLine.writer = { _, bytes -> writes += String(bytes); true }
        try {
            val token1 = KswCallRetirementToken(attemptId = 1L)
            val token2 = KswCallRetirementToken(attemptId = 2L)
            var sent1: Boolean? = null
            var sent2: Boolean? = null

            assertTrue(calls.callAddress("02:11:22:33:44:55", iphone = false, retirement = token1) { sent1 = it })
            assertTrue(calls.callAddress("02:AA:BB:CC:DD:EE", iphone = true, retirement = token2) { sent2 = it })
            assertEquals("superseding offer finishes attempt 1 with false", false, sent1)

            // Retiring stale token1 must not disturb attempt 2's queued request.
            calls.retireCall(token1)
            calls.callForButton(SystemClock.elapsedRealtime())

            assertEquals(true, sent2)
            assertEquals(listOf("AT#CC02AABBCCDDEE\r\n"), writes)
        } finally {
            KswBluetoothLine.writer = origWriter
            KswBluetoothLine.startingCheck = origStarting
        }
    }
}
