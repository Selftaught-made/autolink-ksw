// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.connection.carplaynative.ksw

import android.Manifest
import android.app.Application
import android.content.Context
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.os.Looper
import android.provider.Settings as AndroidSettings
import com.andrerinas.openheadunit.location.GpsLocation
import com.andrerinas.openheadunit.location.SpeedVolume
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.time.Duration
import java.util.Collections
import java.util.Random
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * First car-test audit fixes (F1, F2, F4, F5, F6) verification tests T1–T6, T9–T11.
 * All Bluetooth addresses and coordinates are synthetic test values.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [Build.VERSION_CODES.Q])
class R2CarTestAuditFixesTest {

    private lateinit var app: Application
    private val writes = Collections.synchronizedList(ArrayList<String>())
    private val origWriter = KswBluetoothLine.writer
    private val origStarting = KswBluetoothLine.startingCheck
    private val origClock = KswBluetoothLine.clockMs
    private val origSleep = KswBluetoothLine.sleepMs

    private val fakeIphone = "02AA00000011"
    private val fakeIphoneColon = "02:AA:00:00:00:11"
    private val fakeAndroid = "02BB00000022"
    private val fakeAndroidColon = "02:BB:00:00:00:22"

    private val modules = ArrayList<KswModule>()
    private val fromPhones = ArrayList<LinkedBlockingQueue<ByteArray>>()

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication()
        ShadowLog.clear()
        writes.clear()
        KswStatus.resetCallStatusForTest()
        KswStatus.setCallStatusOverrideForTest(KswStatus.VendorCallState.CLEAR)
        KswSettingsCallCache.resetForTest()
        AndroidSettings.System.putInt(app.contentResolver, KswCallCover.CALLING, 0)
        AndroidSettings.System.putInt(app.contentResolver, KswCallRelease.ON_PHONE, 1)
        KswBluetoothLine.resetForTest()
        KswBluetoothLine.startingCheck = { false }
        KswBluetoothLine.clockMs = { 50_000L }
        KswBluetoothLine.sleepMs = {}
        KswBluetoothLine.writer = { _, bytes ->
            writes += String(bytes).trim()
            true
        }
        KswModule.resetIphonePresenceForTest()
        KswModule.androidAuto = null
        KswModule.androidAutoLive = null
        KswModule.setCarPlayAdmitted { true }
        ZjSocketKeeper.resetForTest()
        app.getSharedPreferences("carplay_ksw", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @After
    fun tearDown() {
        KswModule.androidAuto = null
        KswModule.androidAutoLive = null
        KswModule.setCarPlayAdmitted { true }
        modules.forEach { runCatching { it.close() } }
        fromPhones.forEach { it.offer(ByteArray(0)) }
        modules.forEach { m ->
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (!m.gone && System.nanoTime() < deadline) Thread.sleep(2)
        }
        modules.clear()
        fromPhones.clear()
        ZjSocketKeeper.resetForTest()
        KswBluetoothLine.writer = origWriter
        KswBluetoothLine.startingCheck = origStarting
        KswBluetoothLine.clockMs = origClock
        KswBluetoothLine.sleepMs = origSleep
        KswBluetoothLine.resetForTest()
        KswStatus.resetCallStatusForTest()
        KswSettingsCallCache.resetForTest()
    }

    private fun await(what: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!condition()) {
            assertTrue("timed out waiting for: $what", System.nanoTime() < deadline)
            Thread.sleep(2)
        }
    }

