// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.connection.carplaynative.wireless

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.Context
import android.content.SharedPreferences
import com.andrerinas.openheadunit.connection.carplaybox.BoxAudioSink
import com.andrerinas.openheadunit.connection.carplaybox.BoxVideoSink
import com.andrerinas.openheadunit.connection.carplaynative.BoxGate
import com.andrerinas.openheadunit.connection.carplaynative.CarPlaySigner
import com.andrerinas.openheadunit.connection.carplaynative.ksw.KswModule
import com.andrerinas.openheadunit.connection.carplaynative.usb.BlockingDuplexByteStream
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import java.io.Closeable
import java.io.File
import java.net.NetworkInterface
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Deterministic unit & real-boundary integration tests verifying CarPlay start-generation ownership invariants:
 * - Early generation admission fires before blocking waits.
 * - Retiring an owned start generation wakes a blocked `Kick.await` immediately.
 * - Retiring a stale generation never stops or clears a newer admitted start.
 * - R4-13 / R4-14: Real [CarPlayWirelessManager.connectToPhone] and [CarPlayWirelessManager.start] carry
 *   a single generation G throughout nudge, KSW module release, and explicit BT iAP2 dial, never disturbing
 *   or capturing a replacement generation G+1 after G is retired.
 */
class CarPlayExecutiveStartRetirementTest {

    private val managersToClose = ArrayList<CarPlayWirelessManager>()
    private val tempDirs = ArrayList<File>()

    @After
    fun tearDown() {
        managersToClose.asReversed().forEach { runCatching { it.stopAll() } }
        managersToClose.clear()
        tempDirs.forEach { runCatching { it.deleteRecursively() } }
        tempDirs.clear()
    }

    private class FakeRunner : StartParts.Runner {
        @Volatile var stopped = false
        override fun start() = Unit
        override fun stop() { stopped = true }
    }

    private class BlockingTestStream : BlockingDuplexByteStream {
        val closed = AtomicBoolean(false)
        private val closedLatch = CountDownLatch(1)

        override fun send(bytes: ByteArray) = Unit

        override fun recv(maxBytes: Int, timeoutMs: Long): ByteArray? {
            if (closed.get()) return ByteArray(0)
            closedLatch.await(timeoutMs.coerceAtLeast(1L), TimeUnit.MILLISECONDS)
            return if (closed.get()) ByteArray(0) else null
        }

        override fun close() {
            closed.set(true)
            closedLatch.countDown()
        }
    }

    private class DummySigner : CarPlaySigner {
        override fun protocolMajor(): Int = 3
        override fun certificate(): ByteArray = byteArrayOf(0x30, 0x03, 0x01, 0x01, 0x00)
        override fun sign(challenge: ByteArray): ByteArray = ByteArray(64) { 1 }
    }

    private fun newManager(
        aaSessionLive: () -> Boolean = { false },
        networkInterfaces: () -> List<NetworkInterface>? = { emptyList() },
    ): CarPlayWirelessManager {
        val dir = File(System.getProperty("java.io.tmpdir"), "cp-exec-retire-${System.nanoTime()}").apply {
            mkdirs()
            tempDirs.add(this)
        }
        val editor = mock<SharedPreferences.Editor>()
        whenever(editor.putString(any(), anyOrNull())).thenReturn(editor)
        whenever(editor.putStringSet(any(), anyOrNull())).thenReturn(editor)
        val prefs = mock<SharedPreferences>()
        whenever(prefs.getStringSet(any(), anyOrNull())).thenReturn(mutableSetOf())
        whenever(prefs.getString(any(), anyOrNull())).thenReturn(null)
        whenever(prefs.edit()).thenReturn(editor)

        val context = mock<Context>()
        whenever(context.applicationContext).thenReturn(context)
        whenever(context.filesDir).thenReturn(dir)
        whenever(context.noBackupFilesDir).thenReturn(dir)
        whenever(context.getSharedPreferences(any<String>(), any<Int>())).thenReturn(prefs)
        whenever(context.getSystemService(any<String>())).thenReturn(null)

        val video = mock<BoxVideoSink>()
        val audio = mock<BoxAudioSink>()
        val gate = object : BoxGate {
            override fun begin(what: String, aaSessionLive: Boolean): Boolean = true
            override fun end() = Unit
        }
        return CarPlayWirelessManager(
            context = context,
            video = video,
            audio = audio,
            gate = gate,
            aaSessionLive = aaSessionLive,
            displaySize = { 1280 to 720 },
            densityDpi = { 160 },
            onRaiseScreen = {},
            clock = { 10_000L },
            networkInterfaces = networkInterfaces,
        ).also { managersToClose.add(it) }
    }

