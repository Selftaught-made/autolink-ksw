// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.connection.carplaynative.ksw

import android.app.Application
import android.content.Context
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.SystemClock
import android.provider.Settings
import com.andrerinas.openheadunit.device.ReverseCameraHold
import com.andrerinas.openheadunit.device.TengshiReverseSource
import com.andrerinas.openheadunit.executive.ExecutiveLauncherController
import com.andrerinas.openheadunit.utils.AppLog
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
import org.robolectric.shadows.ShadowLooper
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.ArrayDeque
import java.util.Collections
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Deterministic regression tests covering KSW audit findings:
 * - Finding 01 (P0): Vendor call-state guard fails closed when wits_pms is absent on KSW or disappears,
 *   classifies unexpected raw codes as UNKNOWN_OR_STALE, and invalidates on Binder death.
 * - Finding 09 (P1): Reverse protection stays fail-closed across wits_pms restart / invalid reading after 0
 *   and applies() remains true on a recognized KSW build even while wits_pms is transiently absent.
 * - Finding 10 (P1): Stalled Settings provider never blocks Main or serialLock and vetoes UART writes;
 *   call onset during portOpener writes 0 bytes and skips claim().
 * - Finding 17 (P2): Warm launch after recent BT socket creation / future mtime / module restart arms quiet window.
 * - Finding 19 (P2): Speculative ZJ AA offer carries newly announced exact Android MAC before claim.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [29])
class AuditRemediationKswTest {

