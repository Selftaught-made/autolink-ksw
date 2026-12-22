package com.andrerinas.openheadunit.aap

import android.app.Application
import android.content.Context
import android.os.Build
import android.os.Looper
import android.provider.Settings as AndroidSettings
import com.andrerinas.openheadunit.connection.carplaynative.ksw.CallBackPolicy
import com.andrerinas.openheadunit.connection.carplaynative.ksw.KswBluetoothLine
import com.andrerinas.openheadunit.connection.carplaynative.ksw.KswCallBack
import com.andrerinas.openheadunit.connection.carplaynative.ksw.KswCallCover
import com.andrerinas.openheadunit.connection.carplaynative.ksw.KswCallRelease
import com.andrerinas.openheadunit.connection.carplaynative.ksw.KswCallRetirementToken
import com.andrerinas.openheadunit.connection.carplaynative.ksw.KswModule
import com.andrerinas.openheadunit.connection.carplaynative.ksw.KswSession
import com.andrerinas.openheadunit.connection.carplaynative.ksw.KswSettingsCallCache
import com.andrerinas.openheadunit.connection.carplaynative.ksw.KswStatus
import com.andrerinas.openheadunit.executive.AttemptTrigger
import com.andrerinas.openheadunit.executive.ConnectionMode
import com.andrerinas.openheadunit.executive.DisconnectReason
import com.andrerinas.openheadunit.executive.DriverProfile
import com.andrerinas.openheadunit.executive.EnrollmentState
import com.andrerinas.openheadunit.executive.ExecutiveConfig
import com.andrerinas.openheadunit.executive.ExecutiveLauncherController
import com.andrerinas.openheadunit.executive.ExecutiveProfileStore
import com.andrerinas.openheadunit.executive.ProjectionProtocol
import com.andrerinas.openheadunit.utils.Settings
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.mock
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration
import java.util.Random
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Deterministic regression tests + seeded 200-timeline randomized invariant checker
 * for Claude Round 5 adversarial audit findings (CR5-01..CR5-03).
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [Build.VERSION_CODES.Q])
class ClaudeR5AuditRemediationTest {

    private val app: Application = RuntimeEnvironment.getApplication()
    private lateinit var savedWriter: (String, ByteArray) -> Boolean
    private lateinit var savedStartingCheck: () -> Boolean

    private val driverAa = DriverProfile(
        id = "driver-aa",
        driverName = "Driver A",
        deviceLabel = "Android Phone",
        protocol = ProjectionProtocol.ANDROID_AUTO,
        bluetoothAddress = "02:AA:00:00:00:01",
        wppDeviceId = "aa-dev-1",
        enrollmentState = EnrollmentState.ENROLLED,
    )

    private val driverCp = DriverProfile(
        id = "driver-cp",
        driverName = "Driver B",
        deviceLabel = "iPhone",
        protocol = ProjectionProtocol.CARPLAY,
        bluetoothAddress = "02:BB:00:00:00:02",
        carPlayPairingId = "cp-pair-1",
        enrollmentState = EnrollmentState.ENROLLED,
    )