    private fun mockBondedAdapter(
        mac: String,
        onBondedDevices: () -> Unit = {},
    ): Pair<BluetoothAdapter, BluetoothDevice> {
        val device = mock<BluetoothDevice>()
        whenever(device.address).thenReturn(mac)
        whenever(device.name).thenReturn("Test iPhone")
        val adapter = mock<BluetoothAdapter>()
        doAnswer {
            onBondedDevices()
            setOf(device)
        }.whenever(adapter).bondedDevices
        return adapter to device
    }

    @Test
    fun `retiring owned start generation wakes group wait immediately`() {
        val generation = AtomicInteger(0)
        val owner = StartOwner(generation)
        val parts = StartParts<Closeable, Closeable, Closeable, FakeRunner>(owner)
        val running = AtomicBoolean(false)
        val kick = Kick()

        val reportedGen = AtomicInteger(-1)
        val admitted = owner.admitStart(running)
        assertNotNull(admitted)
        val startGen = admitted!!
        reportedGen.set(startGen)

        val waiting = CountDownLatch(1)
        val exited = CountDownLatch(1)
        val waiter = Thread {
            val seen = kick.seen()
            waiting.countDown()
            kick.await(seen, 5_000L) { owner.isCurrent(startGen) }
            exited.countDown()
        }.apply { isDaemon = true; start() }

        assertTrue("waiter should enter await", waiting.await(1, TimeUnit.SECONDS))

        val retired = parts.retire(onlyIf = reportedGen.get()) {
            running.set(false)
            kick.kick()
        }
        assertNotNull("owned start must retire", retired)
        assertTrue("kick must wake waiter promptly without waiting 5s", exited.await(1, TimeUnit.SECONDS))
        assertFalse("stopped start must no longer be current", owner.isCurrent(startGen))
        assertFalse("running flag must be cleared", running.get())
        waiter.join(1_000L)
    }

    @Test
    fun `stale generation retirement leaves newer admitted start untouched`() {
        val generation = AtomicInteger(0)
        val owner = StartOwner(generation)
        val parts = StartParts<Closeable, Closeable, Closeable, FakeRunner>(owner)
        val running = AtomicBoolean(false)
        val kick = Kick()

        val firstGen = owner.admitStart(running)!!
        val firstRetired = parts.retire(onlyIf = firstGen) {
            running.set(false)
            kick.kick()
        }
        assertNotNull(firstRetired)

        val secondGen = owner.admitStart(running)!!
        assertTrue("second generation must advance", secondGen > firstGen)
        val runner = FakeRunner()
        assertTrue(parts.startRunner(secondGen, runner))

        val staleRetire = parts.retire(onlyIf = firstGen) {
            running.set(false)
            kick.kick()
        }
        assertNull("stale retirement must not affect newer start", staleRetire)
        assertTrue("newer start must remain current", owner.isCurrent(secondGen))
        assertTrue("newer start must remain running", running.get())
        assertEquals(runner, parts.runner)
        assertFalse("newer runner must not be stopped", runner.stopped)
    }

