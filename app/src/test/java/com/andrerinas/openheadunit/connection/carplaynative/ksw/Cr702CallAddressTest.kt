// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.connection.carplaynative.ksw

import android.app.Application
import android.provider.Settings
import com.andrerinas.openheadunit.executive.ConnectionMode
import com.andrerinas.openheadunit.executive.DriverProfile
import com.andrerinas.openheadunit.executive.EnrollmentState
import com.andrerinas.openheadunit.executive.ExecutiveConfig
import com.andrerinas.openheadunit.executive.ExecutiveLauncherPolicy
import com.andrerinas.openheadunit.executive.FooterTone
import com.andrerinas.openheadunit.executive.LifecycleEpoch
import com.andrerinas.openheadunit.executive.ProjectionProtocol
import com.andrerinas.openheadunit.utils.AppLog
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.Collections
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * CR7-02 tests using real [KswModule], [ZjModuleRouter], [KswCallBack], and [ExecutiveLauncherPolicy].
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [29])
class Cr702CallAddressTest {

    private lateinit var app: Application
    private lateinit var calls: KswCallBack
    private val writes = Collections.synchronizedList(ArrayList<String>())
    private val logs = Collections.synchronizedList(ArrayList<String>())
    private val origWriter = KswBluetoothLine.writer
    private val origStarting = KswBluetoothLine.startingCheck
    private val origClock = KswBluetoothLine.clockMs
    private val origSleep = KswBluetoothLine.sleepMs
    private val previousLogger = AppLog.LOGGER

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences("carplay_ksw", android.content.Context.MODE_PRIVATE).edit().clear().commit()
        writes.clear()
        logs.clear()
        KswStatus.resetCallStatusForTest()
        KswStatus.setCallStatusOverrideForTest(KswStatus.VendorCallState.CLEAR)
        KswSettingsCallCache.resetForTest()
        KswModule.resetIphonePresenceForTest()
        Settings.System.putInt(app.contentResolver, KswCallCover.CALLING, 0)
        Settings.System.putInt(app.contentResolver, KswCallBack.ON_PHONE, 0)
        KswBluetoothLine.resetForTest()
        KswBluetoothLine.startingCheck = { false }
        KswBluetoothLine.clockMs = { 50_000L }
        KswBluetoothLine.sleepMs = {}
        KswBluetoothLine.writer = { _, bytes ->
            writes += String(bytes)
            true
        }
        AppLog.LOGGER = object : AppLog.Logger {
            override fun println(priority: Int, tag: String, msg: String) {
                logs += msg
            }
        }
        calls = KswCallBack(app, object : KswCallBack.Host {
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
    }

    @After
    fun tearDown() {
        calls.stop()
        AppLog.LOGGER = previousLogger
        KswBluetoothLine.writer = origWriter
        KswBluetoothLine.startingCheck = origStarting
        KswBluetoothLine.clockMs = origClock
        KswBluetoothLine.sleepMs = origSleep
        KswBluetoothLine.resetForTest()
        KswStatus.resetCallStatusForTest()
        KswSettingsCallCache.resetForTest()
        KswModule.resetIphonePresenceForTest()
        ZjSocketKeeper.resetForTest()
    }

    private fun makeRealModule(
        time: AtomicLong,
        lines: LinkedBlockingQueue<String>,
        rx: LinkedBlockingQueue<ByteArray>,
        presentProvider: () -> String?,
        onCarPlay: (ZjSharedStream.Lease) -> Unit = {},
        atIrWrites: java.util.concurrent.atomic.AtomicInteger? = null,
    ): KswModule = KswModule(
        openControl = {
            object : ZjControlPort {
                override fun read(timeoutMs: Int) = lines.poll(2, TimeUnit.MILLISECONDS)?.toByteArray() ?: ByteArray(0)
                override fun write(bytes: ByteArray): Boolean {
                    if (String(bytes).contains("AT#IR")) {
                        atIrWrites?.incrementAndGet()
                        presentProvider()?.let(lines::add)
                    }
                    return true
                }
                override fun close() = Unit
            }
        },
        openData = {
            ZjSharedStream(object : InputStream() {
                override fun read() = throw UnsupportedOperationException()
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    val c = rx.take()
                    return if (c.isEmpty()) -1 else { c.copyInto(b, off); c.size }
                }
            }, ByteArrayOutputStream(), drains = false) { rx.offer(ByteArray(0)) }
        },
        busy = { false },
        onCarPlay = onCarPlay,
        log = {},
        clock = time::get,
    )

