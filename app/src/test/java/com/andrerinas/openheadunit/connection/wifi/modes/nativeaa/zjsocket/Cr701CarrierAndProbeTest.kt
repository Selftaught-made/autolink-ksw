// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.connection.wifi.modes.nativeaa.zjsocket

import android.app.Application
import com.andrerinas.openheadunit.connection.carplaynative.ksw.Cr701SocketSafetyTest
import com.andrerinas.openheadunit.connection.carplaynative.ksw.ZjSocketKeeper
import com.andrerinas.openheadunit.connection.carplaynative.ksw.ZjSocketOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * CR7-01 tests for direct-dial [ZjSocketCarrier] and [ZjSocketProbe]:
 * with a phone bound on the vendor daemon, neither ever closes the only open socket.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [29])
class Cr701CarrierAndProbeTest {

    @After
    fun tearDown() {
        ZjSocketProbe.existsForTest = null
        ZjSocketProbe.dialForTest = null
        ZjSocketKeeper.resetForTest()
    }

    @Test
    fun `ZjSocketProbe answers CONNECTS while keeper holds and keeps its own socket without closing under bound phone`() {
        val daemon = Cr701SocketSafetyTest.GocsdkDaemon()
        val phone = Cr701SocketSafetyTest.GocsdkDaemon.Phone(false, "BA9876543210")
        val dialCount = AtomicInteger(0)
        ZjSocketKeeper.schedulerForTest = { delayMs, task -> daemon.at(delayMs, task) }
        ZjSocketProbe.existsForTest = { true }
        ZjSocketProbe.dialForTest = {
            dialCount.incrementAndGet()
            ZjSocketProbe.ProbeDialResult(daemon.open(), ZjSocketPolicy.Outcome.CONNECTS, "connected")
        }
        try {
            // 1. First probe connects, hands socket to keeper (never closes directly).
            val first = ZjSocketProbe.measure()
            assertEquals(ZjSocketPolicy.Outcome.CONNECTS, first.outcome)
            assertEquals(1, dialCount.get())
            assertTrue("probe must hand socket to ZjSocketKeeper", ZjSocketKeeper.holding)
            assertFalse("probe must not close its socket", daemon.allSockets.single().closedByClient)

            // Phone binds and sends bytes on the kept socket -> 0 crashes!
            daemon.connect(phone)
            daemon.fromPhone(phone, 9)
            daemon.tick()
            assertNull("phone sending on probe-kept socket must not crash gocsdk", daemon.crash)

            // 2. While keeper holds a live socket, probe answers CONNECTS without dialing again.
            val second = ZjSocketProbe.measure()
            assertEquals(ZjSocketPolicy.Outcome.CONNECTS, second.outcome)
            assertEquals("must not dial a second socket while keeper holds one", 1, dialCount.get())
            assertFalse(ZjSocketOwner.held)
        } finally {
            ZjSocketKeeper.resetForTest()
            daemon.closeAllSockets()
        }
    }