    @Test
    fun `AUD-02 wakeWaiters wakes predicate waiter without breaking outer backoff seen token`() {
        val kick = Kick()
        val outerSeen = kick.seen()
        val done = AtomicBoolean(false)
        val innerEntered = CountDownLatch(1)
        val innerExited = CountDownLatch(1)

        val waiter = Thread {
            val innerSeen = kick.seen()
            innerEntered.countDown()
            kick.await(innerSeen, 5_000L) { !done.get() }
            innerExited.countDown()
        }.apply { isDaemon = true; start() }

        assertTrue("inner waiter should enter await", innerEntered.await(1, TimeUnit.SECONDS))
        done.set(true)
        kick.wakeWaiters()
        assertTrue("wakeWaiters must wake inner waiter promptly", innerExited.await(1, TimeUnit.SECONDS))
        assertEquals("wakeWaiters must NOT advance external kick count", outerSeen, kick.seen())

        // Outer retry backoff still waits for the full requested duration when no real kick occurred.
        val startedNs = System.nanoTime()
        val wokenByExternal = kick.await(outerSeen, 150L) { true }
        val elapsedMs = (System.nanoTime() - startedNs) / 1_000_000L
        assertFalse("outer backoff must time out instead of returning immediately", wokenByExternal)
        assertTrue("outer backoff must wait close to requested 150ms (was ${elapsedMs}ms)", elapsedMs >= 100L)

        // A real external kick advances count and wakes immediately.
        kick.kick()
        assertTrue("real kick must advance seen token", kick.seen() != outerSeen)
        assertTrue("await with stale seen token returns woken immediately after real kick", kick.await(outerSeen, 5_000L) { true })
        waiter.join(1_000L)
    }

    @Test
    fun `AUD-03 admitOrCurrent never returns success without live generation after stop`() {
        val generation = AtomicInteger(0)
        val owner = StartOwner(generation)
        val parts = StartParts<Closeable, Closeable, Closeable, FakeRunner>(owner)
        val running = AtomicBoolean(false)

        val (gen1, existing1) = owner.admitOrCurrent(running)
        assertNotNull(gen1)
        assertNull(existing1)
        assertNotNull(parts.retire(onlyIf = gen1!!) { running.set(false) })

        // Stopped: admitOrCurrent atomically admits a fresh generation and invokes onAdmit once.
        val onAdmitCalls = AtomicInteger(0)
        val (admittedAfterStop, existingAfterStop) = owner.admitOrCurrent(running) {
            onAdmitCalls.incrementAndGet()
        }
        assertNotNull("when stopped, admitOrCurrent admits the new generation", admittedAfterStop)
        assertNull("no stale existingGen captured", existingAfterStop)
        assertEquals("onAdmit runs once when newly admitted", 1, onAdmitCalls.get())
        assertTrue("new generation advances beyond gen1", admittedAfterStop!! > gen1)

        // Already running: admitOrCurrent returns (null, activeGen) without invoking onAdmit.
        val (secondAdmitted, reusedGen) = owner.admitOrCurrent(running) {
            onAdmitCalls.incrementAndGet()
        }
        assertNull("already running start is not double-admitted", secondAdmitted)
        assertEquals("admitOrCurrent captures exact active generation", admittedAfterStop, reusedGen)
        assertEquals("onAdmit must not run when reusing an active start", 1, onAdmitCalls.get())

        // After retiring admittedAfterStop, another call admits a newer generation instead of reusing it.
        assertNotNull(parts.retire(onlyIf = admittedAfterStop) { running.set(false) })
        val (gen3, existing3) = owner.admitOrCurrent(running)
        assertNotNull("after stop, a fresh generation is admitted", gen3)
        assertNull("retired generation is never reused", existing3)
        assertTrue("gen3 advances beyond admittedAfterStop", gen3!! > admittedAfterStop)
    }

    @Test
    fun `H-04 teardown runs onBeforeUserExit outside SessionSlot lock and before stopAll and onSessionEndedKey`() {
        val slot = SessionSlot<SessionKey, String>()
        val key = SessionKey(start = 7, connection = 1)
        val liveTag = "cp-session-7-1"
        assertEquals(
            SessionSlot.Accept.ACCEPTED,
            slot.accept(key = key, admits = { true }, open = { liveTag }),
        )

        val events = mutableListOf<String>()
        var capturedTag: String? = null
        val otherThreadAcquiredSlotLock = AtomicBoolean(false)
        val releaseTeardown = CountDownLatch(1)
        val insideUserExit = CountDownLatch(1)
        var userExitTagSeen: String? = null

        val ender = Thread {
            val ended = slot.end(
                which = { it == key },
                taken = {
                    capturedTag = liveTag
                    events += "taken"
                },
            ) { _, tag ->
                // Mirrors CarPlayWirelessManager.endSession(): invoke onBeforeUserExit immediately
                // after SessionSlot.lock is released, before disconnect / stopAll / onSessionEndedKey.
                userExitTagSeen = capturedTag
                events += "onBeforeUserExit"
                insideUserExit.countDown()
                assertTrue(releaseTeardown.await(2, TimeUnit.SECONDS))
                events += "disconnect"
                events += "stopAll"
                events += "onSessionEndedKey:$tag"
            }
            assertTrue(ended)
        }.apply { isDaemon = true; start() }

        assertTrue("teardown must enter onBeforeUserExit", insideUserExit.await(1, TimeUnit.SECONDS))

        // Verify SessionSlot.lock is NOT held while onBeforeUserExit is running:
        // slot.start acquires SessionSlot.lock and must return null immediately.
        val probe = Thread {
            assertNull(slot.start)
            assertFalse(slot.isLive(key))
            otherThreadAcquiredSlotLock.set(true)
        }.apply { isDaemon = true; start() }

        probe.join(1_000L)
        assertTrue("SessionSlot.lock must be free during onBeforeUserExit", otherThreadAcquiredSlotLock.get())

        releaseTeardown.countDown()
        ender.join(1_000L)

        assertEquals(liveTag, userExitTagSeen)
        assertEquals(
            listOf("taken", "onBeforeUserExit", "disconnect", "stopAll", "onSessionEndedKey:$liveTag"),
            events,
        )
    }

