// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.connection.carplaynative.wireless

import android.app.Application
import android.os.Build
import com.andrerinas.openheadunit.connection.carplaybox.BoxAudioSink
import com.andrerinas.openheadunit.connection.carplaybox.BoxVideoSink
import com.andrerinas.openheadunit.connection.carplaybox.CarPlayBoxAudioFormat
import com.andrerinas.openheadunit.connection.carplaynative.BoxGate
import com.andrerinas.openheadunit.connection.carplaynative.CarPlayNativeOptions
import com.andrerinas.openheadunit.connection.carplaynative.CarPlaySigner
import com.andrerinas.openheadunit.connection.carplaynative.airplay.AirPlayIdentity
import com.andrerinas.openheadunit.connection.carplaynative.airplay.AirPlayServer
import com.andrerinas.openheadunit.connection.carplaynative.airplay.InfoPlist
import com.andrerinas.openheadunit.connection.carplaynative.airplay.PairingStore
import com.andrerinas.openheadunit.connection.wifi.P2pGroupClaims
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * F3 verification tests T7 & T8: unverified AirPlay connection cancels join-limit rebuild timer,
 * suppresses repeated StartSession re-arming, ignores already-posted timeout and older connection ends,
 * and re-arms once if the current pending connection ends before pair-verify.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [Build.VERSION_CODES.Q])
class R2CarPlayJoinTimerFixTest {