    @Before
    fun setUp() {
        savedWriter = KswBluetoothLine.writer
        savedStartingCheck = KswBluetoothLine.startingCheck
        KswStatus.resetCallStatusForTest()
        KswStatus.isKswBuildOverrideForTest = true
        setModuleActiveAddresses(null, null)
        app.getSharedPreferences("carplay_ksw", Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences("executive_launcher_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @After
    fun tearDown() {
        KswBluetoothLine.writer = savedWriter
        KswBluetoothLine.startingCheck = savedStartingCheck
        KswStatus.resetCallStatusForTest()
        setModuleActiveAddresses(null, null)
    }

    private fun setModuleActiveAddresses(androidAddr: String?, iphoneAddr: String?) {
        val currentField = KswModule::class.java.getDeclaredField("current").apply { isAccessible = true }
        if (androidAddr == null && iphoneAddr == null) {
            currentField.set(null, null)
            return
        }
        val moduleMock = mock<KswModule>()
        val snapClass = Class.forName("com.andrerinas.openheadunit.connection.carplaynative.ksw.KswModule\$RouterSnapshot")
        val ctor = snapClass.getDeclaredConstructor(
            Boolean::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType,
            String::class.java,
            String::class.java,
            Boolean::class.javaPrimitiveType,
            String::class.java,
            Long::class.javaPrimitiveType,
        ).apply { isAccessible = true }
        val snap = ctor.newInstance(
            iphoneAddr != null,
            androidAddr != null,
            iphoneAddr,
            androidAddr,
            false,
            null,
            0L,
        )
        KswModule::class.java.getDeclaredField("snapshot").apply { isAccessible = true }.set(moduleMock, snap)
        currentField.set(null, moduleMock)
    }

    private fun makeHost(
        arriving: AtomicBoolean = AtomicBoolean(false),
        busy: AtomicBoolean = AtomicBoolean(false),
    ): KswCallBack.Host = object : KswCallBack.Host {
        override fun busy(): Boolean = busy.get()
        override fun isBusyReadOnly(): Boolean = busy.get()
        override fun live(): KswSession? = null
        override fun sessionPhone(): String? = null
        override fun stopped(): Boolean = true
        override fun stoppedByUser(): Boolean = true
        override fun arriving(): Boolean = arriving.get()
        override fun mayStartAndroidAuto(): Boolean = false
        override fun onOtherPhone(): Boolean = false
        override fun androidAutoUp(): Boolean = true
        override fun onAndroidAutoDown(): Boolean = false
    }

    // --- CR5-01: Stuck-link clock must reset when link drops during quiet/boot/gap wait ---

    @Test
    fun `cr5_01 stuck-link clock resets when HFP or module link drops during quiet wait across all four scenarios and modes`() {
        KswStatus.setCallStatusOverrideForTest(KswStatus.VendorCallState.CLEAR)
        KswBluetoothLine.startingCheck = { false }
        val settings = Settings(app)
        settings.executiveLauncherEnabled = true
        var bootIdx = 900

        data class ReconnectScenario(
            val name: String,
            val isLinkedAt: (Long) -> Boolean,
            val expectTargetDial: Boolean,
        )

        val scenarios = listOf(
            ReconnectScenario("40_to_46_1_back_at_72_3", { t -> t in 40_000L..46_100L || t >= 72_300L }, expectTargetDial = false),
            ReconnectScenario("40_to_46_1_back_at_80", { t -> t in 40_000L..46_100L || t >= 80_000L }, expectTargetDial = false),
            ReconnectScenario("40_to_46_1_not_back", { t -> t in 40_000L..46_100L }, expectTargetDial = true),
            ReconnectScenario("40_never_drops", { t -> t >= 40_000L }, expectTargetDial = true),
        )

        val hfpFlag = AtomicInteger(0)
        KswSettingsCallCache.rawIntReaderForTest = { _, key ->
            if (key == KswCallRelease.ON_PHONE) hfpFlag.get() else 0
        }

        for (useModuleLink in listOf(false, true)) {
            val linkKind = if (useModuleLink) "module" else "hfp"
            for (mode in listOf(ConnectionMode.LAST_CONNECTED, ConnectionMode.PREFERRED_WITH_FALLBACK)) {
                val target = if (mode == ConnectionMode.LAST_CONNECTED) driverAa else driverCp
                val targetCmd = if (target.id == driverAa.id) "AT#CC02AA00000001" else "AT#CC02BB00000002"
                val isTargetIphone = target.protocol == ProjectionProtocol.CARPLAY

                for (scenario in scenarios) {
                    hfpFlag.set(0)
                    setModuleActiveAddresses(null, null)

                    val store = ExecutiveProfileStore(
                        prefs = app.getSharedPreferences("cr5_01_${linkKind}_${mode}_${scenario.name}", Context.MODE_PRIVATE)
                            .also { it.edit().clear().commit() },
                    )
                    store.save(
                        ExecutiveConfig(
                            mode = mode,
                            preferredProfileId = driverCp.id,
                            lastConnectedProfileId = driverAa.id,
                            lastConnectedAnchorAddress = driverAa.bluetoothAddress,
                            profiles = listOf(driverAa, driverCp),
                        )
                    )

                    val now = AtomicLong(25_400L)
                    val socketMtime = AtomicLong(7_800L) // quietUntil = 42.8s
                    val dials = CopyOnWriteArrayList<Pair<Long, String>>()
                    KswBluetoothLine.writer = { _, bytes ->
                        dials += now.get() to String(bytes).trim()
                        true
                    }

                    val cb = KswCallBack(app, makeHost())
                    cb.socketMadeAtProviderForTest = { socketMtime.get() }
                    cb.wallClockMsForTest = { now.get() }
                    cb.lookForTest(now.get())

                    val ctrl = ExecutiveLauncherController(
                        context = app, settings = settings, store = store,
                        clockMs = { now.get() }, bootCountProvider = { ++bootIdx }, activeCallProvider = { false },
                    )
                    val tokens = HashMap<Long, KswCallRetirementToken>()
                    ctrl.attachBridge(object : ExecutiveLauncherController.TransportBridge {
                        override fun startAndroidAutoForProfile(profile: DriverProfile, attemptId: Long) {
                            val tok = KswCallRetirementToken(attemptId)
                            tokens[attemptId] = tok
                            ctrl.onAutomaticAttemptDialQueued(attemptId)
                            val q = cb.callAddress(
                                rawAddress = profile.bluetoothAddress!!,
                                iphone = false,
                                retirement = tok,
                                automatic = true,
                                onRestartRetryQueued = { ctrl.onAutomaticAttemptDialQueued(attemptId) },
                                done = { _ -> ctrl.onAutomaticAttemptDialSent(attemptId) },
                            )
                            if (!q) ctrl.onAutomaticAttemptDialSent(attemptId)
                        }
                        override fun startCarPlayForProfile(profile: DriverProfile, attemptId: Long) {
                            val tok = KswCallRetirementToken(attemptId)
                            tokens[attemptId] = tok
                            ctrl.onAutomaticAttemptDialQueued(attemptId)
                            val q = cb.callAddress(
                                rawAddress = profile.bluetoothAddress!!,
                                iphone = true,
                                retirement = tok,
                                automatic = true,
                                onRestartRetryQueued = { ctrl.onAutomaticAttemptDialQueued(attemptId) },
                                done = { _ -> ctrl.onAutomaticAttemptDialSent(attemptId) },
                            )
                            if (!q) ctrl.onAutomaticAttemptDialSent(attemptId)
                        }
                        override fun disconnectAndroidAuto(operationId: Long, reason: DisconnectReason) {}
                        override fun disconnectCarPlay(operationId: Long, reason: DisconnectReason) {}
                        override fun cancelPendingBringUp(operationId: Long, protocol: ProjectionProtocol) {
                            tokens.values.forEach { cb.retireCall(it) }
                            ctrl.onTeardownCompleted(operationId)
                        }
                        override fun releasePendingReservation(operationId: Long, transportToken: String, protocol: ProjectionProtocol) {
                            ctrl.onTeardownCompleted(operationId)
                        }
                    })
                    ctrl.onServiceReady()
                    shadowOf(Looper.getMainLooper()).idle()
                    val firstAttemptId = ctrl.snapshot.value.activeAttempt!!.attemptId

                    var r1 = false
                    var r2 = false
                    while (now.get() < 120_000L && ctrl.snapshot.value.activeAttempt?.attemptId == firstAttemptId) {
                        now.addAndGet(1_000L)
                        if (!r1 && now.get() >= 46_100L) {
                            socketMtime.set(46_100L)
                            r1 = true
                        }
                        if (!r2 && now.get() >= 47_100L) {
                            socketMtime.set(47_100L)
                            r2 = true
                        }
                        val linked = scenario.isLinkedAt(now.get())
                        if (useModuleLink) {
                            hfpFlag.set(0)
                            setModuleActiveAddresses(
                                androidAddr = if (linked && !isTargetIphone) target.bluetoothAddress else null,
                                iphoneAddr = if (linked && isTargetIphone) target.bluetoothAddress else null,
                            )
                        } else {
                            setModuleActiveAddresses(null, null)
                            hfpFlag.set(if (linked) 1 else 0)
                        }
                        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1_000L))
                        cb.lookForTest(now.get())
                    }

                    val targetDials = dials.filter { it.second == targetCmd }
                    if (scenario.expectTargetDial) {
                        assertEquals(
                            "CR5-01 ($linkKind/$mode/${scenario.name}) expected 1 dial, got $dials",
                            1,
                            targetDials.size,
                        )
                    } else {
                        assertEquals(
                            "CR5-01 ($linkKind/$mode/${scenario.name}) must NOT hang up freshly reconnected phone; got $dials",
                            0,
                            targetDials.size,
                        )
                    }
                    cb.stop()
                }
            }
        }
        setModuleActiveAddresses(null, null)
    }

    @Test
    fun `cr5_01b unavailable or missing HFP read during quiet wait does not reset stuck-link clock`() {
        KswBluetoothLine.startingCheck = { false }
        KswStatus.setCallStatusOverrideForTest(KswStatus.VendorCallState.CLEAR)
        for (transientRead in listOf("UNAVAILABLE", "NOT_FOUND")) {
            val now = AtomicLong(40_000L)
            val socketMtime = AtomicLong(1_000L)
            val mode = AtomicReference("CONNECTED")
            KswSettingsCallCache.rawIntReaderForTest = { _, key ->
                if (key == KswCallRelease.ON_PHONE) {
                    when (mode.get()) {
                        "CONNECTED" -> 1
                        "NOT_FOUND" -> throw android.provider.Settings.SettingNotFoundException(key)
                        else -> throw RuntimeException("transient settings read failure")
                    }
                } else {
                    0
                }
            }
            val dials = CopyOnWriteArrayList<Pair<Long, String>>()
            KswBluetoothLine.writer = { _, bytes ->
                dials += now.get() to String(bytes).trim()
                true
            }
            val cb = KswCallBack(app, makeHost())
            cb.socketMadeAtProviderForTest = { socketMtime.get() }
            cb.wallClockMsForTest = { now.get() }
            cb.lookForTest(40_000L)

            val tok = KswCallRetirementToken(5011L)
            assertTrue(cb.callAddress(driverAa.bluetoothAddress!!, iphone = false, retirement = tok, automatic = true))

            // 40s: link is CONNECTED -> linkedSinceMs = 40_000
            cb.lookForTest(40_000L)
            assertEquals(0, dials.size)

            // 46.1s: BT restart starts 35s quiet window until 81.1s; during quiet, HFP read is UNAVAILABLE / NOT_FOUND
            now.set(46_100L)
            socketMtime.set(46_100L)
            mode.set(transientRead)
            cb.lookForTest(46_100L)
            now.set(60_000L)
            cb.lookForTest(60_000L)

            // 70s: HFP read recovers as still CONNECTED; at 82s (quiet over, 42s since 40s) stuck-link clock was NOT reset
            mode.set("CONNECTED")
            now.set(70_000L)
            cb.lookForTest(70_000L)
            assertEquals("Must still honor quiet window at 70s ($transientRead)", 0, dials.size)

            now.set(82_000L)
            cb.lookForTest(82_000L)
            assertEquals(
                "CR5-01 ($transientRead) must NOT clear stuck-link clock on non-DISCONNECTED read",
                1,
                dials.size,
            )
            cb.stop()
        }
    }

    // --- CR5-02: Auto-connect must NOT fire while SAME_PEER_RECOVERY is pending ---

    @Test
    fun `cr5_02 brief drop after manual tap during post-call boot window runs SAME_PEER_RECOVERY instead of switching to preferred driver`() {
        val settings = Settings(app)
        settings.executiveLauncherEnabled = true
        var bootIdx = 1100

        for (mode in listOf(ConnectionMode.PREFERRED, ConnectionMode.PREFERRED_WITH_FALLBACK, ConnectionMode.LAST_CONNECTED)) {
            for (unknownAtDrop in listOf(false, true)) {
                val store = ExecutiveProfileStore(
                    prefs = app.getSharedPreferences("cr5_02_${mode}_$unknownAtDrop", Context.MODE_PRIVATE)
                        .also { it.edit().clear().commit() },
                )
                store.save(
                    ExecutiveConfig(
                        mode = mode,
                        preferredProfileId = driverCp.id,
                        lastConnectedProfileId = driverAa.id,
                        lastConnectedAnchorAddress = driverAa.bluetoothAddress,
                        profiles = listOf(driverAa, driverCp),
                    )
                )
                val now = AtomicLong(10_000L)
                // Boot while call is active -> auto-connect is paused (autoEvaluatedForEpoch remains null)
                val callState = AtomicReference<Boolean?>(true)
                val ctrl = ExecutiveLauncherController(
                    context = app, settings = settings, store = store,
                    clockMs = { now.get() }, bootCountProvider = { ++bootIdx }, activeCallProvider = { callState.get() },
                )
                val started = CopyOnWriteArrayList<Pair<String, AttemptTrigger>>()
                ctrl.attachBridge(object : ExecutiveLauncherController.TransportBridge {
                    override fun startAndroidAutoForProfile(profile: DriverProfile, attemptId: Long) {
                        val trigger = ctrl.policy.currentAttempt()?.trigger ?: return
                        started += profile.id to trigger
                    }
                    override fun startCarPlayForProfile(profile: DriverProfile, attemptId: Long) {
                        val trigger = ctrl.policy.currentAttempt()?.trigger ?: return
                        started += profile.id to trigger
                    }
                    override fun disconnectAndroidAuto(operationId: Long, reason: DisconnectReason) {}
                    override fun disconnectCarPlay(operationId: Long, reason: DisconnectReason) {}
                    override fun cancelPendingBringUp(operationId: Long, protocol: ProjectionProtocol) {
                        ctrl.onTeardownCompleted(operationId)
                    }
                    override fun releasePendingReservation(operationId: Long, transportToken: String, protocol: ProjectionProtocol) {
                        ctrl.onTeardownCompleted(operationId)
                    }
                })
                ctrl.onServiceReady()
                shadowOf(Looper.getMainLooper()).idle()
                assertTrue("Boot call must pause auto-connect", ctrl.policy.needsAutoEvaluation())

                // Call ends at 210.1s; user immediately taps Android Auto driver before the next 2s poll!
                now.set(210_100L)
                callState.set(false)
                ctrl.onUserTapProfile(driverAa.id)
                shadowOf(Looper.getMainLooper()).idle()
                assertEquals(listOf(driverAa.id to AttemptTrigger.MANUAL), started.toList())

                // Session goes live at 213s
                now.set(213_000L)
                val res = ctrl.tryReserveAdmission(
                    transportToken = "aa:cr5_02",
                    protocol = ProjectionProtocol.ANDROID_AUTO,
                    verifiedAddress = driverAa.bluetoothAddress,
                    wppDeviceId = driverAa.wppDeviceId,
                ).reservation!!
                val tok = ctrl.commitReservation(
                    reservationId = res.reservationId,
                    verifiedAddress = driverAa.bluetoothAddress,
                    wppDeviceId = driverAa.wppDeviceId,
                )!!

                // Session drops briefly at 240s -> schedules SAME_PEER_RECOVERY (2s backoff, or 5s deferral if unknown)
                now.set(240_000L)
                if (unknownAtDrop) callState.set(null)
                ctrl.onSessionEnded(tok, DisconnectReason.TRANSIENT_TRANSPORT_LOSS)
                assertFalse(
                    "needsAutoEvaluation must be false while reconnect is pending ($mode/unknown=$unknownAtDrop)",
                    ctrl.policy.needsAutoEvaluation(),
                )
                assertEquals(
                    "reconnect pending for the current driver",
                    ctrl.policy.autoStartSkipReason(false),
                )

                // If unknown for 1s at drop, clear at 241s so the 2s poll at 242s sees clear BEFORE the 5s deferral timer!
                if (unknownAtDrop) {
                    now.set(241_000L)
                    callState.set(false)
                    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1_000L))
                }
                // Advance through both the 2s poll and the pending recovery timer (up to 6s)
                now.addAndGet(6_000L)
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(6_000L))

                assertEquals(
                    "Next attempt after drop must be SAME_PEER_RECOVERY for driver in use ($mode/unknown=$unknownAtDrop)",
                    listOf(driverAa.id to AttemptTrigger.MANUAL, driverAa.id to AttemptTrigger.SAME_PEER_RECOVERY),
                    started.toList(),
                )
            }
        }
    }

    // --- CR5-03: Module link coming up between pre-check and beforeWrite must veto and defer ---

    @Test
    fun `cr5_03 module link arriving between pre-check and beforeWrite vetoes automatic dial and dials after link drops`() {
        val hfpFlag = AtomicInteger(0) // HFP stays DISCONNECTED throughout — ONLY the module link changes!
        KswSettingsCallCache.rawIntReaderForTest = { _, key ->
            if (key == KswCallRelease.ON_PHONE) hfpFlag.get() else 0
        }
        KswStatus.setCallStatusOverrideForTest(KswStatus.VendorCallState.CLEAR)
        val written = CopyOnWriteArrayList<String>()
        KswBluetoothLine.writer = { _, bytes ->
            written += String(bytes).trim()
            true
        }

        // Inject module link arriving right after pre-check (on the 1st startingCheck call before sendIf enters beforeWrite!)
        val startCheckCount = AtomicInteger(0)
        val injectModuleLink = AtomicBoolean(true)
        KswBluetoothLine.startingCheck = {
            if (injectModuleLink.get() && startCheckCount.incrementAndGet() == 1) {
                setModuleActiveAddresses(androidAddr = driverAa.bluetoothAddress, iphoneAddr = null)
            }
            false
        }

        val cb = KswCallBack(app, makeHost())
        cb.socketMadeAtProviderForTest = { 1_000L }
        cb.wallClockMsForTest = { 100_000L }
        cb.lookForTest(50_000L)

        val tok = KswCallRetirementToken(503L)
        assertTrue(cb.callAddress(driverAa.bluetoothAddress!!, iphone = false, retirement = tok, automatic = true))

        // First call: pre-check sees module link null + HFP DISCONNECTED, then module link comes up before beforeWrite!
        // With automaticLink(request) in beforeWrite -> VETOED (0 bytes) and requeued!
        cb.callForButton(50_000L)
        assertEquals(
            "Module link appearing between pre-check and beforeWrite must veto automatic dial",
            0,
            written.size,
        )

        // While module link remains up (< 40s) -> still 0 bytes
        injectModuleLink.set(false)
        cb.callForButton(60_000L)
        assertEquals(0, written.size)

        // Module link drops -> queued request dials once!
        setModuleActiveAddresses(null, null)
        cb.callForButton(61_000L)
        assertEquals(listOf("AT#CC02AA00000001"), written.toList())
        cb.stop()
    }

    // --- Seeded 200-timeline randomized invariant checker ---

    @Test
    fun `cr5_random_timelines 200 seeded timelines enforce every UART safety, timing, target, and fresh-link invariant`() {
        KswBluetoothLine.startingCheck = { false }
        val settings = Settings(app)
        settings.executiveLauncherEnabled = true

        val hfpFlag = AtomicInteger(0)
        val callingSettingFlag = AtomicInteger(0)
        KswSettingsCallCache.rawIntReaderForTest = { _, key ->
            when (key) {
                KswCallRelease.ON_PHONE -> hfpFlag.get()
                KswCallCover.CALLING -> callingSettingFlag.get()
                else -> 0
            }
        }

        val modes = listOf(ConnectionMode.LAST_CONNECTED, ConnectionMode.PREFERRED, ConnectionMode.PREFERRED_WITH_FALLBACK)
        var totalDialsChecked = 0

        for (seed in 1L..200L) {
            val rng = Random(seed * 31_337L + 17L)
            val mode = modes[(seed % modes.size).toInt()]
            val store = ExecutiveProfileStore(
                prefs = app.getSharedPreferences("cr5_fuzz", Context.MODE_PRIVATE).also { it.edit().clear().commit() },
            )
            store.save(
                ExecutiveConfig(
                    mode = mode,
                    preferredProfileId = driverCp.id,
                    lastConnectedProfileId = driverAa.id,
                    lastConnectedAnchorAddress = driverAa.bluetoothAddress,
                    profiles = listOf(driverAa, driverCp),
                )
            )

            val startMs = 21_000L + rng.nextInt(8) * 1_000L
            val initialSocketMs = 6_000L + rng.nextInt(7) * 1_000L
            val now = AtomicLong(startMs)
            val socketMtime = AtomicLong(initialSocketMs)
            val arriving = AtomicBoolean(false)
            val busy = AtomicBoolean(false)
            val callState = AtomicReference<Boolean?>(false)

            var lastDialAtMs = Long.MIN_VALUE
            var lastRestartAtMs = initialSocketMs
            var hfpLinked = rng.nextInt(3) == 0
            var modAaLinked = rng.nextInt(4) == 0
            var modCpLinked = rng.nextInt(4) == 0
            var aaLinkSinceMs: Long? = if (hfpLinked || modAaLinked) startMs else null
            var cpLinkSinceMs: Long? = if (hfpLinked || modCpLinked) startMs else null
            var cancelled = false

            hfpFlag.set(if (hfpLinked) 1 else 0)
            callingSettingFlag.set(0)
            setModuleActiveAddresses(
                androidAddr = if (modAaLinked) driverAa.bluetoothAddress else null,
                iphoneAddr = if (modCpLinked) driverCp.bluetoothAddress else null,
            )
            KswStatus.setCallStatusOverrideForTest(KswStatus.VendorCallState.CLEAR)

            val cb = KswCallBack(app, makeHost(arriving = arriving, busy = busy))
            cb.socketMadeAtProviderForTest = { socketMtime.get() }
            cb.wallClockMsForTest = { now.get() }
            cb.lookForTest(now.get())

            val ctrl = ExecutiveLauncherController(
                context = app, settings = settings, store = store,
                clockMs = { now.get() }, bootCountProvider = { 2000 + seed.toInt() }, activeCallProvider = { callState.get() },
            )

            // Every single AT#CC write is checked against ALL 7 invariants!
            KswBluetoothLine.writer = { _, bytes ->
                val cmd = String(bytes).trim()
                val t = now.get()
                val activeAttempt = ctrl.snapshot.value.activeAttempt
                assertEquals("seed=$seed t=$t: must only send AT#CC during clear call state", false, callState.get())
                assertEquals("seed=$seed t=$t: calling setting must be 0", 0, callingSettingFlag.get())
                assertFalse("seed=$seed t=$t: must never dial over live session", busy.get())
                assertFalse("seed=$seed t=$t: must never dial while phone arriving", arriving.get())
                assertNotNull("seed=$seed t=$t: dial $cmd occurred with no active attempt", activeAttempt)
                val expectedMac = if (activeAttempt!!.profileId == driverAa.id) driverAa.bluetoothAddress!! else driverCp.bluetoothAddress!!
                val expectedCmd = "AT#CC" + expectedMac.replace(":", "")
                assertEquals("seed=$seed t=$t: dial must target active attempt's own phone", expectedCmd, cmd)
                assertTrue("seed=$seed t=$t: must respect START_MS (40s)", t >= CallBackPolicy.START_MS)
                if (lastDialAtMs != Long.MIN_VALUE) {
                    assertTrue(
                        "seed=$seed t=$t: must respect GAP_MS (20s), delta=${t - lastDialAtMs}",
                        t - lastDialAtMs >= CallBackPolicy.GAP_MS,
                    )
                }
                assertTrue(
                    "seed=$seed t=$t: must respect QUIET_MS (35s) from last restart $lastRestartAtMs, delta=${t - lastRestartAtMs}",
                    t - lastRestartAtMs >= CallBackPolicy.QUIET_MS,
                )
                val targetLinkStart = if (activeAttempt.profileId == driverAa.id) aaLinkSinceMs else cpLinkSinceMs
                val targetCurrentlyLinked = hfpLinked ||
                    (activeAttempt.profileId == driverAa.id && modAaLinked) ||
                    (activeAttempt.profileId == driverCp.id && modCpLinked)
                if (targetCurrentlyLinked && targetLinkStart != null) {
                    val age = t - targetLinkStart
                    assertTrue(
                        "seed=$seed t=$t: hung up fresh target link aged only ${age}ms (< 39000ms)!",
                        age >= 39_000L,
                    )
                }
                lastDialAtMs = t
                totalDialsChecked++
                true
            }

            val tokens = HashMap<Long, KswCallRetirementToken>()
            ctrl.attachBridge(object : ExecutiveLauncherController.TransportBridge {
                override fun startAndroidAutoForProfile(profile: DriverProfile, attemptId: Long) {
                    val tok = KswCallRetirementToken(attemptId)
                    tokens[attemptId] = tok
                    ctrl.onAutomaticAttemptDialQueued(attemptId)
                    val q = cb.callAddress(
                        rawAddress = profile.bluetoothAddress!!,
                        iphone = false,
                        retirement = tok,
                        automatic = true,
                        onRestartRetryQueued = { ctrl.onAutomaticAttemptDialQueued(attemptId) },
                        done = { _ -> ctrl.onAutomaticAttemptDialSent(attemptId) },
                    )
                    if (!q) ctrl.onAutomaticAttemptDialSent(attemptId)
                }
                override fun startCarPlayForProfile(profile: DriverProfile, attemptId: Long) {
                    val tok = KswCallRetirementToken(attemptId)
                    tokens[attemptId] = tok
                    ctrl.onAutomaticAttemptDialQueued(attemptId)
                    val q = cb.callAddress(
                        rawAddress = profile.bluetoothAddress!!,
                        iphone = true,
                        retirement = tok,
                        automatic = true,
                        onRestartRetryQueued = { ctrl.onAutomaticAttemptDialQueued(attemptId) },
                        done = { _ -> ctrl.onAutomaticAttemptDialSent(attemptId) },
                    )
                    if (!q) ctrl.onAutomaticAttemptDialSent(attemptId)
                }
                override fun disconnectAndroidAuto(operationId: Long, reason: DisconnectReason) {}
                override fun disconnectCarPlay(operationId: Long, reason: DisconnectReason) {}
                override fun cancelPendingBringUp(operationId: Long, protocol: ProjectionProtocol) {
                    tokens.values.forEach { cb.retireCall(it) }
                    ctrl.onTeardownCompleted(operationId)
                }
                override fun releasePendingReservation(operationId: Long, transportToken: String, protocol: ProjectionProtocol) {
                    ctrl.onTeardownCompleted(operationId)
                }
            })

            ctrl.onServiceReady()
            shadowOf(Looper.getMainLooper()).idle()

            // Schedule 0..2 random vendor BT restarts between 35s and 75s
            val restartTimes = (0 until rng.nextInt(3)).map { 35_000L + rng.nextInt(41) * 1_000L }.distinct().sorted()
            var restartIdx = 0
            val cancelAtMs = if (rng.nextInt(6) == 0) 45_000L + rng.nextInt(60) * 1_000L else Long.MAX_VALUE

            // Step 1s ticks from startMs to startMs + 130s
            val endMs = startMs + 130_000L
            while (now.get() < endMs) {
                now.addAndGet(1_000L)
                val t = now.get()

                // Random restarts (a restart drops module/HFP links realistically, or occasionally leaves them)
                if (restartIdx < restartTimes.size && t >= restartTimes[restartIdx]) {
                    socketMtime.set(t)
                    lastRestartAtMs = t
                    restartIdx++
                    if (rng.nextInt(4) != 0) {
                        hfpLinked = false
                        modAaLinked = false
                        modCpLinked = false
                    }
                } else {
                    // Realistic sticky link stretches (links hold for ~15-35s and drop/reconnect naturally)
                    if (if (hfpLinked) rng.nextInt(28) == 0 else rng.nextInt(16) == 0) hfpLinked = !hfpLinked
                    if (if (modAaLinked) rng.nextInt(28) == 0 else rng.nextInt(20) == 0) modAaLinked = !modAaLinked
                    if (if (modCpLinked) rng.nextInt(28) == 0 else rng.nextInt(20) == 0) modCpLinked = !modCpLinked
                }

                // Realistic call / unknown bursts (short active/unknown intervals returning to clear)
                if (callState.get() == false) {
                    val callRoll = rng.nextInt(35)
                    when (callRoll) {
                        0 -> {
                            callState.set(true)
                            callingSettingFlag.set(1)
                            KswStatus.setCallStatusOverrideForTest(KswStatus.VendorCallState.ACTIVE)
                        }
                        1 -> {
                            callState.set(null)
                            callingSettingFlag.set(0)
                            KswStatus.setCallStatusOverrideForTest(KswStatus.VendorCallState.UNKNOWN_OR_STALE)
                        }
                    }
                } else if (rng.nextInt(4) == 0) {
                    callState.set(false)
                    callingSettingFlag.set(0)
                    KswStatus.setCallStatusOverrideForTest(KswStatus.VendorCallState.CLEAR)
                }

                // Short passive arrival bursts and occasional live session arriving on its own
                if (arriving.get()) {
                    if (rng.nextInt(3) == 0) arriving.set(false)
                } else if (rng.nextInt(35) == 0) {
                    arriving.set(true)
                }
                if (!busy.get() && rng.nextInt(120) == 0) {
                    busy.set(true)
                }

                // Random user cancel
                if (!cancelled && t >= cancelAtMs) {
                    cancelled = true
                    ctrl.onUserCancel()
                }

                // Apply link state & track ground-truth link age (new only if down at a 1s check)
                hfpFlag.set(if (hfpLinked) 1 else 0)
                setModuleActiveAddresses(
                    androidAddr = if (modAaLinked) driverAa.bluetoothAddress else null,
                    iphoneAddr = if (modCpLinked) driverCp.bluetoothAddress else null,
                )
                val aaUp = hfpLinked || modAaLinked
                val cpUp = hfpLinked || modCpLinked
                aaLinkSinceMs = if (!aaUp) null else (aaLinkSinceMs ?: t)
                cpLinkSinceMs = if (!cpUp) null else (cpLinkSinceMs ?: t)

                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1_000L))
                cb.lookForTest(t)
            }
            cb.stop()
        }

        assertTrue(
            "Random timeline fuzzer must exercise a meaningful number of AT#CC dials (checked=$totalDialsChecked)",
            totalDialsChecked >= 40,
        )
    }
}