    private val app: Application = RuntimeEnvironment.getApplication()
    private val previousLogger = AppLog.LOGGER
    private val origPortOpener = KswBluetoothLine.portOpener
    private val origStructuredWriter = KswBluetoothLine.structuredWriter
    private val origWriter = KswBluetoothLine.writer
    private val origClockMs = KswBluetoothLine.clockMs
    private val origSleepMs = KswBluetoothLine.sleepMs
    private val origStartingCheck = KswBluetoothLine.startingCheck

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
        KswStatus.resetCallStatusForTest()
        KswReverseCameraHack.resetForTest()
        KswModule.resetControlRestartGenerationForTest()
        KswBluetoothLine.resetForTest()
        KswBluetoothLine.startingCheck = { false }
    }

    @After
    fun tearDown() {
        KswBluetoothLine.portOpener = origPortOpener
        KswBluetoothLine.structuredWriter = origStructuredWriter
        KswBluetoothLine.writer = origWriter
        KswBluetoothLine.clockMs = origClockMs
        KswBluetoothLine.sleepMs = origSleepMs
        KswBluetoothLine.startingCheck = origStartingCheck
        KswBluetoothLine.resetForTest()
        KswStatus.resetCallStatusForTest()
        KswReverseCameraHack.resetForTest()
        KswModule.resetControlRestartGenerationForTest()
        AppLog.LOGGER = previousLogger
    }

    private fun fakeWitsBinder(
        statusValue: () -> Int?,
        deathRecipientOut: AtomicReference<IBinder.DeathRecipient?>? = null,
    ): IBinder = object : Binder() {
        override fun linkToDeath(recipient: IBinder.DeathRecipient, flags: Int) {
            deathRecipientOut?.set(recipient)
        }

        override fun unlinkToDeath(recipient: IBinder.DeathRecipient, flags: Int): Boolean {
            deathRecipientOut?.compareAndSet(recipient, null)
            return true
        }

        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            data.enforceInterface("com.wits.pms.IPowerManagerAppService")
            data.readString()
            val v = statusValue() ?: return false
            reply?.writeNoException()
            reply?.writeInt(v)
            return true
        }
    }

    private fun newIdleCallBack(): KswCallBack = KswCallBack(app, object : KswCallBack.Host {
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

    // -------------------------------------------------------------------------
    // Finding 01 (P0): Vendor call-state guard fails closed on absence / death / unknown codes
    // -------------------------------------------------------------------------

    @Test
    fun `F01 KSW initial absent and present-to-missing wits_pms fail closed with zero UART bytes for CC DA SE PS`() {
        val writes = Collections.synchronizedList(ArrayList<String>())
        val fakeClock = AtomicLong(10_000L)
        KswBluetoothLine.writer = { _, bytes -> writes += String(bytes); true }
        KswBluetoothLine.registerCallingResolver(this, app.contentResolver)

        // 1. Recognized KSW build with wits_pms initially absent -> UNKNOWN_OR_STALE -> zero UART bytes even with CALLING=0!
        KswStatus.isKswBuildOverrideForTest = true
        KswStatus.setCallStatusPollerHooksForTest(serviceBinder = { null }, clock = { fakeClock.get() }, pollIntervalMs = 15L)
        assertTrue(KswStatus.isVendorCallStatusRequired())
        assertEquals(
            KswStatus.VendorCallState.UNKNOWN_OR_STALE,
            KswStatus.vendorCallState(requireWhenAbsent = KswStatus.isVendorCallStatusRequired()),
        )

        val cb = newIdleCallBack()
        val release = KswCallRelease(app)
        try {
            var ccSent: Boolean? = null
            assertTrue(cb.callAddress("02:11:22:33:44:55", iphone = false) { ccSent = it })
            cb.callForButton(SystemClock.elapsedRealtime())
            assertEquals("AT#CC must be vetoed when wits_pms is initially absent on KSW", false, ccSent)
            assertFalse("AT#PS must be vetoed when wits_pms is absent on KSW", KswBluetoothLine.send(KswBluetoothLine.STOP_CONTACTS))
            assertTrue("zero UART bytes allowed while wits_pms is absent", writes.isEmpty())

            // 2. wits_pms comes up with raw 0 (CLEAR), then disappears during KswTkDelay restart -> MUST fail closed!
            val currentBinder = AtomicReference<IBinder?>(fakeWitsBinder({ 0 }))
            KswStatus.setCallStatusPollerHooksForTest(
                serviceBinder = { currentBinder.get() },
                clock = { fakeClock.get() },
                pollIntervalMs = 15L,
            )
            val waitClear = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (KswStatus.vendorCallState(requireWhenAbsent = true) != KswStatus.VendorCallState.CLEAR &&
                System.nanoTime() < waitClear
            ) {
                Thread.sleep(10L)
            }
            assertEquals(KswStatus.VendorCallState.CLEAR, KswStatus.vendorCallState(requireWhenAbsent = true))

            // Verify normal CLEAR resumes UART cleanly.
            var clearSent: Boolean? = null
            assertTrue(cb.callAddress("02:11:22:33:44:55", iphone = false) { clearSent = it })
            cb.callForButton(SystemClock.elapsedRealtime())
            assertEquals(true, clearSent)
            assertEquals(listOf("AT#CC021122334455\r\n"), writes)
            writes.clear()

            // Simulate wits_pms disappearing during restart (even on non-KSW build flag once serviceEverSeen=true!).
            KswStatus.isKswBuildOverrideForTest = false
            currentBinder.set(null)
            val waitAbsent = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (KswStatus.vendorCallState(requireWhenAbsent = KswStatus.isVendorCallStatusRequired()) != KswStatus.VendorCallState.UNKNOWN_OR_STALE &&
                System.nanoTime() < waitAbsent
            ) {
                Thread.sleep(10L)
            }
            assertEquals(
                KswStatus.VendorCallState.UNKNOWN_OR_STALE,
                KswStatus.vendorCallState(requireWhenAbsent = KswStatus.isVendorCallStatusRequired()),
            )
            var absentCc: Boolean? = null
            assertTrue(cb.callAddress("02:11:22:33:44:55", iphone = false) { absentCc = it })
            cb.callForButton(SystemClock.elapsedRealtime())
            assertEquals(false, absentCc)
            assertFalse(KswBluetoothLine.send(KswBluetoothLine.STOP_CONTACTS))

            release.begin(carPlay = false, peer = "02:11:22:33:44:55", releaseMedia = true)
            ShadowLooper.idleMainLooper(0, TimeUnit.MILLISECONDS)
            ShadowLooper.idleMainLooper(CallReleasePolicy.FIRST_MS, TimeUnit.MILLISECONDS)
            Thread.sleep(60L)
            assertTrue("zero CC/DA/SE/PS bytes allowed after wits_pms disappears, got $writes", writes.isEmpty())
        } finally {
            release.end()
            cb.stop()
        }
    }

    @Test
    fun `F01 unexpected raw vendor callStatus values classify as UNKNOWN_OR_STALE and binder death invalidates immediately`() {
        assertEquals(KswStatus.VendorCallState.CLEAR, KswStatus.classifyRawCallStatus(0))
        assertEquals(KswStatus.VendorCallState.CLEAR, KswStatus.classifyRawCallStatus(7))
        assertEquals(KswStatus.VendorCallState.ACTIVE, KswStatus.classifyRawCallStatus(4))
        assertEquals(KswStatus.VendorCallState.ACTIVE, KswStatus.classifyRawCallStatus(6))
        for (unexpected in listOf(-1, 1, 2, 3, 5, 8, 99)) {
            assertEquals(
                "raw callStatus=$unexpected must be conservative UNKNOWN_OR_STALE",
                KswStatus.VendorCallState.UNKNOWN_OR_STALE,
                KswStatus.classifyRawCallStatus(unexpected),
            )
        }

        val fakeClock = AtomicLong(20_000L)
        val rawValue = AtomicReference<Int?>(7)
        val deathRef = AtomicReference<IBinder.DeathRecipient?>(null)
        val binder = fakeWitsBinder({ rawValue.get() }, deathRef)
        KswStatus.setCallStatusPollerHooksForTest(
            serviceBinder = { binder },
            clock = { fakeClock.get() },
            pollIntervalMs = 5_000L, // Long poll interval to prove death invalidates immediately without waiting for poll!
        )
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (KswStatus.vendorCallState(requireWhenAbsent = true) != KswStatus.VendorCallState.CLEAR &&
            System.nanoTime() < deadline
        ) {
            Thread.sleep(10L)
        }
        assertEquals(KswStatus.VendorCallState.CLEAR, KswStatus.vendorCallState(requireWhenAbsent = true))
        val recipient = deathRef.get()
        assertNotNull("DeathRecipient must be linked to wits_pms binder", recipient)

        val genBefore = KswStatus.binderRestartGeneration
        recipient!!.binderDied()
        assertTrue("binder death must bump restart generation", KswStatus.binderRestartGeneration > genBefore)
        assertEquals(
            "binder death must immediately invalidate snapshot to UNKNOWN_OR_STALE",
            KswStatus.VendorCallState.UNKNOWN_OR_STALE,
            KswStatus.vendorCallState(requireWhenAbsent = true),
        )
    }

    // -------------------------------------------------------------------------
    // Finding 10 (P1): Stalled Settings provider & call onset during portOpener
    // -------------------------------------------------------------------------

    @Test
    fun `F10 stalled Settings provider keeps Main responsive and vetoes UART writes with zero bytes`() {
        val stallEntered = CountDownLatch(1)
        val releaseStall = CountDownLatch(1)
        val writes = Collections.synchronizedList(ArrayList<String>())
        KswBluetoothLine.writer = { _, bytes -> writes += String(bytes); true }
        KswBluetoothLine.registerCallingResolver(this, app.contentResolver)

        KswSettingsCallCache.rawIntReaderForTest = { _, key ->
            if (key == KswCallCover.CALLING) {
                stallEntered.countDown()
                releaseStall.await(5, TimeUnit.SECONDS)
            }
            0
        }
        try {
            val startNs = System.nanoTime()
            val tapRead = ExecutiveLauncherController.readUnitCallActive(app, isKsw = true)
            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
            assertNull("stalled provider must return conservative null (unknown)", tapRead)
            assertTrue("readUnitCallActive must return rapidly without stalling 5s (took ${elapsedMs}ms)", elapsedMs < 500L)
            assertTrue("background reader must have entered stalled provider", stallEntered.await(1, TimeUnit.SECONDS))

            // Second call while still stalled must fail closed in <50ms without queueing behind stalled read.
            val start2Ns = System.nanoTime()
            assertFalse("STOP_CONTACTS must veto while provider stalled", KswBluetoothLine.send(KswBluetoothLine.STOP_CONTACTS))
            val elapsed2Ms = (System.nanoTime() - start2Ns) / 1_000_000L
            assertTrue("subsequent call while stalled must return immediately (took ${elapsed2Ms}ms)", elapsed2Ms < 150L)
            assertTrue("zero UART bytes allowed while provider stalled", writes.isEmpty())
        } finally {
            releaseStall.countDown()
            KswSettingsCallCache.resetForTest()
        }
    }

    @Test
    fun `F10 call onset while portOpener is paused closes fd with zero bytes written and skips claim`() {
        val opened = AtomicBoolean(false)
        val closed = AtomicBoolean(false)
        val bytesWritten = AtomicInteger(0)
        val claimCalls = AtomicInteger(0)
        val callActive = AtomicBoolean(false)

        KswBluetoothLine.portOpener = {
            opened.set(true)
            // Simulate call starting right while /dev/goc_serial open() is completing!
            callActive.set(true)
            object : SerialPortSession {
                override fun writeOnce(bytes: ByteArray, offset: Int, length: Int): Int {
                    bytesWritten.addAndGet(length)
                    return length
                }

                override fun close() {
                    closed.set(true)
                }
            }
        }

        val outcome = KswBluetoothLine.sendIf(
            command = KswBluetoothLine.CALL_PHONE + "021122334455",
            beforeWrite = { !callActive.get() },
            claim = { claimCalls.incrementAndGet(); true },
        )
        assertTrue("portOpener must have run", opened.get())
        assertTrue("fd must be closed when vetoed before byte 0", closed.get())
        assertEquals(SerialSendOutcome.VETOED, outcome)
        assertEquals("zero bytes may be written after call onset during port open", 0, bytesWritten.get())
        assertEquals("claim must not be consumed on pre-byte-0 veto", 0, claimCalls.get())
    }

    // -------------------------------------------------------------------------
    // Finding 09 (P1): Reverse protection survives vendor restarts after 0 or initial absence
    // -------------------------------------------------------------------------

    @Test
    fun `F09 KswReverseCameraHack stays fail-closed on invalid reading after 0 and applies when wits_pms absent on KSW`() {
        KswReverseCameraHack.isKswDisplayOverrideForTest = true
        assertTrue("recognized KSW build must apply even when wits_pms is transiently absent", KswReverseCameraHack.applies())

        var t = 100_000L
        var deliver: ((Int?, Long) -> Unit)? = null
        var stops = 0
        val hold = ReverseCameraHold()
        val replays = CopyOnWriteArrayList<Pair<ReverseCameraHold.Owed, String>>()
        hold.onRaiseOwed = { owed, cause -> replays += owed to cause }

        val hack = KswReverseCameraHack(
            source = object : TengshiReverseSource {
                override fun start(onReading: (Int?, Long) -> Unit) { deliver = onReading }
                override fun stop() { stops++ }
                override fun askStockScreen() = Unit
            },
            hold = hold,
            incompatible = { false },
            clock = { t },
            knownKswUnit = { true },
        )
        hack.start()
        try {
            val read = deliver!!
            // Valid 0 establishes reverse-off.
            read(0, t)
            assertFalse(hold.holds(t))

            // Vendor restarts and returns invalid integer (42) right as driver shifts to reverse!
            t += 250
            read(42, t)
            assertEquals("must NOT disarm/stop reverse protection on transient invalid reading", 0, stops)
            assertTrue("hold must immediately fail closed as UNAVAILABLE", hold.holds(t))
            assertEquals(ReverseCameraHold.Status.UNAVAILABLE, hold.status(t))
            hold.markOwed(opensProjection = true)
            assertTrue("no auto-raise while status unavailable", replays.isEmpty())

            // Reverse=1 then null silence -> still held.
            t += 250; read(1, t)
            t += 250; read(null, t)
            assertTrue(hold.holds(t))
            assertTrue(replays.isEmpty())

            // Valid 0 + settle -> replays owed raise exactly once!
            t += 250; read(0, t)
            assertTrue("must honor settle window after 1 -> 0", hold.holds(t))
            t += ReverseCameraHold.RELEASE_SETTLE_MS
            read(0, t)
            assertFalse(hold.holds(t))
            assertEquals(listOf(ReverseCameraHold.Owed.PROJECTION to "reverse read 0"), replays)
        } finally {
            hack.stop()
        }
    }

    // -------------------------------------------------------------------------
    // Finding 17 (P2): Warm-launch callback guard around recent BT restart
    // -------------------------------------------------------------------------

    @Test
    fun `F17 warm launch at uptime 41s holds for remaining quiet window after recent socket creation and dials promptly when healthy`() {
        val writes = Collections.synchronizedList(ArrayList<String>())
        KswBluetoothLine.writer = { _, bytes -> writes += String(bytes); true }

        // Case 1: Warm launch at uptime 41s when goc socket was recreated only 3s ago -> must NOT dial at 46s!
        val recentCb = newIdleCallBack().apply {
            wallClockMsForTest = { 1_700_000_003_000L }
            socketMadeAtProviderForTest = { 1_700_000_000_000L } // 3s old (< 35s QUIET_MS)
        }
        try {
            // Tick from 41s to 55s (well past 41s + 5s SOON_MS, still inside 35s quiet window until 41 - 3 + 35 = 73s)
            for (sec in 41..55) {
                recentCb.lookForTest(sec * 1_000L)
            }
            assertTrue("must NOT dial AT#CC during remaining 35s quiet window after recent restart, got $writes", writes.isEmpty())

            // At 74s (after remaining 32s quiet window expires), callback dials cleanly!
            recentCb.lookForTest(74_000L)
            assertEquals(listOf("AT#CC021122334455\r\n"), writes)
        } finally {
            recentCb.stop()
        }

        // Case 2: Healthy warm launch at uptime 41s when socket is 60s old -> dials promptly at 46s (5s SOON_MS)!
        writes.clear()
        val healthyCb = newIdleCallBack().apply {
            wallClockMsForTest = { 1_700_000_060_000L }
            socketMadeAtProviderForTest = { 1_700_000_000_000L } // 60s old (>= 35s QUIET_MS)
        }
        try {
            for (sec in 41..46) {
                healthyCb.lookForTest(sec * 1_000L)
            }
            assertEquals("healthy warm launch must still dial promptly at +5s", listOf("AT#CC021122334455\r\n"), writes)
        } finally {
            healthyCb.stop()
        }

        // Case 3: Module control-line restart with unchanged socket mtime still arms 35s quiet window!
        writes.clear()
        val genCb = newIdleCallBack().apply {
            wallClockMsForTest = { 1_700_000_060_000L }
            socketMadeAtProviderForTest = { 1_700_000_000_000L }
        }
        try {
            genCb.lookForTest(41_000L)
            KswModule.bumpControlRestartGenerationForTest()
            for (sec in 42..60) {
                genCb.lookForTest(sec * 1_000L)
            }
            assertTrue("module control restart must arm quiet window even when socket mtime did not change", writes.isEmpty())
        } finally {
            genCb.stop()
        }
    }

    // -------------------------------------------------------------------------
    // Finding 19 (P2): Speculative ZJ offer updated with newly announced MAC before claim
    // -------------------------------------------------------------------------

    @Test
    fun `F19 speculative ZJ offer carries newly announced exact Android MAC into carrier claim revalidation`() {
        val control = object : ZjControlPort {
            val incoming = ArrayDeque<ByteArray>()
            override fun read(timeoutMs: Int): ByteArray = incoming.poll() ?: ByteArray(0)
            override fun write(bytes: ByteArray): Boolean = true
            override fun close() = Unit
        }
        val fromPhone = LinkedBlockingQueue<ByteArray>()
        val stream = ZjSharedStream(object : InputStream() {
            override fun read() = throw UnsupportedOperationException()
            override fun read(b: ByteArray, off: Int, len: Int): Int =
                fromPhone.take().let { ByteArrayInputStream(it).read(b, off, len) }
        }, ByteArrayOutputStream()) {
            fromPhone.add(ByteArray(0))
        }

        val clock = AtomicLong(100_000L)
        val admittedMacs = CopyOnWriteArrayList<String?>()
        val offerUpdated = CountDownLatch(1)
        val enteredAdmitWithNull = CountDownLatch(1)

        KswModule.carrierStarted(
            holds = { false },
            live = { false },
            admitted = { true },
        )
        val module = KswModule(
            openControl = { control },
            openData = { stream },
            busy = { false },
            onCarPlay = {},
            log = {},
            clock = { clock.get() },
            carPlayAdmitted = { true },
        )
        try {
            module.ready()
            // Advance past drain (2s) + AA_FALLBACK_MS (6s) so router publishes speculative offer with observedMac = null.
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            var speculativeReady = false
            while (!speculativeReady && System.nanoTime() < deadline) {
                clock.addAndGet(500L)
                Thread.sleep(10L)
                // Peek via reflection whether offeredOffer is present with null observedMac.
                val f = KswModule::class.java.getDeclaredField("offeredOffer").apply { isAccessible = true }
                val offer = f.get(module) as? KswModule.LeaseOffer
                if (offer != null && offer.observedMac == null) {
                    speculativeReady = true
                }
            }
            assertTrue("speculative AA offer with null observedMac must be published", speculativeReady)

            // Start carrier claim; pause inside admit(null) while IS00<MAC> arrives on control line!
            val claimedRef = AtomicReference<KswModule.LeaseOffer?>(null)
            val claimThread = Thread {
                val claimed = module.takeAndroidAutoOffer { candidate ->
                    admittedMacs += candidate.observedMac
                    if (candidate.observedMac == null) {
                        enteredAdmitWithNull.countDown()
                        offerUpdated.await(3, TimeUnit.SECONDS)
                    }
                    candidate.observedMac == "BA:98:76:54:32:10"
                }
                claimedRef.set(claimed)
            }
            claimThread.start()
            assertTrue("carrier must enter admit with speculative null MAC", enteredAdmitWithNull.await(2, TimeUnit.SECONDS))

            // Module announces the exact Android phone MAC before claim finishes!
            control.incoming.add("IS00BA9876543210IE\r\n".toByteArray())
            val waitUpdated = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (System.nanoTime() < waitUpdated) {
                clock.addAndGet(50L)
                Thread.sleep(10L)
                val f = KswModule::class.java.getDeclaredField("offeredOffer").apply { isAccessible = true }
                val offer = f.get(module) as? KswModule.LeaseOffer
                if (offer?.observedMac == "BA:98:76:54:32:10") {
                    offerUpdated.countDown()
                    break
                }
            }
            assertEquals("router must update speculative offer with exact observed MAC", 0L, offerUpdated.count)

            claimThread.join(3_000L)
            assertFalse(claimThread.isAlive)
            val claimed = claimedRef.get()
            assertNotNull("carrier must revalidate and claim updated offer with exact MAC", claimed)
            assertEquals("BA:98:76:54:32:10", claimed!!.observedMac)
            assertTrue("admit must have revalidated exact MAC after null", "BA:98:76:54:32:10" in admittedMacs)
            claimed.lease.close()
        } finally {
            offerUpdated.countDown()
            module.close()
            KswModule.carrierStopped { false }
            fromPhone.add(ByteArray(0))
            stream.close()
        }
    }
}