    private lateinit var app: Application

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication()
        P2pGroupClaims.resetForTest()
    }

    @After
    fun tearDown() {
        P2pGroupClaims.resetForTest()
    }

    private fun stubVideo(): BoxVideoSink = object : BoxVideoSink {
        override fun decode(buf: ByteArray, off: Int, len: Int) = Unit
        override fun stop(reason: String) = Unit
        override fun hookKeyframeRequests(request: (String) -> Unit) = Unit
        override fun unhookKeyframeRequests() = Unit
    }

    private fun stubAudio(): BoxAudioSink = object : BoxAudioSink {
        override fun open() = Unit
        override fun configure(channel: Int, format: CarPlayBoxAudioFormat.Format) = Unit
        override fun write(channel: Int, buf: ByteArray, off: Int, len: Int) = Unit
        override fun ended(channel: Int) = Unit
        override fun close() = Unit
    }

    private fun stubSigner(): CarPlaySigner = object : CarPlaySigner {
        override fun protocolMajor(): Int = 3
        override fun certificate(): ByteArray = ByteArray(16) { 1 }
        override fun sign(challenge: ByteArray): ByteArray = ByteArray(16) { 2 }
    }

    private fun newManager(): CarPlayWirelessManager = CarPlayWirelessManager(
        context = app,
        video = stubVideo(),
        audio = stubAudio(),
        gate = object : BoxGate {
            override fun begin(what: String, aaSessionLive: Boolean): Boolean = true
            override fun end() = Unit
        },
        aaSessionLive = { false },
        displaySize = { 1280 to 720 },
        densityDpi = { 240 },
        onRaiseScreen = {},
        options = { CarPlayNativeOptions(disableAudioOutput = true, fps = 30) },
    )

    // -------------------------------------------------------------------------
    // T7: Join timer: open cancels it; already-posted timeout does nothing;
    //     repeated StartSession does not re-arm it; end of older connection changes nothing;
    //     end of current one re-arms once; no second rebuild; new start begins clean.
    // -------------------------------------------------------------------------
    @Test
    fun `T7 pending AirPlay connection cancels join timer, blocks posted timeout and repeated StartSession, and re-arms once on end`() {
        val mgr = newManager()
        try {
            val gen1 = mgr.installActiveGenerationForTest()
            val events = mgr.createAirPlayEventsForTest(gen1)

            val armedCount = AtomicInteger(0)
            val cancelledCount = AtomicInteger(0)
            val rebuildCount = AtomicInteger(0)
            var lastTimeout: (() -> Unit)? = null

            mgr.joinTimerSchedulerForTest = { delayMs, action ->
                assertEquals(15_000L, delayMs)
                armedCount.incrementAndGet()
                lastTimeout = action
                ({ cancelledCount.incrementAndGet(); Unit })
            }
            mgr.onJoinTimeoutRebuildForTest = { rebuildCount.incrementAndGet() }

            // 1. StartSession sends Wi-Fi details -> arms 15 s join timer.
            mgr.onWifiDetailsSentForJoin(gen1)
            assertEquals("first StartSession must arm join timer", 1, armedCount.get())
            val postedTimeout = lastTimeout
            assertNotNull(postedTimeout)

            // 2. Unverified AirPlay connection #1 opens -> cancels the timer!
            events.onPendingConnectionOpened(1)
            assertEquals("pending connection open must cancel timer", 1, cancelledCount.get())

            // 3. An already-posted timeout firing now must do nothing and must NOT burn the one rebuild!
            postedTimeout!!.invoke()
            assertEquals("already-posted timeout while joined must not rebuild", 0, rebuildCount.get())

            // 4. Repeated StartSession while joined must NOT re-arm the timer!
            mgr.onWifiDetailsSentForJoin(gen1)
            assertEquals("repeated StartSession while joined must not re-arm timer", 1, armedCount.get())

            // 5. Connection #2 opens (superseding #1); end of older connection #1 changes nothing!
            events.onPendingConnectionOpened(2)
            events.onPendingConnectionEnded(1)
            assertEquals("end of older pending connection #1 must not re-arm timer", 1, armedCount.get())

            // 6. End of current pending connection #2 before pair-verify -> clears joined and re-arms fresh 15 s once!
            events.onPendingConnectionEnded(2)
            assertEquals("end of current pending connection must re-arm fresh 15 s timer", 2, armedCount.get())
            val rearmedTimeout = lastTimeout
            assertNotNull(rearmedTimeout)

            // 7. Fresh 15 s timeout fires -> performs the ONE rebuild for gen1!
            rearmedTimeout!!.invoke()
            assertEquals("re-armed timeout must trigger the one rebuild", 1, rebuildCount.get())

            // 8. After gen1 used its one rebuild, another open + close must NOT re-arm or trigger a second rebuild!
            events.onPendingConnectionOpened(3)
            events.onPendingConnectionEnded(3)
            assertEquals("must not re-arm timer after rebuild already used for this start", 2, armedCount.get())
            mgr.onWifiDetailsSentForJoin(gen1)
            lastTimeout?.invoke()
            assertEquals("at most one rebuild per start", 1, rebuildCount.get())

            // 9. A new start begins clean (previous joined state does not carry over).
            events.onPendingConnectionOpened(4)
            mgr.stopSession(com.andrerinas.openheadunit.connection.carplaynative.CarPlayNativeManager.USER_EXIT)
            val gen2 = mgr.installActiveGenerationForTest()
            val events2 = mgr.createAirPlayEventsForTest(gen2)
            val armedBeforeGen2 = armedCount.get()
            mgr.onWifiDetailsSentForJoin(gen2)
            assertEquals("new start must arm cleanly", armedBeforeGen2 + 1, armedCount.get())
            events2.onPendingConnectionOpened(1)
            assertTrue("new start cancel runs on open", cancelledCount.get() >= 2)
        } finally {
            mgr.shutDown()
        }
    }

    // -------------------------------------------------------------------------
    // T8: Real AirPlayServer + real TCP socket connects, never verifies, then closes.
    // -------------------------------------------------------------------------
    @Test
    fun `T8 real AirPlayServer unverified socket cancels join timer, blocks StartSession re-arm, and re-arms on socket close`() {
        val mgr = newManager()
        val loopback = InetAddress.getLoopbackAddress()
        val gen = mgr.installActiveGenerationForTest()
        val events = mgr.createAirPlayEventsForTest(gen)

        val armedCount = AtomicInteger(0)
        val cancelledLatch = CountDownLatch(1)
        val rearmedLatch = CountDownLatch(1)
        val rebuildCount = AtomicInteger(0)
        val lastTimeoutRef = java.util.concurrent.atomic.AtomicReference<(() -> Unit)?>(null)
        val initialTimerArmed = AtomicBoolean(false)

        mgr.joinTimerSchedulerForTest = { delayMs, action ->
            assertEquals(15_000L, delayMs)
            val count = armedCount.incrementAndGet()
            lastTimeoutRef.set(action)
            if (count >= 2 && initialTimerArmed.get()) {
                rearmedLatch.countDown()
            }
            ({ cancelledLatch.countDown() })
        }
        mgr.onJoinTimeoutRebuildForTest = { rebuildCount.incrementAndGet() }

        val info = InfoPlist.Config(
            deviceName = "AutoLink-Test",
            deviceId = "02:AA:00:00:00:99",
            btMac = "02:AA:00:00:00:99",
            sourceVersion = "1.0",
            model = "AutoLink",
            manufacturer = "AutoLink",
            hevc = false,
            main = InfoPlist.Display(widthPixels = 1280, heightPixels = 720, viewArea = InfoPlist.Insets()),
            entertainmentSampleRate = 48000,
            disableAudioOutput = true,
            oemLabel = "AutoLink",
            rightHandDrive = false,
            appearanceSetting = 1,
            offerMainHighMedia = false,
            offerOpus = false,
            wirelessMediaAudio = true,
        )
        val server = AirPlayServer(
            bindAddress = loopback,
            info = info,
            identity = AirPlayIdentity.generate(),
            pairings = PairingStore(),
            signer = stubSigner(),
            video = stubVideo(),
            audio = stubAudio(),
            listener = events,
            elapsed = { System.currentTimeMillis() },
            acceptsPeer = { true },
        )
        try {
            val port = server.start()
            assertTrue("AirPlayServer must bind an ephemeral port", port > 0)

            // 1. Arm join timer via StartSession.
            mgr.onWifiDetailsSentForJoin(gen)
            initialTimerArmed.set(true)
            assertEquals(1, armedCount.get())
            val firstPostedTimeout = lastTimeoutRef.get()
            assertNotNull(firstPostedTimeout)

            // 2. Real TCP client connects to AirPlayServer and never sends pair-verify.
            val sock = Socket(loopback, port)
            try {
                assertTrue(
                    "real AirPlayServer accept must cancel join timer via onPendingConnectionOpened",
                    cancelledLatch.await(3, TimeUnit.SECONDS),
                )

                // Already-posted timeout must do nothing while socket is connected.
                firstPostedTimeout!!.invoke()
                assertEquals("posted timeout while socket open must not rebuild", 0, rebuildCount.get())

                // Repeated StartSession while socket is open must NOT re-arm.
                mgr.onWifiDetailsSentForJoin(gen)
                assertEquals("repeated StartSession while socket open must not re-arm", 1, armedCount.get())
            } finally {
                // 3. Close the unverified socket -> AirPlayServer notifies onPendingConnectionEnded -> re-arms fresh 15 s!
                sock.close()
            }

            assertTrue(
                "closing unverified AirPlay socket must re-arm fresh 15 s join timer",
                rearmedLatch.await(3, TimeUnit.SECONDS),
            )
            assertEquals(2, armedCount.get())

            // 4. Fire the re-armed timeout -> triggers the single rebuild.
            lastTimeoutRef.get()!!.invoke()
            assertEquals("re-armed timeout after unverified close must trigger one rebuild", 1, rebuildCount.get())

            // 5. A second unverified socket connect + close after rebuild used must NOT trigger a second rebuild.
            val sock2 = Socket(loopback, port)
            Thread.sleep(100)
            sock2.close()
            Thread.sleep(150)
            assertEquals("no second re-arm after rebuild already used", 2, armedCount.get())
            assertEquals("still at most one rebuild", 1, rebuildCount.get())
        } finally {
            runCatching { server.close() }
            mgr.shutDown()
        }
    }

    // -------------------------------------------------------------------------
    // W3: a listener that refuses the phone after pair-verify ends the pending connection: the join timer runs again.
    // -------------------------------------------------------------------------
    @Test
    fun `W3 a refused promotion of a pending connection re-arms the join timer while the socket is still open`() {
        val mgr = newManager()
        val loopback = InetAddress.getLoopbackAddress()
        val gen = mgr.installActiveGenerationForTest()
        val events = mgr.createAirPlayEventsForTest(gen)
        val armed = AtomicInteger(0)
        val cancelled = CountDownLatch(1)
        mgr.joinTimerSchedulerForTest = { _, _ -> armed.incrementAndGet(); ({ cancelled.countDown() }) }
        val refusing = object : AirPlayServer.Listener by events {
            override fun onControlConnectionAccepted(peer: String, connection: Int, controllerId: String?) = false
            override fun onPendingConnectionOpened(connection: Int) = events.onPendingConnectionOpened(connection)
            override fun onPendingConnectionEnded(connection: Int) = events.onPendingConnectionEnded(connection)
        }
        val server = AirPlayServer(
            bindAddress = loopback,
            info = InfoPlist.Config(
                deviceName = "AutoLink-Test",
                deviceId = "02:AA:00:00:00:99",
                btMac = "02:AA:00:00:00:99",
                sourceVersion = "1.0",
                model = "AutoLink",
                manufacturer = "AutoLink",
                hevc = false,
                main = InfoPlist.Display(widthPixels = 1280, heightPixels = 720, viewArea = InfoPlist.Insets()),
                entertainmentSampleRate = 48000,
                disableAudioOutput = true,
                oemLabel = "AutoLink",
                rightHandDrive = false,
                appearanceSetting = 1,
                offerMainHighMedia = false,
                offerOpus = false,
                wirelessMediaAudio = true,
            ),
            identity = AirPlayIdentity.generate(),
            pairings = PairingStore(),
            signer = stubSigner(),
            video = stubVideo(),
            audio = stubAudio(),
            listener = refusing,
            elapsed = { System.currentTimeMillis() },
            acceptsPeer = { true },
        )
        try {
            val port = server.start()
            mgr.onWifiDetailsSentForJoin(gen)
            assertEquals(1, armed.get())
            Socket(loopback, port).use {
                assertTrue("open must cancel the timer", cancelled.await(3, TimeUnit.SECONDS))
                val candidate = AirPlayServer::class.java.getDeclaredField("pending").apply { isAccessible = true }.get(server)
                assertNotNull(candidate)
                val promoted = AirPlayServer::class.java.declaredMethods.single { m -> m.name == "promote" }
                    .apply { isAccessible = true }.invoke(server, candidate)
                assertEquals("the listener refused it", false, promoted)
                assertEquals("a refused phone must start the join timer again", 2, armed.get())
            }
        } finally {
            runCatching { server.close() }
            mgr.shutDown()
        }
    }
}
