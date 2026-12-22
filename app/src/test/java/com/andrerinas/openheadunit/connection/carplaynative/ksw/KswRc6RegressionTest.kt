// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.connection.carplaynative.ksw

import android.app.Application
import android.content.Context
import android.os.SystemClock
import com.andrerinas.openheadunit.connection.carplaynative.wireless.SessionKey
import com.andrerinas.openheadunit.connection.carplaynative.wireless.SessionSlot
import com.andrerinas.openheadunit.connection.carplaynative.wireless.StartOwner
import com.andrerinas.openheadunit.connection.carplaynative.wireless.StartParts
import com.andrerinas.openheadunit.device.ReverseCameraHold
import com.andrerinas.openheadunit.device.TengshiReverseSource
import com.andrerinas.openheadunit.utils.adb.AdbCrypto
import com.andrerinas.openheadunit.utils.adb.AdbProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyPairGenerator
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class KswRc6RegressionTest {

    private class StubRunner : StartParts.Runner {
        var stopped = false
        override fun start() = Unit
        override fun stop() { stopped = true }
    }

    @Test
    fun `RC5-03 stopRunnerIf never stops a newer bootstrap runner installed under the same start`() {
        val owner = StartOwner()
        val parts = StartParts<Closeable, Closeable, Closeable, StubRunner>(owner)
        val gen = owner.generation.get()
        val runnerA = StubRunner()
        val runnerB = StubRunner()
        assertTrue(parts.startRunner(gen, runnerA))
        assertTrue(parts.startRunner(gen, runnerB))
        assertTrue(runnerA.stopped)
        assertFalse(runnerB.stopped)
        // Old session teardown referencing runnerA must leave runnerB untouched.
        assertFalse(parts.stopRunnerIf(gen, runnerA))
        assertFalse(runnerB.stopped)
        assertTrue(parts.stopRunnerIf(gen, runnerB))
        assertTrue(runnerB.stopped)
    }

    @Test
    fun `RC5-04 SessionSlot same-start rekey refreshes live ownership state transactionally`() {
        val slot = SessionSlot<SessionKey, String>(waitMs = 1_000)
        assertEquals(
            SessionSlot.Accept.ACCEPTED,
            slot.accept(SessionKey(1, 1), admits = { true }, joins = { it.start == 1 }) { "runner-A" },
        )
        assertEquals(
            SessionSlot.Accept.ALREADY,
            slot.accept(
                SessionKey(1, 2),
                admits = { true },
                joins = { it.start == 1 },
                refresh = { "runner-B" },
            ) { error("must not re-open") },
        )
        var observed: String? = null
        slot.withLive(SessionKey(1, 2)) { observed = it }
        assertEquals("runner-B", observed)
    }

    @Test(timeout = 5_000)
    fun `RC5-08 CaptureHandle catches RuntimeException in async stop worker and signals completion`() {
        val uncaught = AtomicReference<Throwable?>()
        val handle = CaptureHandle(inBackground = { job ->
            Thread(job, "test-mic-stop").apply {
                uncaughtExceptionHandler = Thread.UncaughtExceptionHandler { _, e -> uncaught.set(e) }
                start()
            }
        })
        assertTrue(handle.begin(start = {}, stop = { throw IllegalStateException("AudioRecord.stop failed") }))
        handle.retire()
        assertTrue("completion latch must still count down", handle.awaitStopped(3_000))
        assertEquals("worker must never escape uncaught exception", null, uncaught.get())
    }

    @Test
    fun `RC5-12 and RC5-25 short AA session evicts poisoned iPhone and iPhone fallback preserves usage recency`() {
        val app: Application = RuntimeEnvironment.getApplication()
        val prefs = app.getSharedPreferences("carplay_ksw", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()

        val calls = KswCallBack(app, object : KswCallBack.Host {
            override fun busy() = false
            override fun live(): KswSession? = null
            override fun stopped() = true
            override fun stoppedByUser() = true
            override fun arriving() = false
            override fun mayStartAndroidAuto() = false
            override fun onOtherPhone() = false
            override fun androidAutoUp() = true
            override fun onAndroidAutoDown() = false
        })
        try {
            val note = KswCallBack::class.java.getDeclaredMethod("note", String::class.java, KswSession::class.java)
                .apply { isAccessible = true }
            val iphoneOld = "020000000001"
            val iphoneNewest = "02FFFFFFFFFF"
            val androidA = "021111111111"
            val androidB = "022222222222"

            // Record older iPhone first, then lexicographically larger iPhone second.
            note.invoke(calls, iphoneOld, KswSession.CARPLAY)
            note.invoke(calls, iphoneNewest, KswSession.CARPLAY)
            // Push both iPhones out of the 2-entry recent phones list with two Android sessions.
            note.invoke(calls, androidA, KswSession.ANDROID_AUTO)
            note.invoke(calls, androidB, KswSession.ANDROID_AUTO)

            // RC5-25: fallback iPhone must be the most recently used one, NOT the alphabetically first one.
            assertEquals(iphoneNewest, calls.lastOf(iphone = true))

            // RC5-12: poison an Android MAC into iphones and end a short AA session; it must be evicted.
            prefs.edit().putStringSet("iphones", setOf(iphoneOld, iphoneNewest, androidA)).commit()
            note.invoke(calls, androidA, KswSession.ANDROID_AUTO)
            assertFalse(androidA in prefs.getStringSet("iphones", emptySet()).orEmpty())
        } finally {
            calls.stop()
        }
    }

    @Test
    fun `RC5-21 KswHandover does not fire startAndroidAuto when call fails synchronously before post-lock commit`() {
        var startedAa = 0
        val handover = KswHandover(SystemClock::elapsedRealtime, object : KswHandover.Port {
            override fun call(iphone: Boolean, done: (Boolean) -> Unit): Boolean {
                // Simulate the call-back thread answering false before press() commits its post-lock start.
                done(false)
                return true
            }
            override fun cancelCall() = Unit
            override fun knows(iphone: Boolean) = true
            override fun keepStoppedIphoneOut(ms: Long) = Unit
            override fun forOtherPhone(on: Boolean) = Unit
            override fun startAndroidAuto() { startedAa++ }
            override fun startCarPlayOnModule() = true
            override fun startClosedCarPlay() = Unit
        })
        val handled = handover.press(
            KswHandover.Seen(
                carPlayServing = false,
                iphoneOnModule = true,
                androidAutoLive = false,
                stoppedByUser = true,
                lastWasCarPlay = true,
            ),
        )
        assertFalse("failed call must not commit start", handled)
        assertEquals(0, startedAa)
        assertEquals(KswHandover.State.NONE, handover.state)
    }

    @Test
    fun `RC5-22 KswRootStep re-verifies live hotspot firewall when verifyFirewall is true`() {
        val commands = ArrayList<String>()
        val ruleCmd = "/system/xbin/su 0 sh -c '${KswRootStep.BLOCK_HOTSPOT}'"
        val adb = object : KswAdbPort {
            override fun shell(command: String): String {
                commands += command
                return when (command) {
                    "id -u" -> "2000\n"
                    "/system/xbin/su 0 id -u" -> "0\n"
                    ruleCmd -> KswRootStep.BLOCKED
                    else -> throw AssertionError("unexpected command: $command")
                }
            }
        }
        val ownedNode = KswNodeState(true, 10150, KswRootStep.MEDIA, KswRootStep.MODE)
        val mark = object : KswRootMark { override var hotspotBlocked = true }
        val outcome = KswRootStep(adb, { ownedNode }, 10150, mark, { 0L }, verifyFirewall = true).run()
        assertEquals(KswRootResult.GRANTED, outcome.result)
        assertEquals(listOf("id -u", "/system/xbin/su 0 id -u", ruleCmd), commands)
    }

    @Test
    fun `RC5-24 KswReverseCameraHack stays fail-closed on incompatible reading after confirmed reverse=1`() {
        val hold = ReverseCameraHold()
        var reading: ((Int?, Long) -> Unit)? = null
        val replayed = CopyOnWriteArrayList<Pair<ReverseCameraHold.Owed, String>>()
        hold.onRaiseOwed = { owed, cause -> replayed += owed to cause }
        val hack = KswReverseCameraHack(
            source = object : TengshiReverseSource {
                override fun start(onReading: (Int?, Long) -> Unit) { reading = onReading }
                override fun stop() = Unit
                override fun askStockScreen() = Unit
            },
            hold = hold,
            incompatible = { false },
            clock = { 10_000L },
        )
        hack.start()
        reading!!(1, 10_100L)
        hold.markOwed(opensProjection = true)
        assertTrue(hold.holds(10_100L))

        // Invalid reading while camera was confirmed active must NOT auto-raise over the camera!
        repeat(5) { idx ->
            reading(42, 10_350L + idx * 250L)
        }
        assertTrue("hold must remain closed", hold.holds(11_350L))
        assertTrue("no automatic raise over active reverse camera", replayed.isEmpty())

        // RC6-14: a valid 0 reading followed by settle releases owed raises cleanly.
        reading(0, 11_600L)
        val settledAt = 11_600L + ReverseCameraHold.RELEASE_SETTLE_MS
        reading(0, settledAt)
        assertFalse("settled valid 0 releases hold", hold.holds(settledAt))
        assertEquals(1, replayed.size)
    }

    @Test
    fun `RC7-02 KswReverseCameraHack recovers on fresh validated zero even if prior incompatible flag stayed set`() {
        val hold = ReverseCameraHold()
        var reading: ((Int?, Long) -> Unit)? = null
        val replayed = CopyOnWriteArrayList<Pair<ReverseCameraHold.Owed, String>>()
        hold.onRaiseOwed = { owed, cause -> replayed += owed to cause }
        val flagged = java.util.concurrent.atomic.AtomicBoolean(false)
        val hack = KswReverseCameraHack(
            source = object : TengshiReverseSource {
                override fun start(onReading: (Int?, Long) -> Unit) { reading = onReading }
                override fun stop() = Unit
                override fun askStockScreen() = Unit
            },
            hold = hold,
            incompatible = { flagged.get() },
            clock = { 10_000L },
        )
        hack.start()
        try {
            // Confirm active reverse camera, then simulate transient ccd transaction error (incompatible=true, value=null).
            val deliver = reading!!
            deliver(1, 10_100L)
            hold.markOwed(opensProjection = true)
            flagged.set(true)
            deliver(null, 10_350L)
            assertTrue("must remain fail-closed while reading is unavailable/incompatible", hold.holds(10_350L))
            assertTrue("must not auto-raise during error", replayed.isEmpty())

            // Valid zero readings arrive after transient error -> must record 0, honor settle, and release owed raise.
            deliver(0, 10_600L)
            assertTrue("still settling immediately after first 0", hold.holds(10_600L))
            val settledAt = 10_600L + ReverseCameraHold.RELEASE_SETTLE_MS + 100L
            deliver(0, settledAt)
            assertEquals(0, hold.lastValue)
            assertFalse("fresh settled 0 must release hold", hold.holds(settledAt))
            assertEquals("owed raise must replay once after recovery", 1, replayed.size)
        } finally {
            hack.stop()
        }
    }

    @Test(timeout = 5_000)
    fun `RC5-37 KswReverseSource shuts down a late diagnostics executor created concurrently with stop`() {
        var clock = 0L
        val factoryEntered = CountDownLatch(1)
        val releaseFactory = CountDownLatch(1)
        val created = AtomicReference<ExecutorService?>()
        val diagCalls = AtomicInteger(0)
        val reader = KswReverseReader({ key ->
            if (key == KswStatus.REVERSE) 1 else { diagCalls.incrementAndGet(); 0 }
        }, { clock })
        val source = KswReverseSource(reader, { clock }, makeDiagnostics = {
            factoryEntered.countDown()
            releaseFactory.await(5, TimeUnit.SECONDS)
            Executors.newSingleThreadExecutor { r -> Thread(r, "test-late-diag").apply { isDaemon = true } }
                .also { created.set(it) }
        })
        val worker = Executors.newSingleThreadExecutor()
        try {
            val tickThread = Thread { source.tick(worker) }.apply { start() }
            assertTrue(factoryEntered.await(5, TimeUnit.SECONDS))
            source.stop()
            releaseFactory.countDown()
            tickThread.join(3_000)
            val exec = created.get()
            assertTrue("late executor must be shut down immediately", exec != null && exec.isShutdown)
            assertEquals("no diagnostic vendor call may run after stop", 0, diagCalls.get())
        } finally {
            worker.shutdownNow()
            created.get()?.shutdownNow()
        }
    }

    @Test(timeout = 10_000)
    fun `RC5-10 KswAdbClient rejects WRTE before OKAY and repeated AUTH loops deterministically`() {
        val crypto = AdbCrypto.generateAdbKeyPair()
        fun frame(cmd: Int, arg0: Int, arg1: Int, payload: ByteArray = ByteArray(0)): ByteArray {
            var sum = 0
            for (b in payload) sum += b.toInt() and 0xff
            val hdr = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(cmd).putInt(arg0).putInt(arg1).putInt(payload.size).putInt(sum).putInt(cmd.inv()).array()
            return hdr + payload
        }

        // Case 1: adbd sends WRTE before OKAY -> rejected immediately.
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            val t = Thread {
                server.accept().use { s ->
                    val input = s.getInputStream()
                    AdbProtocol.AdbMessage.parseAdbMessage(input) // CNXN
                    s.getOutputStream().write(frame(AdbProtocol.CMD_CNXN, AdbProtocol.CONNECT_VERSION, AdbProtocol.CONNECT_MAXDATA, "device::\u0000".toByteArray()))
                    s.getOutputStream().flush()
                    AdbProtocol.AdbMessage.parseAdbMessage(input) // OPEN
                    s.getOutputStream().write(frame(AdbProtocol.CMD_WRTE, 99, 1, "bad".toByteArray()))
                    s.getOutputStream().flush()
                }
            }.apply { isDaemon = true; start() }
            val client = KswAdbClient(crypto, port = server.localPort, replyTimeoutMs = 2_000, approvalTimeoutMs = 2_000, commandDeadlineMs = 3_000)
            assertThrows(IOException::class.java) { client.shell("id -u") }
            t.join(2_000)
        }

        // Case 2: adbd repeats AUTH_TYPE_TOKEN 3 times -> rejected after public key without hanging.
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            val t = Thread {
                server.accept().use { s ->
                    val input = s.getInputStream()
                    AdbProtocol.AdbMessage.parseAdbMessage(input) // CNXN
                    repeat(3) {
                        s.getOutputStream().write(frame(AdbProtocol.CMD_AUTH, AdbProtocol.AUTH_TYPE_TOKEN, 0, ByteArray(20) { 1 }))
                        s.getOutputStream().flush()
                        if (it < 2) AdbProtocol.AdbMessage.parseAdbMessage(input)
                    }
                }
            }.apply { isDaemon = true; start() }
            val client = KswAdbClient(crypto, port = server.localPort, replyTimeoutMs = 2_000, approvalTimeoutMs = 2_000, commandDeadlineMs = 3_000)
            assertThrows(IOException::class.java) { client.shell("id -u") }
            t.join(2_000)
        }

        // Case 3 (RC5-10 reproduced): trickling 1 byte every 50 ms must still abort on the 300 ms absolute deadline.
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            val t = Thread {
                try {
                    server.accept().use { s ->
                        val input = s.getInputStream()
                        AdbProtocol.AdbMessage.parseAdbMessage(input) // CNXN
                        val reply = frame(AdbProtocol.CMD_CNXN, AdbProtocol.CONNECT_VERSION, AdbProtocol.CONNECT_MAXDATA, "device::\u0000".toByteArray())
                        for (b in reply) {
                            Thread.sleep(50)
                            s.getOutputStream().write(b.toInt() and 0xff)
                            s.getOutputStream().flush()
                        }
                    }
                } catch (_: Exception) {
                }
            }.apply { isDaemon = true; start() }
            val client = KswAdbClient(crypto, port = server.localPort, replyTimeoutMs = 300, approvalTimeoutMs = 300, commandDeadlineMs = 300)
            val startMs = System.nanoTime() / 1_000_000L
            assertThrows(IOException::class.java) { client.shell("id -u") }
            val elapsedMs = System.nanoTime() / 1_000_000L - startMs
            assertTrue("trickling peer must abort near 300 ms deadline, took ${elapsedMs}ms", elapsedMs < 800L)
            t.interrupt()
            t.join(2_000)
        }
    }
}