    private fun await(msg: String, cond: () -> Boolean) {
        val end = System.nanoTime() + 5_000_000_000L
        while (!cond()) {
            assertTrue(msg, System.nanoTime() < end)
            Thread.sleep(5)
        }
    }

    @Test
    fun `believed connected iPhone that is actually gone gets exactly one AT#CC within 1_5s`() {
        val time = AtomicLong(100_000L)
        val lines = LinkedBlockingQueue<String>()
        val rx = LinkedBlockingQueue<ByteArray>()
        var present: String? = "IS100123456789ABIE\r\n"
        val module = makeRealModule(time, lines, rx, { present })
        try {
            module.ready()
            await("socket opened") { module.socketOpened }
            lines.add(present!!)
            await("iPhone connected") { KswModule.activeIphoneAddress == "01:23:45:67:89:AB" }
            module.hold()
            await("hold applied") { module.isHoldingForTest }
            // Phone silently leaves without DT.
            present = null
            time.addAndGet(5_000L)

            calls.elapsedClockMsForTest = { time.get() }
            val token = KswCallRetirementToken(attemptId = 1L)
            val result = calls.callAddressWithResult("01:23:45:67:89:AB", iphone = true, retirement = token, automatic = false)
            assertEquals(KswCallBack.CallAddressResult.QUEUED, result)

            // Wait before 1s -> must NOT send AT#CC yet (giving AT#IR up to 1s).
            calls.callForButton(time.get())
            time.addAndGet(900L)
            calls.callForButton(time.get())
            assertTrue("must wait up to 1s for AT#IR reply before dialing", writes.isEmpty())

            // At 1.0s (well within 1.5s) with no new announcement -> sends EXACTLY ONE AT#CC!
            time.addAndGet(100L)
            calls.callForButton(time.get())
            time.addAndGet(500L)
            calls.callForButton(time.get())
            assertEquals(listOf("AT#CC0123456789AB\r\n"), writes)
            assertTrue("logs must never contain the phone MAC", logs.none { "0123456789AB" in it || "01:23:45" in it })
        } finally {
            module.close()
            rx.offer(ByteArray(0))
            await("module gone") { module.gone }
        }
    }

    @Test
    fun `believed connected iPhone that is really there gets zero AT#CC and CarPlay is served`() {
        val time = AtomicLong(100_000L)
        val lines = LinkedBlockingQueue<String>()
        val rx = LinkedBlockingQueue<ByteArray>()
        val leases = CopyOnWriteArrayList<ZjSharedStream.Lease>()
        val present = "IS100123456789ABIE\r\n"
        val module = makeRealModule(time, lines, rx, { present }, onCarPlay = { leases += it })
        try {
            module.ready()
            await("socket opened") { module.socketOpened }
            lines.add(present)
            await("first CarPlay lease") { leases.size == 1 && KswModule.activeIphoneAddress == "01:23:45:67:89:AB" }
            module.hold()
            await("first lease ended") { !leases[0].active }

            calls.elapsedClockMsForTest = { time.get() }
            val reported = ArrayList<KswCallBack.CallAddressResult>()
            val token = KswCallRetirementToken(attemptId = 2L)
            val initialResult = calls.callAddressWithResult(
                rawAddress = "01:23:45:67:89:AB",
                iphone = true,
                retirement = token,
                automatic = false,
                onResult = { reported += it },
            )
            assertEquals(KswCallBack.CallAddressResult.QUEUED, initialResult)

            // Wait for KswModule to process release() -> replace() -> AT#IR -> fresh IS10 -> second CarPlay lease!
            await("CarPlay served on fresh AT#IR announcement") { leases.size == 2 }
            assertTrue("new CarPlay lease must be active", leases[1].active)

            // Now step KswCallBack across 2s -> sees new announcement, calls NOBODY, reports ALREADY_ON_MODULE!
            repeat(20) {
                time.addAndGet(100L)
                calls.callForButton(time.get())
            }
            assertTrue("really-there iPhone must receive ZERO AT#CC", writes.isEmpty())
            assertEquals(
                listOf(KswCallBack.CallAddressResult.QUEUED, KswCallBack.CallAddressResult.ALREADY_ON_MODULE),
                reported,
            )
        } finally {
            module.close()
            rx.offer(ByteArray(0))
            await("module gone") { module.gone }
        }
    }