    // -------------------------------------------------------------------------
    // R4-13 / R4-14: Real CarPlayWirelessManager boundary generation scoping
    // -------------------------------------------------------------------------

    @Test
    fun `R4-13 connectToPhone barrier right after onStartGeneration retires G and never disturbs or captures G+1`() {
        val targetMac = "AA:BB:CC:DD:EE:FF"
        val manager = newManager()
        val (adapter, _) = mockBondedAdapter(targetMac)
        manager.bluetoothAdapterProvider = { adapter }

        val mdnsG = mock<CarPlayMdnsResponder>()
        val btG = mock<CarPlayBluetoothIap2>()
        val moduleG = mock<KswModule>()
        val streamG = BlockingTestStream()
        val genG = manager.installActiveGenerationForTest(
            mdns = mdnsG,
            bluetooth = btG,
            module = moduleG,
            runnerStream = streamG,
            runnerSigner = DummySigner(),
        )

        val mdnsG1 = mock<CarPlayMdnsResponder>()
        val btG1 = mock<CarPlayBluetoothIap2>()
        val moduleG1 = mock<KswModule>()
        val streamG1 = BlockingTestStream()
        val genG1 = AtomicInteger(-1)
        val reported = AtomicInteger(-1)

        val result = manager.connectToPhone(targetMac) { g ->
            reported.set(g)
            // Stop/start barrier right after onStartGeneration(G): retire G and admit replacement G+1.
            assertTrue("G must retire cleanly", manager.stopExecutiveStart(g))
            genG1.set(
                manager.installActiveGenerationForTest(
                    mdns = mdnsG1,
                    bluetooth = btG1,
                    module = moduleG1,
                    runnerStream = streamG1,
                    runnerSigner = DummySigner(),
                ),
            )
        }

        assertEquals("connectToPhone must report original generation G", genG, reported.get())
        assertTrue("replacement generation must advance beyond G", genG1.get() > genG)
        assertFalse("older connectToPhone must fail once G is retired", result)
        assertEquals("G+1 must remain the active generation", genG1.get(), manager.currentStartGeneration)
        assertTrue("G+1 must remain listening", manager.isListening)
        assertTrue("G's runner was stopped by retirement of G", streamG.closed.get())
        assertFalse("G+1's runner must NOT be stopped by older connectToPhone", streamG1.closed.get())
        assertTrue("G+1's runner must remain installed", manager.hasActiveRunnerForTest())
        verify(mdnsG1, never()).resetDiscovery()
        verify(moduleG1, never()).release()
        verify(btG1, never()).connectTo(any())
        verify(adapter, never()).bondedDevices
    }