    @Test
    fun `ZjSocketCarrier direct dial keeps socket via ZjSocketKeeper on normal exit, exception, and close`() = runBlocking {
        val tempFile = File.createTempFile("zj-cr701-carrier-", ".sock").apply { deleteOnExit() }
        val daemon = Cr701SocketSafetyTest.GocsdkDaemon()
        val phone = Cr701SocketSafetyTest.GocsdkDaemon.Phone(false, "BA9876543210")
        ZjSocketKeeper.schedulerForTest = { delayMs, task -> daemon.at(delayMs, task) }
        try {
            // Case A: normal exit from serve -> socket handed to keeper, never closed while phone bound.
            val running = AtomicBoolean(true)
            val served = CountDownLatch(1)
            val dialCount = AtomicInteger(0)
            val carrier = ZjSocketCarrier(
                socketPath = tempFile.absolutePath,
                serve = { link ->
                    daemon.connect(phone)
                    link.output.write(byteArrayOf(1, 2, 3))
                    served.countDown()
                    running.set(false)
                },
                isRunning = { running.get() },
                isSessionConnected = { false },
                isHandshakeInFlight = { false },
                isSettling = { false },
                mayServeHandshake = { true },
                onPhoneEvidence = {},
                servedRefusals = { 0 },
            ).apply {
                directDialForTest = {
                    dialCount.incrementAndGet()
                    ZjSocketCarrier.DirectDialResult(daemon.open(), ZjSocketPolicy.Outcome.CONNECTS, "connected")
                }
            }
            val job = launch(Dispatchers.IO) { carrier.run() }
            assertTrue("carrier must serve direct link", served.await(5, TimeUnit.SECONDS))
            job.join()

            assertEquals(1, dialCount.get())
            assertTrue("carrier must hand direct socket to keeper on normal exit", ZjSocketKeeper.holding)
            assertFalse("only open socket must not be closed", daemon.allSockets.last().closedByClient)
            daemon.fromPhone(phone, 9)
            daemon.tick()
            assertNull("bound phone sending after carrier exit must not crash gocsdk", daemon.crash)
            assertFalse("owner released after exit", ZjSocketOwner.held)

            // Case B: carrier.close() while serving -> socket handed to keeper, never closed directly.
            val running2 = AtomicBoolean(true)
            val insideServe = CountDownLatch(1)
            val carrier2 = ZjSocketCarrier(
                socketPath = tempFile.absolutePath,
                serve = { _ ->
                    daemon.connect(phone)
                    insideServe.countDown()
                    try {
                        delay(10_000L)
                    } catch (e: CancellationException) {
                        throw e
                    }
                },
                isRunning = { running2.get() },
                isSessionConnected = { false },
                isHandshakeInFlight = { false },
                isSettling = { false },
                mayServeHandshake = { true },
                onPhoneEvidence = {},
                servedRefusals = { 0 },
            ).apply {
                directDialForTest = {
                    ZjSocketCarrier.DirectDialResult(daemon.open(), ZjSocketPolicy.Outcome.CONNECTS, "connected")
                }
            }
            val job2 = launch(Dispatchers.IO) { carrier2.run() }
            assertTrue("carrier2 must enter serve", insideServe.await(5, TimeUnit.SECONDS))
            // Advance daemon clock 300ms so the FIRST socket (replaced by carrier2's newerOpened) closes cleanly.
            daemon.now += ZjSocketKeeper.CLOSE_AFTER_MS
            daemon.tick()
            assertTrue("old socket closed 300ms after newer socket opened", daemon.allSockets[0].closedByClient)

            // Now close carrier2 while phone is bound on socket #2!
            carrier2.close()
            job2.cancelAndJoin()
            assertTrue("carrier2 close() must hand socket #2 to keeper", ZjSocketKeeper.holding)
            assertFalse("socket #2 must stay open under bound phone", daemon.allSockets[1].closedByClient)
            daemon.fromPhone(phone, 9)
            daemon.tick()
            assertNull("bound phone sending after carrier2.close() must not crash gocsdk", daemon.crash)
        } finally {
            ZjSocketKeeper.resetForTest()
            daemon.closeAllSockets()
            tempFile.delete()
        }
    }

    @Test
    fun `ZjSocketCarrier not-published path hands socket to keeper without closing`() = runBlocking {
        val tempFile = File.createTempFile("zj-cr701-unpub-", ".sock").apply { deleteOnExit() }
        val daemon = Cr701SocketSafetyTest.GocsdkDaemon()
        val phone = Cr701SocketSafetyTest.GocsdkDaemon.Phone(false, "BA9876543210")
        ZjSocketKeeper.schedulerForTest = { delayMs, task -> daemon.at(delayMs, task) }
        val running = AtomicBoolean(true)
        try {
            val carrier = ZjSocketCarrier(
                socketPath = tempFile.absolutePath,
                serve = { error("must not serve unpublished stream") },
                isRunning = { running.get() },
                isSessionConnected = { false },
                isHandshakeInFlight = { false },
                isSettling = { false },
                mayServeHandshake = { true },
                onPhoneEvidence = {},
                servedRefusals = { 0 },
            ).apply {
                directDialForTest = {
                    val s = daemon.open()
                    daemon.connect(phone)
                    // Flip running=false BEFORE dialDirectStream returns so published == false!
                    running.set(false)
                    ZjSocketCarrier.DirectDialResult(s, ZjSocketPolicy.Outcome.CONNECTS, "connected")
                }
            }
            val job = launch(Dispatchers.IO) { carrier.run() }
            job.join()

            assertTrue("unpublished direct socket must go to keeper", ZjSocketKeeper.holding)
            assertFalse("unpublished socket must stay open", daemon.allSockets.single().closedByClient)
            daemon.fromPhone(phone, 9)
            daemon.tick()
            assertNull("phone sending after unpublished exit must not crash gocsdk", daemon.crash)
            assertFalse("owner released on unpublished exit", ZjSocketOwner.held)
        } finally {
            ZjSocketKeeper.resetForTest()
            daemon.closeAllSockets()
            tempFile.delete()
        }
    }
}