    @Test
    fun `stop during 1s wait ends wait and calls nobody`() {
        val time = AtomicLong(100_000L)
        val lines = LinkedBlockingQueue<String>()
        val rx = LinkedBlockingQueue<ByteArray>()
        var present: String? = "IS100123456789ABIE\r\n"
        val module = makeRealModule(time, lines, rx, { present })
        try {
            module.ready()
            await("socket opened") { module.socketOpened }
            lines.add(present!!)
            await("iPhone connected") { KswModule.activeIphoneAddress == "01:23:45:67:89:AB" }
            module.hold()
            await("hold applied") { module.isHoldingForTest }
            present = null
            time.addAndGet(5_000L)

            calls.elapsedClockMsForTest = { time.get() }
            val token = KswCallRetirementToken(attemptId = 3L)
            assertEquals(
                KswCallBack.CallAddressResult.QUEUED,
                calls.callAddressWithResult("01:23:45:67:89:AB", iphone = true, retirement = token, automatic = false),
            )
            calls.callForButton(time.get())
            time.addAndGet(500L)
            calls.callForButton(time.get())
            // User presses Stop during the 1s wait -> retire token!
            calls.retireCall(token)
            time.addAndGet(1_000L)
            calls.callForButton(time.get())
            time.addAndGet(500L)
            calls.callForButton(time.get())
            assertTrue("retiring during 1s wait must send ZERO AT#CC", writes.isEmpty())
        } finally {
            module.close()
            rx.offer(ByteArray(0))
            await("module gone") { module.gone }
        }
    }

    @Test
    fun `active call or unknown call state during or at end of 1s wait calls nobody`() {
        val time = AtomicLong(100_000L)
        val lines = LinkedBlockingQueue<String>()
        val rx = LinkedBlockingQueue<ByteArray>()
        var present: String? = "IS100123456789ABIE\r\n"
        val module = makeRealModule(time, lines, rx, { present })
        try {
            module.ready()
            await("socket opened") { module.socketOpened }
            lines.add(present!!)
            await("iPhone connected") { KswModule.activeIphoneAddress == "01:23:45:67:89:AB" }
            module.hold()
            await("hold applied") { module.isHoldingForTest }
            present = null
            time.addAndGet(5_000L)

            // Case 1: active phone call starts during 1s wait
            calls.elapsedClockMsForTest = { time.get() }
            val tok1 = KswCallRetirementToken(attemptId = 4L)
            assertEquals(
                KswCallBack.CallAddressResult.QUEUED,
                calls.callAddressWithResult("01:23:45:67:89:AB", iphone = true, retirement = tok1, automatic = false),
            )
            calls.callForButton(time.get())
            Settings.System.putInt(app.contentResolver, KswCallCover.CALLING, 1)
            KswSettingsCallCache.resetForTest()
            time.addAndGet(1_100L)
            calls.callForButton(time.get())
            assertTrue("active phone call must block AT#CC", writes.isEmpty())

            // Case 2: call state becomes unknown
            Settings.System.putInt(app.contentResolver, KswCallCover.CALLING, 0)
            KswStatus.setCallStatusOverrideForTest(KswStatus.VendorCallState.UNKNOWN_OR_STALE)
            KswSettingsCallCache.resetForTest()
            time.addAndGet(5_000L)
            val tok2 = KswCallRetirementToken(attemptId = 5L)
            assertEquals(
                KswCallBack.CallAddressResult.QUEUED,
                calls.callAddressWithResult("01:23:45:67:89:AB", iphone = true, retirement = tok2, automatic = false),
            )
            calls.callForButton(time.get())
            time.addAndGet(1_100L)
            calls.callForButton(time.get())
            assertTrue("unknown call state must block AT#CC", writes.isEmpty())
        } finally {
            module.close()
            rx.offer(ByteArray(0))
            await("module gone") { module.gone }
        }
    }