    @Test
    fun `R4-13 connectToPhone barrier after owner isCurrent inside Wi-Fi Direct readiness never touches or captures G+1`() {
        val targetMac = "11:22:33:44:55:66"
        val barrierFired = AtomicBoolean(false)
        val mdnsG1 = mock<CarPlayMdnsResponder>()
        val btG1 = mock<CarPlayBluetoothIap2>()
        val moduleG1 = mock<KswModule>()
        val streamG1 = BlockingTestStream()
        val genG1 = AtomicInteger(-1)
        lateinit var manager: CarPlayWirelessManager
        var genG = -1

        manager = newManager(
            networkInterfaces = {
                if (barrierFired.compareAndSet(false, true)) {
                    // Fires INSIDE ensureWifiDirectApReady(G), AFTER onStartGeneration(G) and the initial isCurrent(G) check!
                    assertTrue("G must retire cleanly", manager.stopExecutiveStart(genG))
                    genG1.set(
                        manager.installActiveGenerationForTest(
                            mdns = mdnsG1,
                            bluetooth = btG1,
                            module = moduleG1,
                            linkConfig = CarPlayWirelessManager.LinkConfig(CarPlayWirelessLink.WIFI_DIRECT, "", ""),
                            runnerStream = streamG1,
                            runnerSigner = DummySigner(),
                        ),
                    )
                }
                emptyList()
            },
        )
        val (adapter, _) = mockBondedAdapter(targetMac)
        manager.bluetoothAdapterProvider = { adapter }

        val mdnsG = mock<CarPlayMdnsResponder>()
        val btG = mock<CarPlayBluetoothIap2>()
        val moduleG = mock<KswModule>()
        val streamG = BlockingTestStream()
        genG = manager.installActiveGenerationForTest(
            mdns = mdnsG,
            bluetooth = btG,
            module = moduleG,
            linkConfig = CarPlayWirelessManager.LinkConfig(CarPlayWirelessLink.WIFI_DIRECT, "", ""),
            runnerStream = streamG,
            runnerSigner = DummySigner(),
        )

        val reported = AtomicInteger(-1)
        val result = manager.connectToPhone(targetMac) { reported.set(it) }

        assertTrue("Wi-Fi Direct readiness barrier must have fired", barrierFired.get())
        assertEquals(genG, reported.get())
        assertTrue(genG1.get() > genG)
        assertFalse("stale connectToPhone must return false after G is replaced", result)
        assertEquals(genG1.get(), manager.currentStartGeneration)
        assertFalse("G+1's runner must NOT be stopped", streamG1.closed.get())
        assertTrue("G+1's runner must remain installed", manager.hasActiveRunnerForTest())
        verify(mdnsG1, never()).resetDiscovery()
        verify(moduleG1, never()).release()
        verify(btG1, never()).connectTo(any())
        verify(adapter, never()).bondedDevices
    }

    @Test
    fun `R4-13 stale nudgeReconnectFor, releaseModuleFor, and start reuse barrier never disturb replacement generation`() {
        val manager = newManager()
        val mdnsG = mock<CarPlayMdnsResponder>()
        val moduleG = mock<KswModule>()
        val streamG = BlockingTestStream()
        val genG = manager.installActiveGenerationForTest(
            mdns = mdnsG,
            module = moduleG,
            runnerStream = streamG,
            runnerSigner = DummySigner(),
        )

        assertTrue(manager.stopExecutiveStart(genG))
        val mdnsG1 = mock<CarPlayMdnsResponder>()
        val moduleG1 = mock<KswModule>()
        val streamG1 = BlockingTestStream()
        val genG1 = manager.installActiveGenerationForTest(
            mdns = mdnsG1,
            module = moduleG1,
            runnerStream = streamG1,
            runnerSigner = DummySigner(),
        )

        // Direct stale generation-scoped nudge & release must be complete no-ops against G+1.
        assertFalse("stale nudgeReconnectFor(G) must return false", manager.nudgeReconnectFor(genG))
        assertFalse("stale releaseModuleFor(G) must return false", manager.releaseModuleFor(genG))
        assertFalse("G+1's runner must remain untouched", streamG1.closed.get())
        assertTrue("G+1's runner must remain installed", manager.hasActiveRunnerForTest())
        verify(mdnsG1, never()).resetDiscovery()
        verify(moduleG1, never()).release()

        // start() reuse path with barrier right inside onStartGeneration(G+1) retiring G+1 and admitting G+2.
        val mdnsG2 = mock<CarPlayMdnsResponder>()
        val moduleG2 = mock<KswModule>()
        val streamG2 = BlockingTestStream()
        val genG2 = AtomicInteger(-1)
        val startResult = manager.start { g ->
            assertEquals(genG1, g)
            assertTrue(manager.stopExecutiveStart(g))
            genG2.set(
                manager.installActiveGenerationForTest(
                    mdns = mdnsG2,
                    module = moduleG2,
                    runnerStream = streamG2,
                    runnerSigner = DummySigner(),
                ),
            )
        }

        assertFalse("retired start() reuse must return false", startResult)
        assertEquals(genG2.get(), manager.currentStartGeneration)
        assertFalse("G+2's runner must NOT be stopped", streamG2.closed.get())
        assertTrue("G+2's runner must remain installed", manager.hasActiveRunnerForTest())
        verify(mdnsG2, never()).resetDiscovery()
        verify(moduleG2, never()).release()
    }