    private fun createRealModule(
        lines: LinkedBlockingQueue<String>,
        presentOnAtIr: AtomicReference<String?> = AtomicReference(null),
        busy: () -> Boolean = { false },
        onCarPlayLease: (ZjSharedStream.Lease) -> Unit = {},
        stopContacts: () -> Boolean = { true },
        clock: AtomicLong = AtomicLong(100_000L),
    ): KswModule {
        val control = {
            object : ZjControlPort {
                override fun read(timeoutMs: Int): ByteArray =
                    lines.poll(2, TimeUnit.MILLISECONDS)?.toByteArray() ?: ByteArray(0)
                override fun write(bytes: ByteArray): Boolean {
                    if (String(bytes).contains("AT#IR")) {
                        presentOnAtIr.get()?.let(lines::add)
                    }
                    return true
                }
                override fun close() = Unit
            }
        }
        val data = {
            val rx = LinkedBlockingQueue<ByteArray>()
            fromPhones += rx
            ZjSharedStream(
                object : InputStream() {
                    override fun read() = throw UnsupportedOperationException()
                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        val chunk = rx.take()
                        if (chunk.isEmpty()) return -1
                        val n = minOf(len, chunk.size)
                        chunk.copyInto(b, off, 0, n)
                        return n
                    }
                },
                ByteArrayOutputStream(),
            ) { rx.offer(ByteArray(0)) }
        }
        return KswModule(
            openControl = control,
            openData = data,
            busy = busy,
            onCarPlay = onCarPlayLease,
            log = {},
            clock = clock::get,
            stopContacts = stopContacts,
        ).also { modules += it }
    }

    private fun openUnitFacts(
        linkedProvider: () -> String?,
        hfpProvider: () -> Boolean? = { true },
        callingProvider: () -> Boolean? = { false },
        vendorClearProvider: () -> Boolean = { true },
        callStatusProvider: () -> Int? = { 0 },
        onBeforeSend: (() -> Unit)? = null,
    ): KswCallRelease.Facts {
        val realUnitFacts = KswCallRelease.UnitFacts(app.contentResolver, app)
        return object : KswCallRelease.Facts {
            override fun calling(): Boolean? = callingProvider()
            override fun hfpConnected(): Boolean? = hfpProvider()
            override fun linked(): String? = linkedProvider()
            override fun callStatus(): Int? = callStatusProvider()
            override fun vendorCallClear(): Boolean = vendorClearProvider()
            override fun leased(carPlay: Boolean): String? = realUnitFacts.leased(carPlay)
            override fun iphone(address: String): Boolean = realUnitFacts.iphone(address)
            // Uses the REAL UnitFacts.heldBack(carPlay) — never faked!
            override fun heldBack(carPlay: Boolean): Boolean = realUnitFacts.heldBack(carPlay)
            override fun send(stillFine: () -> Boolean): Boolean? = realUnitFacts.send(stillFine)
            override fun send(
                target: String?,
                scope: KswCallRelease.ReleaseScope,
                preWriteStillFine: () -> Boolean,
                blockingStillFine: () -> Boolean,
            ): Boolean? {
                onBeforeSend?.invoke()
                return realUnitFacts.send(target, scope, preWriteStillFine, blockingStillFine)
            }
        }
    }

    // -------------------------------------------------------------------------
    // T1: Lease ends, DT, iPhone announced again while not admitted:
    //     iphoneConnected == true, carPlayActive == false, leaseCarPlay == true.
    // -------------------------------------------------------------------------
    @Test
    fun `T1 parked iPhone after CarPlay lease end and DT leaves iphoneConnected true and leaseCarPlay true but carPlayActive false`() {
        val lines = LinkedBlockingQueue<String>()
        val presentOnAtIr = AtomicReference<String?>("IS10${fakeIphone}IE\r\n")
        val carPlayAdmitted = AtomicBoolean(true)
        val leases = CopyOnWriteArrayList<ZjSharedStream.Lease>()
        KswModule.setCarPlayAdmitted { carPlayAdmitted.get() }

        val m = createRealModule(
            lines = lines,
            presentOnAtIr = presentOnAtIr,
            busy = { false },
            onCarPlayLease = { leases += it },
        )
        m.ready()
        await("CarPlay lease issued") { leases.size == 1 && KswModule.carPlayActive }
        assertTrue("iphoneConnected must be true during CarPlay lease", KswModule.iphoneConnected)
        assertTrue("carPlayActive must be true during CarPlay lease", KswModule.carPlayActive)

        // CarPlay ends / user switches to AA (CarPlay no longer admitted), then DT arrives and AT#IR re-announces IS10.
        carPlayAdmitted.set(false)
        leases[0].close()
        lines.add("DT\r\n")

        // Wait for DT -> replace -> AT#IR -> IS10 (parked unadmitted iPhone) to settle.
        await("parked iPhone re-announced with carPlayActive cleared") {
            KswModule.iphoneConnected && !KswModule.carPlayActive
        }
        assertTrue("parked iPhone keeps iphoneConnected=true", KswModule.iphoneConnected)
        assertFalse("parked unadmitted iPhone must have carPlayActive=false", KswModule.carPlayActive)
        assertTrue(
            "trap documented: raw router leaseCarPlay stays true even after lease ended",
            KswModule.snapshotLeasedCarPlayForTest,
        )
    }

    // -------------------------------------------------------------------------
    // T2: Real KswModule + real UnitFacts.heldBack: AA release goes out with a parked iPhone.
    // -------------------------------------------------------------------------
    @Test
    fun `T2 real KswModule and real UnitFacts heldBack release Android Auto HFP while iPhone is parked`() {
        val lines = LinkedBlockingQueue<String>()
        val presentOnAtIr = AtomicReference<String?>("IS10${fakeIphone}IE\r\n")
        val carPlayAdmitted = AtomicBoolean(true)
        val leases = CopyOnWriteArrayList<ZjSharedStream.Lease>()
        KswModule.setCarPlayAdmitted { carPlayAdmitted.get() }
        app.getSharedPreferences("carplay_ksw", Context.MODE_PRIVATE).edit()
            .putStringSet("iphones", setOf(fakeIphone))
            .commit()

        val m = createRealModule(
            lines = lines,
            presentOnAtIr = presentOnAtIr,
            busy = { false },
            onCarPlayLease = { leases += it },
        )
        m.ready()
        await("initial CarPlay lease") { leases.size == 1 && KswModule.carPlayActive }

        // Switch to Android Auto: CarPlay not admitted, lease closes, DT triggers AT#IR -> parked IS10.
        carPlayAdmitted.set(false)
        leases[0].close()
        lines.add("DT\r\n")
        await("parked iPhone with carPlayActive false") { KswModule.iphoneConnected && !KswModule.carPlayActive }

        // Real KswCallRelease using REAL UnitFacts.heldBack(carPlay = false).
        val facts = openUnitFacts(linkedProvider = { fakeAndroid })
        val release = KswCallRelease(app, facts, io = Executor { it.run() })
        release.begin(carPlay = false, peer = fakeAndroidColon, releaseMedia = true)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(CallReleasePolicy.FIRST_MS + 1_000L))
        release.end()
        shadowOf(Looper.getMainLooper()).idle()

        assertTrue("AT#DA<AA> must be sent even with parked iPhone, writes=$writes", writes.contains("AT#DA$fakeAndroid"))
        assertTrue("AT#SE<AA> must be sent even with parked iPhone, writes=$writes", writes.contains("AT#SE$fakeAndroid"))
        assertFalse("must never send AT#SE for parked iPhone", writes.any { it.contains(fakeIphone) })
    }

    // -------------------------------------------------------------------------
    // T3: CarPlay lease active, CarPlay live after handoff, and CarPlay starting during confirmation
    //     all hold Android Auto release back.
    // -------------------------------------------------------------------------
    @Test
    fun `T3 active CarPlay lease, live CarPlay after handoff, and mid-confirmation CarPlay start all hold back AA release`() {
        val lines = LinkedBlockingQueue<String>()
        val presentOnAtIr = AtomicReference<String?>("IS10${fakeIphone}IE\r\n")
        val carPlayLive = AtomicBoolean(false)
        val carPlayAdmitted = AtomicBoolean(true)
        val leases = CopyOnWriteArrayList<ZjSharedStream.Lease>()
        KswModule.setCarPlayAdmitted { carPlayAdmitted.get() }

        val m = createRealModule(
            lines = lines,
            presentOnAtIr = presentOnAtIr,
            busy = { carPlayLive.get() },
            onCarPlayLease = { leases += it },
        )
        m.ready()
        await("active CarPlay lease") { leases.size == 1 && KswModule.carPlayActive }

        // (a) Active CarPlay lease holds back AA release and logs the updated F1 message.
        val factsA = openUnitFacts(linkedProvider = { fakeAndroid })
        val relA = KswCallRelease(app, factsA, io = Executor { it.run() })
        relA.begin(carPlay = false, peer = fakeAndroidColon, releaseMedia = true)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(CallReleasePolicy.FIRST_MS + 2_000L))
        relA.end()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("active CarPlay lease must hold back AA release", 0, writes.size)
        assertTrue(
            "held-back log must use updated F1 text",
            ShadowLog.getLogs().any { it.msg.contains("held back (CarPlay active or Bluetooth starting)") },
        )

        // (b) CarPlay becomes live and hands off/closes its bootstrap lease: still held back!
        carPlayLive.set(true)
        leases[0].close()
        await("lease retired while CarPlay live") { !leases[0].active }
        Thread.sleep(60)
        assertTrue("carPlayActive must stay true while CarPlay is live after handoff", KswModule.carPlayActive)

        val relB = KswCallRelease(app, openUnitFacts(linkedProvider = { fakeAndroid }), io = Executor { it.run() })
        relB.begin(carPlay = false, peer = fakeAndroidColon, releaseMedia = true)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(CallReleasePolicy.FIRST_MS + 2_000L))
        relB.end()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("live CarPlay after lease handoff must hold back AA release", 0, writes.size)

        // (c) CarPlay starts BETWEEN look() and the serial write inside confirm() -> vetoed by preWriteStillFine!
        carPlayLive.set(false)
        carPlayAdmitted.set(false)
        lines.add("DT\r\n")
        await("parked iPhone, carPlayActive false") { KswModule.iphoneConnected && !KswModule.carPlayActive }

        val factsC = openUnitFacts(
            linkedProvider = { fakeAndroid },
            onBeforeSend = {
                // CarPlay becomes live right after look() passed heldBack == false, before serial write!
                carPlayLive.set(true)
            },
        )
        val relC = KswCallRelease(app, factsC, io = Executor { it.run() })
        relC.begin(carPlay = false, peer = fakeAndroidColon, releaseMedia = true)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(CallReleasePolicy.FIRST_MS + 2_000L))
        relC.end()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("CarPlay becoming active during confirmation must veto write", 0, writes.size)
    }

    // -------------------------------------------------------------------------
    // T4: iPhone owns HFP -> AA calls command not sent. Call active or unknown -> nothing sent.
    // -------------------------------------------------------------------------
    @Test
    fun `T4 iPhone owning HFP blocks Android calls release and active or unknown call status blocks all writes`() {
        app.getSharedPreferences("carplay_ksw", Context.MODE_PRIVATE).edit()
            .putStringSet("iphones", setOf(fakeIphone))
            .commit()

        // (a) iPhone owns HFP -> AT#SE is NOT sent (with releaseMedia=false, zero writes; with releaseMedia=true, never AT#SE).
        val relOther = KswCallRelease(app, openUnitFacts(linkedProvider = { fakeIphone }), io = Executor { it.run() })
        relOther.begin(carPlay = false, peer = fakeAndroidColon, releaseMedia = false)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(CallReleasePolicy.FIRST_MS + 2_000L))
        relOther.end()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("must send nothing when iPhone owns HFP and media release is off", 0, writes.size)

        val relOtherMedia = KswCallRelease(app, openUnitFacts(linkedProvider = { fakeIphone }), io = Executor { it.run() })
        relOtherMedia.begin(carPlay = false, peer = fakeAndroidColon, releaseMedia = true)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(CallReleasePolicy.FIRST_MS + 2_000L))
        relOtherMedia.end()
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse("AT#SE must NEVER be sent when iPhone owns HFP", writes.any { it.startsWith("AT#SE") })
        writes.clear()

        // (b) Active call -> nothing sent.
        val relCall = KswCallRelease(
            app,
            openUnitFacts(
                linkedProvider = { fakeAndroid },
                callingProvider = { true },
                vendorClearProvider = { false },
                callStatusProvider = { 6 },
            ),
            io = Executor { it.run() },
        )
        relCall.begin(carPlay = false, peer = fakeAndroidColon, releaseMedia = true)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(CallReleasePolicy.FIRST_MS + 2_000L))
        relCall.end()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("active call must send nothing", 0, writes.size)

        // (c) Unknown call status -> nothing sent.
        val relUnknown = KswCallRelease(
            app,
            openUnitFacts(
                linkedProvider = { fakeAndroid },
                callingProvider = { null },
                vendorClearProvider = { false },
                callStatusProvider = { null },
            ),
            io = Executor { it.run() },
        )
        relUnknown.begin(carPlay = false, peer = fakeAndroidColon, releaseMedia = true)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(CallReleasePolicy.FIRST_MS + 2_000L))
        relUnknown.end()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("unknown call status must send nothing", 0, writes.size)
    }

    // -------------------------------------------------------------------------
    // T5: Daemon model, 100 seeds: iPhone parked, AA live, 2 release DTs per session,
    //     random late iPhone bytes, session ends, iPhone tapped again -> 0 crashes, 0 AA bytes to iPhone.
    // -------------------------------------------------------------------------
    @Test
    fun `T5 daemon model 100 seeds parked iPhone with AA live release DTs and late bytes has 0 crashes and 0 AA bytes to iPhone`() {
        var totalCrashes = 0
        var totalWrongAaBytes = 0
        var totalIphoneReServed = 0

        for (seed in 1L..100L) {
            val rnd = Random(seed)
            val daemon = Cr701SocketSafetyTest.GocsdkDaemon(rnd)
            val ip = Cr701SocketSafetyTest.GocsdkDaemon.Phone(true, fakeIphone, rnd)
            var now = 100_000L
            var aaLive = false
            var cpAdmitted = false
            var cpLeases = 0
            var activeLease: ZjSharedStream.Lease? = null

            ZjSocketKeeper.resetForTest()
            ZjSocketKeeper.schedulerForTest = { delayMs, task -> daemon.at(delayMs, task) }

            val router = ZjModuleRouter(
                openControl = {
                    if (daemon.deadUntil > daemon.now) null
                    else object : ZjControlPort {
                        override fun read(timeoutMs: Int): ByteArray? {
                            if (daemon.deadUntil > daemon.now) return null
                            val s = daemon.ctl
                            daemon.ctl = ""
                            return s.toByteArray()
                        }
                        override fun write(bytes: ByteArray): Boolean {
                            daemon.cmd(String(bytes))
                            return true
                        }
                        override fun close() = Unit
                    }
                },
                openData = {
                    daemon.open()?.also { ZjSocketKeeper.newerOpened() }
                },
                mayArm = { !aaLive },
                mayOpen = { true },
                carPlayWanted = { cpAdmitted },
                onAndroidAuto = { l ->
                    // Attempt to write AA bytes if ever erroneously offered while iPhone is bound.
                    runCatching { l.send(ByteArray(1200) { 0x41 }) }
                    l.close()
                },
                onCarPlay = { l, _ ->
                    cpLeases++
                    activeLease = l
                    runCatching { l.send(ByteArray(64) { 0x55 }) }
                },
                log = {},
                androidAutoWanted = { !cpAdmitted },
                androidAutoLive = { aaLive },
                carPlayLive = { false },
                retire = { s, replaced -> ZjSocketKeeper.keep(s, replaced) },
            )

            fun stepFor(ms: Long) {
                val end = now + ms
                while (now < end) {
                    now += 50L
                    daemon.now = now
                    router.step(now)
                    daemon.tick()
                    if (daemon.crash != null) {
                        totalCrashes++
                        daemon.crash = null
                    }
                }
            }

            try {
                // 1. iPhone connects initially, then CarPlay is NOT admitted (parked iPhone).
                stepFor(200L)
                daemon.connect(ip)
                stepFor(300L)
                assertTrue("seed $seed: iPhone must be parked", router.iphoneConnected)
                assertEquals("seed $seed: unadmitted iPhone must not get CarPlay lease", 0, cpLeases)

                // 2. Android Auto goes live.
                aaLive = true
                stepFor(200L)

                // 3. Two release DTs (AT#SE) during live AA session, with random late iPhone bytes before/between/after.
                repeat(2) {
                    if (rnd.nextBoolean()) daemon.fromPhone(ip, 9 + rnd.nextInt(32))
                    stepFor(50L + rnd.nextInt(150).toLong())
                    // Release DT on control line while iPhone SPP remains open (or reconnects via AT#IR).
                    daemon.ctl += "DT\r\n"
                    stepFor(50L + rnd.nextInt(100).toLong())
                    daemon.fromPhone(ip, 9 + rnd.nextInt(32))
                    stepFor(100L + rnd.nextInt(300).toLong())
                }

                // 4. AA session ends; random late iPhone bytes; user taps iPhone tile again.
                aaLive = false
                if (rnd.nextBoolean()) daemon.fromPhone(ip, 12)
                stepFor(300L)
                cpAdmitted = true
                router.release(now)
                stepFor(1_500L)
                if (cpLeases > 0) totalIphoneReServed++
                activeLease?.close()
                stepFor(300L)
            } finally {
                router.close()
                daemon.closeAllSockets()
            }
            totalWrongAaBytes += daemon.wrongAaBytesToIphone
        }

        assertEquals("100-seed parked iPhone + AA live + 2 release DTs must have 0 daemon crashes", 0, totalCrashes)
        assertEquals("0 AA bytes may ever reach an announced iPhone", 0, totalWrongAaBytes)
        assertEquals("iPhone tapped again after AA ended must be served across all 100 seeds", 100, totalIphoneReServed)
    }

    // -------------------------------------------------------------------------
    // T6: Contact stop: none during Android Auto, 4 after it ends with iPhone still there,
    //     and 4 again after a new announcement.
    // -------------------------------------------------------------------------
    @Test
    fun `T6 contact stop sends none during Android Auto, four after it ends, and four again after new announcement`() {
        val lines = LinkedBlockingQueue<String>()
        val clock = AtomicLong(100_000L)
        val aaActive = AtomicBoolean(true)
        val psCount = AtomicInteger(0)
        KswModule.androidAuto = { aaActive.get() }
        KswModule.setCarPlayAdmitted { false }

        val m = createRealModule(
            lines = lines,
            busy = { false },
            stopContacts = { psCount.incrementAndGet(); true },
            clock = clock,
        )
        m.ready()
        await("module socket open") { m.socketOpened }

        // iPhone announced while Android Auto holds the module -> 0 AT#PS even as clock advances 30 s.
        lines.add("IS10${fakeIphone}IE\r\n")
        await("iPhone connected") { KswModule.iphoneConnected }
        repeat(15) {
            clock.addAndGet(2_000L)
            Thread.sleep(15)
        }
        assertEquals("must send 0 AT#PS while Android Auto is active", 0, psCount.get())

        // Android Auto ends with iPhone still there -> 4 AT#PS stops (at 0, 2, 5, 9 s).
        aaActive.set(false)
        await("first AT#PS after AA ends") { psCount.get() >= 1 }
        for (step in listOf(2_000L, 3_000L, 4_000L, 10_000L, 10_000L)) {
            clock.addAndGet(step)
            Thread.sleep(25)
        }
        await("four AT#PS after AA ends") { psCount.get() == 4 }
        // Advance another 30 s: no 5th stop.
        repeat(5) { clock.addAndGet(6_000L); Thread.sleep(15) }
        assertEquals("must stop at 4 AT#PS for one presence", 4, psCount.get())

        // DT then new IS10 announcement -> 4 more AT#PS (8 total).
        lines.add("DT\r\n")
        await("iPhone disconnected") { !KswModule.iphoneConnected }
        lines.add("IS10${fakeIphone}IE\r\n")
        await("iPhone re-announced") { KswModule.iphoneConnected }
        await("5th AT#PS on new announcement") { psCount.get() >= 5 }
        for (step in listOf(2_000L, 3_000L, 4_000L, 10_000L)) {
            clock.addAndGet(step)
            Thread.sleep(25)
        }
        await("eight AT#PS total") { psCount.get() == 8 }
        assertEquals("must send exactly 4 more AT#PS after new announcement", 8, psCount.get())
    }

    // -------------------------------------------------------------------------
    // T9: Per-phone 15 s call gap & different-phone result / 6 s wait (F4).
    // -------------------------------------------------------------------------
    @Test
    fun `T9 per-phone call gap respects DT at 5_3s, ignores 50ms DT, falls back at 6s, keeps 15s same phone, and honors retired token`() {
        fun makeCallback(clock: AtomicLong): KswCallBack = KswCallBack(
            app,
            object : KswCallBack.Host {
                override fun busy() = false
                override fun live(): KswSession? = null
                override fun stopped() = true
                override fun stoppedByUser() = true
                override fun arriving() = false
                override fun mayStartAndroidAuto() = false
                override fun onOtherPhone() = false
                override fun androidAutoUp() = true
                override fun onAndroidAutoDown() = false
            },
        ).apply { elapsedClockMsForTest = { clock.get() } }

        // Ensure HFP reads disconnected so only DT / 6 s resolves different-phone wait.
        AndroidSettings.System.putInt(app.contentResolver, KswCallRelease.ON_PHONE, 0)
        KswSettingsCallCache.resetForTest()

        // (a) iPhone called at t=0, DT at 50 ms (ignored), DT at 5.3 s -> Android sends right after 5.3 s DT!
        run {
            writes.clear()
            val clock = AtomicLong(100_000L)
            val cb = makeCallback(clock)
            val tokIp = KswCallRetirementToken()
            val tokAa = KswCallRetirementToken()
            cb.callAddressWithResult(fakeIphoneColon, iphone = true, retirement = tokIp, automatic = false)
            cb.lookForTest(100_000L)
            assertEquals(listOf("AT#CC$fakeIphone"), writes)

            // Queue Android at t=+100 ms; immediate hang-up DT at t=+50 ms must NOT unblock Android!
            KswModule.notifyDisconnectForTest()
            cb.lookForTest(100_050L)
            cb.callAddressWithResult(fakeAndroidColon, iphone = false, retirement = tokAa, automatic = false)
            cb.lookForTest(100_100L)
            cb.lookForTest(102_500L)
            cb.lookForTest(105_200L)
            assertEquals("50ms hang-up DT must not unblock different phone early", 1, writes.size)

            // Real failure DT at t=+5300 ms -> Android goes out immediately after DT!
            KswModule.notifyDisconnectForTest()
            cb.lookForTest(105_300L)
            assertEquals(
                "different phone must dial immediately after DT >= 2s (5.3s)",
                listOf("AT#CC$fakeIphone", "AT#CC$fakeAndroid"),
                writes,
            )
            cb.stop()
        }

        // (b) Without any result (no DT, no HFP), different phone sends at 6 s (not 5999 ms).
        run {
            writes.clear()
            val clock = AtomicLong(200_000L)
            val cb = makeCallback(clock)
            cb.callAddressWithResult(fakeIphoneColon, iphone = true, retirement = KswCallRetirementToken(), automatic = false)
            cb.lookForTest(200_000L)
            assertEquals(1, writes.size)

            cb.callAddressWithResult(fakeAndroidColon, iphone = false, retirement = KswCallRetirementToken(), automatic = false)
            cb.lookForTest(205_999L)
            assertEquals("without result, different phone must wait until 6 s", 1, writes.size)
            cb.lookForTest(206_000L)
            assertEquals("without result, different phone must dial at 6 s", listOf("AT#CC$fakeIphone", "AT#CC$fakeAndroid"), writes)
            cb.stop()
        }

        // (c) Same phone still waits 15 s (even if DT arrived at 5.3 s).
        run {
            writes.clear()
            val clock = AtomicLong(300_000L)
            val cb = makeCallback(clock)
            cb.callAddressWithResult(fakeIphoneColon, iphone = true, retirement = KswCallRetirementToken(), automatic = false)
            cb.lookForTest(300_000L)
            KswModule.notifyDisconnectForTest()
            cb.lookForTest(305_300L)
            cb.callAddressWithResult(fakeIphoneColon, iphone = true, retirement = KswCallRetirementToken(), automatic = false)
            cb.lookForTest(314_999L)
            assertEquals("same phone must wait full 15 s", 1, writes.size)
            cb.lookForTest(315_000L)
            assertEquals("same phone dials at 15 s", listOf("AT#CC$fakeIphone", "AT#CC$fakeIphone"), writes)
            cb.stop()
        }

        // (d) Retired token sends nothing.
        run {
            writes.clear()
            val clock = AtomicLong(400_000L)
            val cb = makeCallback(clock)
            cb.callAddressWithResult(fakeIphoneColon, iphone = true, retirement = KswCallRetirementToken(), automatic = false)
            cb.lookForTest(400_000L)
            val tokAa = KswCallRetirementToken()
            cb.callAddressWithResult(fakeAndroidColon, iphone = false, retirement = tokAa, automatic = false)
            cb.retireCall(tokAa)
            KswModule.notifyDisconnectForTest()
            cb.lookForTest(405_300L)
            cb.lookForTest(406_000L)
            assertEquals("retired token must send nothing", 1, writes.size)
            cb.stop()
        }
    }

    // -------------------------------------------------------------------------
    // T10: Redial: each drop reason logged (no address); unknown call status keeps it pending;
    //      retired token drops it.
    // -------------------------------------------------------------------------
    @Test
    fun `T10 pending DT redial survives unknown call status, drops on retired token, and logs each drop reason without address`() {
        val busy = AtomicBoolean(false)
        val arriving = AtomicBoolean(false)
        val clock = AtomicLong(500_000L)
        fun makeCallback(): KswCallBack = KswCallBack(
            app,
            object : KswCallBack.Host {
                override fun busy() = busy.get()
                override fun live(): KswSession? = null
                override fun stopped() = true
                override fun stoppedByUser() = true
                override fun arriving() = arriving.get()
                override fun mayStartAndroidAuto() = false
                override fun onOtherPhone() = false
                override fun androidAutoUp() = true
                override fun onAndroidAutoDown() = false
            },
        ).apply { elapsedClockMsForTest = { clock.get() } }

        // (a) Unknown call status when DT >= 2 s arrives must NOT drop pending redial;
        //     once call status becomes CLEAR, the single follow-up queues and fires at 15 s!
        run {
            ShadowLog.clear()
            writes.clear()
            busy.set(false); arriving.set(false)
            KswStatus.setCallStatusOverrideForTest(KswStatus.VendorCallState.CLEAR)
            val cb = makeCallback()
            val tok = KswCallRetirementToken()
            cb.callAddressWithResult(fakeAndroidColon, iphone = false, retirement = tok, automatic = false)
            cb.lookForTest(500_000L)
            assertEquals(1, writes.size)

            // Vendor call status becomes UNKNOWN right as DT arrives at +5.3 s.
            KswStatus.setCallStatusOverrideForTest(KswStatus.VendorCallState.UNKNOWN_OR_STALE)
            KswModule.notifyDisconnectForTest()
            cb.lookForTest(505_300L)
            cb.lookForTest(506_000L)
            assertEquals("must not dial while call status unknown", 1, writes.size)
            assertFalse(
                "unknown call status must NOT drop pending DT redial",
                ShadowLog.getLogs().any { it.msg.contains("pending DT follow-up") && it.msg.contains("dropped:") },
            )

            // Call status clears at +7 s -> single follow-up is queued and goes out at +15 s!
            KswStatus.setCallStatusOverrideForTest(KswStatus.VendorCallState.CLEAR)
            cb.lookForTest(507_000L)
            assertTrue(
                "once call status clears, follow-up must be queued",
                ShadowLog.getLogs().any { it.msg.contains("queued single follow-up") },
            )
            cb.lookForTest(514_999L)
            assertEquals("follow-up still respects 15 s same-phone gap", 1, writes.size)
            cb.lookForTest(515_000L)
            assertEquals("follow-up must fire at 15 s after surviving unknown call status", 2, writes.size)
            cb.stop()
        }

        // (b) Retired token while pending (waiting for idle) drops it and logs reason without address.
        run {
            ShadowLog.clear()
            writes.clear()
            busy.set(false); arriving.set(false)
            KswStatus.setCallStatusOverrideForTest(KswStatus.VendorCallState.CLEAR)
            val cb = makeCallback()
            val tok = KswCallRetirementToken()
            cb.callAddressWithResult(fakeAndroidColon, iphone = false, retirement = tok, automatic = false)
            cb.lookForTest(600_000L)
            KswStatus.setCallStatusOverrideForTest(KswStatus.VendorCallState.UNKNOWN_OR_STALE)
            KswModule.notifyDisconnectForTest()
            cb.lookForTest(605_300L)

            tok.retire()
            cb.lookForTest(606_000L)
            KswStatus.setCallStatusOverrideForTest(KswStatus.VendorCallState.CLEAR)
            cb.lookForTest(620_000L)
            assertEquals("retired token must not fire follow-up", 1, writes.size)
            val dropLines = ShadowLog.getLogs().filter { it.msg.contains("pending DT follow-up") && it.msg.contains("dropped:") }
            assertTrue("retired token drop must be logged: $dropLines", dropLines.any { it.msg.contains("attempt token retired") })
            assertTrue("drop log must contain no address", dropLines.none { it.msg.contains(fakeAndroid, ignoreCase = true) })
            cb.stop()
        }

        // (c) Verify drop reasons are logged for busy, arriving, superseded, cancelled, and stopped (no address).
        val dropCases: List<Pair<String, (KswCallBack) -> Unit>> = listOf(
            "session busy" to { cb -> busy.set(true); cb.lookForTest(702_500L) },
            "phone arriving" to { cb -> arriving.set(true); cb.lookForTest(702_500L) },
            "superseded by newer call request" to { cb ->
                cb.callAddressWithResult(fakeIphoneColon, iphone = true, retirement = KswCallRetirementToken(), automatic = false)
            },
            "cancelled" to { cb -> cb.cancelOther() },
            "callback stopped" to { cb -> cb.stop() },
        )
        for ((expectedReason, trigger) in dropCases) {
            ShadowLog.clear()
            busy.set(false); arriving.set(false)
            KswStatus.setCallStatusOverrideForTest(KswStatus.VendorCallState.CLEAR)
            val cb = makeCallback()
            cb.callAddressWithResult(fakeAndroidColon, iphone = false, retirement = KswCallRetirementToken(), automatic = false)
            cb.lookForTest(700_000L)
            trigger(cb)
            val dropLines = ShadowLog.getLogs().filter { it.msg.contains("pending DT follow-up") && it.msg.contains("dropped:") }
            assertTrue(
                "expected drop log containing '$expectedReason', got: ${dropLines.map { it.msg }}",
                dropLines.any { it.msg.contains(expectedReason) },
            )
            assertTrue(
                "drop log for '$expectedReason' must never contain BT address",
                dropLines.none { it.msg.contains(fakeAndroid, ignoreCase = true) || it.msg.contains(fakeAndroidColon, ignoreCase = true) },
            )
            cb.stop()
        }
    }

    private fun timeoutCallback(clock: AtomicLong) = KswCallBack(
        app,
        object : KswCallBack.Host {
            override fun busy() = false
            override fun live(): KswSession? = null
            override fun stopped() = true
            override fun stoppedByUser() = true
            override fun arriving() = false
            override fun mayStartAndroidAuto() = false
            override fun onOtherPhone() = false
            override fun androidAutoUp() = true
            override fun onAndroidAutoDown() = false
        },
    ).apply {
        elapsedClockMsForTest = { clock.get() }
        listenForDisconnectsForTest()
    }

    @Test
    fun `R14 a DT from the unit's own 20 s timeout gets no follow-up call`() {
        writes.clear()
        KswStatus.setCallStatusOverrideForTest(KswStatus.VendorCallState.CLEAR)
        AndroidSettings.System.putInt(app.contentResolver, KswCallRelease.ON_PHONE, 0)
        KswSettingsCallCache.resetForTest()
        val clock = AtomicLong(800_000L)
        val cb = timeoutCallback(clock)
        cb.callAddressWithResult(fakeIphoneColon, iphone = true, retirement = KswCallRetirementToken(), automatic = false)
        cb.lookForTest(800_000L)
        assertEquals(1, writes.size)
        clock.set(820_120L)
        KswModule.notifyDisconnectForTest()
        for (t in listOf(820_123L, 820_140L, 821_000L, 823_000L, 840_000L)) { clock.set(t); cb.lookForTest(t) }
        assertEquals("the unit's Bluetooth restarts now, so nothing may be sent", 1, writes.size)
        cb.stop()
    }

    @Test
    fun `R14 a tap right after the unit's timeout waits 1 s and is not lost`() {
        writes.clear()
        KswStatus.setCallStatusOverrideForTest(KswStatus.VendorCallState.CLEAR)
        AndroidSettings.System.putInt(app.contentResolver, KswCallRelease.ON_PHONE, 0)
        KswSettingsCallCache.resetForTest()
        val clock = AtomicLong(900_000L)
        val cb = timeoutCallback(clock)
        cb.callAddressWithResult(fakeIphoneColon, iphone = true, retirement = KswCallRetirementToken(), automatic = false)
        cb.lookForTest(900_000L)
        clock.set(920_120L)
        KswModule.notifyDisconnectForTest()
        clock.set(920_123L)
        cb.callAddressWithResult(fakeAndroidColon, iphone = false, retirement = KswCallRetirementToken(), automatic = false)
        cb.lookForTest(920_123L)
        clock.set(921_100L)
        cb.lookForTest(921_100L)
        assertEquals("held while the unit's Bluetooth goes down", 1, writes.size)
        clock.set(921_130L)
        cb.lookForTest(921_130L)
        assertEquals("the tap goes out after the hold", listOf("AT#CC$fakeIphone", "AT#CC$fakeAndroid"), writes)
        cb.stop()
    }

    @Test
    fun `R14 a call the unit starts by itself times out and a waiting tap is held too`() {
        writes.clear()
        KswStatus.setCallStatusOverrideForTest(KswStatus.VendorCallState.CLEAR)
        AndroidSettings.System.putInt(app.contentResolver, KswCallRelease.ON_PHONE, 0)
        KswSettingsCallCache.resetForTest()
        val clock = AtomicLong(700_000L)
        val cb = timeoutCallback(clock)
        KswModule.notifyDisconnectForTest()
        clock.set(700_003L)
        cb.callAddressWithResult(fakeIphoneColon, iphone = true, retirement = KswCallRetirementToken(), automatic = false)
        cb.lookForTest(700_003L)
        assertEquals(emptyList<String>(), writes)
        clock.set(701_000L)
        cb.lookForTest(701_000L)
        assertEquals(listOf("AT#CC$fakeIphone"), writes)
        cb.stop()
    }

    @Test
    fun `R14 with the unit's Bluetooth off nothing is called until it is on again`() {
        writes.clear()
        KswStatus.setCallStatusOverrideForTest(KswStatus.VendorCallState.CLEAR)
        AndroidSettings.System.putInt(app.contentResolver, KswCallRelease.ON_PHONE, 0)
        AndroidSettings.System.putInt(app.contentResolver, KswCallBack.BT_SWITCH, 0)
        KswSettingsCallCache.resetForTest()
        val clock = AtomicLong(600_000L)
        val cb = timeoutCallback(clock)
        val results = mutableListOf<KswCallBack.CallAddressResult>()
        try {
            cb.callAddressWithResult(fakeIphoneColon, iphone = true, retirement = KswCallRetirementToken(), automatic = false, onResult = { results += it })
            for (t in listOf(600_000L, 601_000L, 630_000L)) { clock.set(t); cb.lookForTest(t) }
            assertEquals(emptyList<String>(), writes)
            assertEquals(listOf(KswCallBack.CallAddressResult.QUEUED, KswCallBack.CallAddressResult.BLUETOOTH_OFF), results)
            AndroidSettings.System.putInt(app.contentResolver, KswCallBack.BT_SWITCH, 1)
            clock.set(631_000L)
            cb.lookForTest(631_000L)
            assertEquals(listOf("AT#CC$fakeIphone"), writes)
            assertEquals(KswCallBack.CallAddressResult.QUEUED, results.last())
        } finally {
            AndroidSettings.System.putInt(app.contentResolver, KswCallBack.BT_SWITCH, 1)
            cb.stop()
        }
    }

    // -------------------------------------------------------------------------
    // T11: New last-known location log contains no coordinates (F6).
    // -------------------------------------------------------------------------
    @Test
    fun `T11 GpsLocation last known location log reports presence and age with no coordinates`() {
        val fakeLoc = Location(LocationManager.GPS_PROVIDER).apply {
            latitude = 37.4219983
            longitude = -122.0840575
            altitude = 12.5
            time = 1_700_000_000_000L
        }
        val formatted = GpsLocation.formatLastKnownLocationLog(fakeLoc, nowWallMs = 1_700_000_042_000L)
        assertTrue("must indicate presence: $formatted", formatted.contains("present"))
        assertTrue("must include age: $formatted", formatted.contains("age=42s"))
        assertFalse("must not contain latitude: $formatted", formatted.contains("37.42"))
        assertFalse("must not contain longitude: $formatted", formatted.contains("122.08"))

        val formattedNull = GpsLocation.formatLastKnownLocationLog(null, nowWallMs = 1_700_000_042_000L)
        assertTrue("null must indicate unavailable: $formattedNull", formattedNull.contains("unavailable"))

        // Also exercise real GpsLocation.start() with Robolectric ShadowLocationManager and verify ShadowLog has no coordinates!
        ShadowLog.clear()
        val shadowApp = shadowOf(app)
        shadowApp.grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        val lm = app.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val shadowLm = shadowOf(lm)
        shadowLm.setProviderEnabled(LocationManager.GPS_PROVIDER, true)
        shadowLm.setLastKnownLocation(LocationManager.GPS_PROVIDER, fakeLoc)

        val gps = GpsLocation(app)
        try {
            gps.start()
        } finally {
            gps.stop()
        }
        val allLogs = ShadowLog.getLogs().map { it.msg }
        assertTrue("start() must log last known location presence", allLogs.any { it.contains("last known location present") })
        assertFalse("no log line from GpsLocation.start() may contain latitude", allLogs.any { it.contains("37.42") })
        assertFalse("no log line from GpsLocation.start() may contain longitude", allLogs.any { it.contains("122.08") })
    }
}