    @Test
    fun `both protocols report QUEUED ALREADY_ON_MODULE and REFUSED without logging addresses`() {
        val aaDriver = DriverProfile(
            id = "aa", driverName = "Alex", deviceLabel = "Pixel",
            protocol = ProjectionProtocol.ANDROID_AUTO,
            bluetoothAddress = "02:AA:00:00:00:01",
            enrollmentState = EnrollmentState.ENROLLED,
        )
        val cpDriver = DriverProfile(
            id = "cp", driverName = "Sam", deviceLabel = "iPhone",
            protocol = ProjectionProtocol.CARPLAY,
            bluetoothAddress = "02:BB:00:00:00:02",
            enrollmentState = EnrollmentState.ENROLLED,
        )
        val policy = ExecutiveLauncherPolicy(
            initialConfig = ExecutiveConfig(mode = ConnectionMode.MANUAL, profiles = listOf(aaDriver, cpDriver)),
            initialEpoch = LifecycleEpoch(1, 0L),
        )

        // Check REFUSED (retired token & invalid address) for both protocols
        val retiredTok = KswCallRetirementToken(10L).apply { retire() }
        assertEquals(KswCallBack.CallAddressResult.REFUSED, calls.callAddressWithResult("02:AA:00:00:00:01", iphone = false, retirement = retiredTok))
        assertEquals(KswCallBack.CallAddressResult.REFUSED, calls.callAddressWithResult("not-a-mac", iphone = true))

        // Check QUEUED for both protocols
        val tokAa = KswCallRetirementToken(11L)
        assertEquals(KswCallBack.CallAddressResult.QUEUED, calls.callAddressWithResult("02:AA:00:00:00:01", iphone = false, retirement = tokAa))
        val tokCp = KswCallRetirementToken(12L)
        assertEquals(KswCallBack.CallAddressResult.QUEUED, calls.callAddressWithResult("02:BB:00:00:00:02", iphone = true, retirement = tokCp))

        // Check ALREADY_ON_MODULE for Android phone on real KswModule
        val time = AtomicLong(100_000L)
        val lines = LinkedBlockingQueue<String>()
        val rx = LinkedBlockingQueue<ByteArray>()
        val module = makeRealModule(time, lines, rx, { null })
        try {
            module.ready()
            await("socket opened") { module.socketOpened }
            lines.add("IS0002AA00000001IE\r\n")
            await("Android active") { KswModule.activeAndroidAddress == "02:AA:00:00:00:01" }
            assertEquals(
                KswCallBack.CallAddressResult.ALREADY_ON_MODULE,
                calls.callAddressWithResult("02:AA:00:00:00:01", iphone = false, automatic = false),
            )
        } finally {
            module.close()
            rx.offer(ByteArray(0))
            await("module gone") { module.gone }
        }

        // Verify ExecutiveLauncherPolicy reflects every CallAddressResult on tile and footer for both protocols!
        for (driver in listOf(aaDriver, cpDriver)) {
            val tap = policy.onUserTapProfile(driver.id, nowMs = 1_000L)
            val attemptId = tap.snapshot.activeAttempt!!.attemptId

            val queuedSnap = policy.onAttemptDialResult(attemptId, KswCallBack.CallAddressResult.QUEUED).snapshot
            val expectedQueued = if (driver.protocol == ProjectionProtocol.CARPLAY) "Calling iPhone" else "Calling phone"
            assertEquals(expectedQueued, queuedSnap.tiles.first { it.profile.id == driver.id }.statusLabel)
            assertEquals(FooterTone.BUSY, queuedSnap.footerTone)

            val alreadySnap = policy.onAttemptDialResult(attemptId, KswCallBack.CallAddressResult.ALREADY_ON_MODULE).snapshot
            val expectedAlready = if (driver.protocol == ProjectionProtocol.CARPLAY) "Starting CarPlay" else "Starting Android Auto"
            assertEquals(expectedAlready, alreadySnap.tiles.first { it.profile.id == driver.id }.statusLabel)
            assertEquals(FooterTone.BUSY, alreadySnap.footerTone)

            val refusedSnap = policy.onAttemptDialResult(attemptId, KswCallBack.CallAddressResult.REFUSED).snapshot
            assertEquals("Bluetooth call refused", refusedSnap.tiles.first { it.profile.id == driver.id }.statusLabel)
            assertEquals(FooterTone.ERROR, refusedSnap.footerTone)

            val cancel = policy.onUserCancel(nowMs = 2_000L)
            policy.onTeardownCompleted(cancel.snapshot.retiringOperation!!.operationId, nowMs = 2_100L)
        }

        // Privacy hygiene: no MAC address in logs!
        assertTrue(
            "callAddress logs must never contain MAC addresses",
            logs.none { "02AA00000001" in it || "02:AA:00" in it || "02BB00000002" in it || "02:BB:00" in it },
        )
    }