    @Test
    fun `R4-13 explicit BT dial thread fenced to G never dials G or G+1 when G is retired mid-lookup`() {
        val targetMac = "DE:AD:BE:EF:00:01"
        val manager = newManager()
        val mdnsG = mock<CarPlayMdnsResponder>()
        val btG = mock<CarPlayBluetoothIap2>()
        val moduleG = mock<KswModule>()
        val streamG = BlockingTestStream()
        val genG = manager.installActiveGenerationForTest(
            mdns = mdnsG,
            bluetooth = btG,
            module = moduleG,
            runnerStream = streamG,
            runnerSigner = DummySigner(),
        )

        val mdnsG1 = mock<CarPlayMdnsResponder>()
        val btG1 = mock<CarPlayBluetoothIap2>()
        val moduleG1 = mock<KswModule>()
        val streamG1 = BlockingTestStream()
        val genG1 = AtomicInteger(-1)
        val lookupRan = CountDownLatch(1)

        val (adapter, _) = mockBondedAdapter(targetMac) {
            // Runs on carplay-bt-explicit right before the connectTo fence check.
            assertTrue("G must retire while dial thread looks up bonded devices", manager.stopExecutiveStart(genG))
            genG1.set(
                manager.installActiveGenerationForTest(
                    mdns = mdnsG1,
                    bluetooth = btG1,
                    module = moduleG1,
                    runnerStream = streamG1,
                    runnerSigner = DummySigner(),
                ),
            )
            lookupRan.countDown()
        }
        manager.bluetoothAdapterProvider = { adapter }

        assertTrue("connectToPhone started dial thread while G was still current", manager.connectToPhone(targetMac))
        assertTrue("explicit dial thread must reach bondedDevices", lookupRan.await(2, TimeUnit.SECONDS))
        // Allow the dial thread to finish its post-lookup guard and exit cleanly.
        Thread.sleep(150L)

        assertTrue("replacement generation must be active", genG1.get() > genG)
        assertEquals(genG1.get(), manager.currentStartGeneration)
        verify(btG, never()).connectTo(any())
        verify(btG1, never()).connectTo(any())
        assertFalse("G+1's runner must remain untouched", streamG1.closed.get())
        verify(mdnsG1, never()).resetDiscovery()
        verify(moduleG1, never()).release()
    }

    @Test
    fun `R4-13 connectToPhone happy path nudges, releases, and dials current generation G`() {
        val targetMac = "AA:11:22:33:44:55"
        val manager = newManager()
        val (adapter, device) = mockBondedAdapter(targetMac)
        manager.bluetoothAdapterProvider = { adapter }

        val mdnsG = mock<CarPlayMdnsResponder>()
        val btG = mock<CarPlayBluetoothIap2>()
        val dialed = CountDownLatch(1)
        doAnswer {
            dialed.countDown()
            true
        }.whenever(btG).connectTo(device)
        val moduleG = mock<KswModule>()
        val streamG = BlockingTestStream()
        val genG = manager.installActiveGenerationForTest(
            mdns = mdnsG,
            bluetooth = btG,
            module = moduleG,
            runnerStream = streamG,
            runnerSigner = DummySigner(),
        )

        val reported = AtomicInteger(-1)
        assertTrue(manager.connectToPhone(targetMac) { reported.set(it) })
        assertEquals(genG, reported.get())
        assertTrue("explicit dial must invoke btG.connectTo(device)", dialed.await(2, TimeUnit.SECONDS))
        assertTrue("current generation's stale runner was nudged/stopped", streamG.closed.get())
        verify(mdnsG).resetDiscovery()
        verify(moduleG).release()
        verify(btG).connectTo(device)
    }
}