    @Test
    fun `unit that never answers AT#IR does not call while HFP connected and calls once when HFP disconnected`() {
        val time = AtomicLong(100_000L)
        val lines = LinkedBlockingQueue<String>()
        val rx = LinkedBlockingQueue<ByteArray>()
        val atIrWrites = java.util.concurrent.atomic.AtomicInteger(0)
        // Unit announces initially, then NEVER answers AT#IR!
        val module = makeRealModule(time, lines, rx, presentProvider = { null }, atIrWrites = atIrWrites)
        try {
            module.ready()
            await("socket opened") { module.socketOpened }
            lines.add("IS100123456789ABIE\r\n")
            await("iPhone connected") { KswModule.activeIphoneAddress == "01:23:45:67:89:AB" }
            module.hold()
            await("hold applied") { module.isHoldingForTest }
            time.addAndGet(5_000L)

            // Case 1: HFP is still connected -> silence proves nothing, NO AT#CC, listener stays open, tile told ALREADY_ON_MODULE.
            Settings.System.putInt(app.contentResolver, KswCallBack.ON_PHONE, 1)
            KswSettingsCallCache.resetForTest()
            calls.elapsedClockMsForTest = { time.get() }
            val reported = ArrayList<KswCallBack.CallAddressResult>()
            val beforeTok1AtIr = atIrWrites.get()
            val tok1 = KswCallRetirementToken(attemptId = 20L)
            assertEquals(
                KswCallBack.CallAddressResult.QUEUED,
                calls.callAddressWithResult("01:23:45:67:89:AB", iphone = true, retirement = tok1, automatic = false, onResult = { reported += it }),
            )
            await("tok1 AT#IR sent") { atIrWrites.get() > beforeTok1AtIr && !module.isHoldingForTest }
            calls.callForButton(time.get())
            time.addAndGet(1_500L)
            calls.callForButton(time.get())
            assertTrue("unconfirmed AT#IR unit with HFP connected must NOT call", writes.isEmpty())
            assertEquals(
                listOf(KswCallBack.CallAddressResult.QUEUED, KswCallBack.CallAddressResult.ALREADY_ON_MODULE),
                reported,
            )

            // Re-announce & hold cleanly for Case 2 (clock is already > 1.5 s after tok1's AT#IR)
            time.addAndGet(2_000L)
            val beforeCase2Gen = KswModule.iphoneAnnouncementGeneration
            lines.add("IS100123456789ABIE\r\n")
            await("iPhone announced for Case 2") {
                KswModule.iphoneAnnouncementGeneration > beforeCase2Gen &&
                    KswModule.activeIphoneAddress == "01:23:45:67:89:AB"
            }
            module.hold()
            await("hold applied for Case 2") { module.isHoldingForTest }

            // Case 2: HFP is NOT connected -> phone is gone, sends EXACTLY ONE AT#CC!
            time.addAndGet(5_000L)
            Settings.System.putInt(app.contentResolver, KswCallBack.ON_PHONE, 0)
            KswSettingsCallCache.resetForTest()
            val beforeTok2AtIr = atIrWrites.get()
            val tok2 = KswCallRetirementToken(attemptId = 21L)
            assertEquals(
                KswCallBack.CallAddressResult.QUEUED,
                calls.callAddressWithResult("01:23:45:67:89:AB", iphone = true, retirement = tok2, automatic = false),
            )
            await("tok2 AT#IR sent") { atIrWrites.get() > beforeTok2AtIr && !module.isHoldingForTest }
            calls.callForButton(time.get())
            time.addAndGet(1_100L)
            calls.callForButton(time.get())
            assertEquals(listOf("AT#CC0123456789AB\r\n"), writes)

            // Regression (#22 Defect 1 / CR8-08): iPhone connecting AFTER AT#CC must NOT falsely confirm AT#IR!
            time.addAndGet(2_000L)
            val beforeReconnectGen = KswModule.iphoneAnnouncementGeneration
            lines.add("IS100123456789ABIE\r\n")
            await("iPhone reconnected after AT#CC") {
                KswModule.iphoneAnnouncementGeneration > beforeReconnectGen &&
                    KswModule.activeIphoneAddress == "01:23:45:67:89:AB"
            }
            assertFalse("connecting after AT#CC must never false-confirm AT#IR support", KswModule.atIrReannounceObserved)
            module.hold()
            await("hold applied after reconnect") { module.isHoldingForTest }
            time.addAndGet(5_000L)

            // Future tap while HFP is connected must STILL be protected (0 additional AT#CC)!
            Settings.System.putInt(app.contentResolver, KswCallBack.ON_PHONE, 1)
            KswSettingsCallCache.resetForTest()
            val beforeTok3AtIr = atIrWrites.get()
            val tok3 = KswCallRetirementToken(attemptId = 22L)
            calls.callAddressWithResult("01:23:45:67:89:AB", iphone = true, retirement = tok3, automatic = false)
            await("tok3 AT#IR sent") { atIrWrites.get() > beforeTok3AtIr && !module.isHoldingForTest }
            calls.callForButton(time.get())
            time.addAndGet(1_500L)
            calls.callForButton(time.get())
            assertEquals("O9 safeguard must stay intact on future taps", 1, writes.size)

            // O9: unit that ALSO lacks ksw_bluetooth (HfpRead.NOT_FOUND) -> HFP is NOT confirmed disconnected,
            // so silence after AT#IR MUST NOT call (risking a BT crash on a really-connected phone)!
            time.addAndGet(5_000L)
            val beforeMissingGen = KswModule.iphoneAnnouncementGeneration
            lines.add("IS100123456789ABIE\r\n")
            await("iPhone believed connected again") {
                KswModule.iphoneAnnouncementGeneration > beforeMissingGen &&
                    KswModule.activeIphoneAddress == "01:23:45:67:89:AB"
            }
            module.hold()
            await("hold applied before missing HFP check") { module.isHoldingForTest }
            time.addAndGet(5_000L)
            Settings.System.putString(app.contentResolver, KswCallBack.ON_PHONE, null)
            KswSettingsCallCache.resetForTest()
            assertEquals(KswSettingsCallCache.HfpRead.NOT_FOUND, KswSettingsCallCache.readHfp(app.contentResolver))
            val reportedMissing = ArrayList<KswCallBack.CallAddressResult>()
            val tok4 = KswCallRetirementToken(attemptId = 23L)
            calls.callAddressWithResult("01:23:45:67:89:AB", iphone = true, retirement = tok4, automatic = false, onResult = { reportedMissing += it })
            calls.callForButton(time.get())
            time.addAndGet(1_500L)
            calls.callForButton(time.get())
            assertEquals("unconfirmed AT#IR unit with missing HFP key must NOT call (O9)", 1, writes.size)
            assertEquals(
                listOf(KswCallBack.CallAddressResult.QUEUED, KswCallBack.CallAddressResult.ALREADY_ON_MODULE),
                reportedMissing,
            )
        } finally {
            module.close()
            rx.offer(ByteArray(0))
            await("module gone") { module.gone }
        }
    }
}
