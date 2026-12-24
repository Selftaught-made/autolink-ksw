package com.andrerinas.openheadunit.connection.wifi.modes.nativeaa.zbt

import android.app.Application
import android.content.Context
import android.os.Build
import com.andrerinas.openheadunit.connection.wifi.modes.nativeaa.ExternalBtTransportPolicy
import com.andrerinas.openheadunit.connection.wifi.modes.nativeaa.ExternalBtTransportPolicy.Route
import com.andrerinas.openheadunit.connection.wifi.modes.nativeaa.NativeAaHandshakeManager
import com.andrerinas.openheadunit.executive.ConnectionMode
import com.andrerinas.openheadunit.executive.DriverProfile
import com.andrerinas.openheadunit.executive.EnrollmentState
import com.andrerinas.openheadunit.executive.ExecutiveConfig
import com.andrerinas.openheadunit.executive.ExecutiveLauncherController
import com.andrerinas.openheadunit.executive.ExecutiveProfileStore
import com.andrerinas.openheadunit.executive.ProjectionProtocol
import com.andrerinas.openheadunit.utils.AppLog
import com.andrerinas.openheadunit.utils.Settings
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
import org.robolectric.annotation.ConscryptMode
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.SocketTimeoutException

/**
 * Verifies UP-06 (ZBT post-session reconnect) against AutoLink's Executive & service rules
 * using the real [ZbtAaCarrier], [NativeAaHandshakeManager.shouldServeZbtHandshake],
 * [ExecutiveLauncherController], and a controlled clock.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [Build.VERSION_CODES.Q])
@ConscryptMode(ConscryptMode.Mode.OFF)
class Up06ZbtAutoLinkRulesTest {

    private val app: Application get() = RuntimeEnvironment.getApplication()
    private var oldLogger: AppLog.Logger? = null
    private var nowMs = 100_000L

    private val allowedMacBare = "AABBCCDDEE01"
    private val allowedMacColon = "AA:BB:CC:DD:EE:01"
    private val unknownMacBare = "112233445566"

    @Before
    fun setUp() {
        app.getSharedPreferences(Settings.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        ZbtDaemonReachability.forget()
        oldLogger = AppLog.LOGGER
        AppLog.LOGGER = object : AppLog.Logger {
            override fun println(priority: Int, tag: String, msg: String) = Unit
        }
    }

    @After
    fun tearDown() {
        ZbtDaemonReachability.forget()
        oldLogger?.let { AppLog.LOGGER = it }
    }

    private data class Step(val bytes: ByteArray? = null, val before: () -> Unit = {})
    private fun frame(id: Int, body: ByteArray = byteArrayOf()) = ZbtFraming.encodeFrame(body, id)
    private fun peer(connected: Boolean = true, macBare: String = allowedMacBare) =
        byteArrayOf(0x10, 1, 0x18, if (connected) 1 else 0, 0x3a, macBare.length.toByte()) + macBare.toByteArray()
    private fun presence(connected: Boolean = true, macBare: String = allowedMacBare) =
        frame(ZbtMessages.LINK_INFO2, peer(connected, macBare))

    private fun openChannel(
        steps: List<Step>,
        control: (Int, ByteArray) -> Unit,
        rfcomm: (ByteArray) -> Unit,
        onEof: () -> Unit,
    ): ZbtByteChannel {
        val queue = ArrayDeque(steps)
        val source = object : InputStream() {
            var data = byteArrayOf()
            var offset = 0
            override fun read(): Int = error("bulk reads only")
            override fun read(target: ByteArray, off: Int, len: Int): Int {
                if (offset == data.size) {
                    val step = queue.removeFirstOrNull() ?: run { onEof(); return -1 }
                    step.before()
                    data = step.bytes ?: throw SocketTimeoutException()
                    offset = 0
                }
                val size = minOf(len, data.size - offset)
                data.copyInto(target, off, offset, offset + size)
                offset += size
                return size
            }
        }
        return ZbtByteChannel(source, ByteArrayOutputStream(), control, rfcomm).also { it.sendRequestInit() }
    }

    private fun controllerFor(mode: ConnectionMode): ExecutiveLauncherController {
        val settings = Settings(app)
        settings.executiveLauncherEnabled = true
        val store = ExecutiveProfileStore(app)
        val profile = DriverProfile(
            id = "driver-1",
            driverName = "Driver One",
            deviceLabel = "Phone One",
            protocol = ProjectionProtocol.ANDROID_AUTO,
            bluetoothAddress = allowedMacColon,
            enrollmentState = EnrollmentState.ENROLLED,
        )
        store.save(
            ExecutiveConfig(
                mode = mode,
                profiles = listOf(profile),
                lastConnectedProfileId = profile.id,
                lastConnectedAnchorAddress = allowedMacColon,
            )
        )
        return ExecutiveLauncherController(
            context = app,
            settings = settings,
            store = store,
            clockMs = { nowMs },
            activeCallProvider = { false },
        )
    }

    private fun runAfterSessionScenario(
        secondChannelSteps: List<Step>,
        mayServePeer: (String?) -> Boolean,
        isRunningExtra: () -> Boolean = { true },
    ): Int = runBlocking {
        var running = true
        var connected = false
        var opens = 0
        var served = 0
        val carrier = ZbtAaCarrier(
            serve = { link ->
                served++
                if (served == 1) {
                    connected = true
                    delay(20)
                    connected = false
                } else {
                    running = false
                }
                link.close()
            },
            isRunning = { running && isRunningExtra() },
            isSessionConnected = { connected },
            isSettling = { false },
            isHandshakeInFlight = { false },
            mayServeHandshake = { true },
            onPhoneEvidence = {},
            openChannel = { _, control, rfcomm ->
                opens++
                if (opens == 1) {
                    openChannel(listOf(Step(presence(true, allowedMacBare))), control, rfcomm, onEof = {})
                } else {
                    openChannel(secondChannelSteps, control, rfcomm, onEof = { running = false })
                }
            },
            now = { nowMs },
            elapsedNow = { nowMs },
            sessionCheckEveryMs = 1L,
            mayServePeer = { peerMac ->
                if (served == 0) true else mayServePeer(peerMac)
            },
        )
        withTimeout(5_000) { carrier.run() }
        served
    }

    private fun freshArrivalSteps(macBare: String = allowedMacBare): List<Step> = listOf(
        Step(frame(ZbtMessages.INIT_INFO)),
        Step(presence(true, allowedMacBare)),
        Step(presence(false, allowedMacBare)) { nowMs += 10_000L },
        Step(presence(true, macBare)) { nowMs += 1_000L },
        Step { nowMs += 20_000L },
    )

    @Test
    fun `ZBT rearms through its module after a session`() {
        assertTrue(ExternalBtTransportPolicy.rearmsWithoutAndroidRadio(Route.ZBT))
    }

    @Test
    fun `same phone still reported as connected after a session starts nothing`() {
        val controller = controllerFor(ConnectionMode.FIRST_AVAILABLE)
        val served = runAfterSessionScenario(
            secondChannelSteps = listOf(
                Step(frame(ZbtMessages.INIT_INFO)),
                Step(presence(true, allowedMacBare)),
                Step { nowMs += 60_000L },
            ),
            mayServePeer = { peerMac ->
                NativeAaHandshakeManager.shouldServeZbtHandshake(
                    peerMac = peerMac,
                    userExitedAa = false,
                    ignitionOff = false,
                    serviceStopping = false,
                    otherSessionLive = false,
                    executiveAdmissionGate = { controller.allowsEarlyArrival(ProjectionProtocol.ANDROID_AUTO, it) },
                )
            },
        )
        assertEquals(1, served)
    }

    @Test
    fun `fresh arrival after a session is accepted for the allowed driver`() {
        val controller = controllerFor(ConnectionMode.FIRST_AVAILABLE)
        val served = runAfterSessionScenario(
            secondChannelSteps = freshArrivalSteps(allowedMacBare),
            mayServePeer = { peerMac ->
                NativeAaHandshakeManager.shouldServeZbtHandshake(
                    peerMac = peerMac,
                    userExitedAa = false,
                    ignitionOff = false,
                    serviceStopping = false,
                    otherSessionLive = false,
                    executiveAdmissionGate = { controller.allowsEarlyArrival(ProjectionProtocol.ANDROID_AUTO, it) },
                )
            },
        )
        assertEquals(2, served)
    }

    @Test
    fun `fresh arrival after a session is refused after Stop`() {
        val controller = controllerFor(ConnectionMode.FIRST_AVAILABLE)
        // 1. Service-level Stop (userExitedAA = true)
        val servedUserExit = runAfterSessionScenario(
            secondChannelSteps = freshArrivalSteps(allowedMacBare),
            mayServePeer = { peerMac ->
                NativeAaHandshakeManager.shouldServeZbtHandshake(
                    peerMac = peerMac,
                    userExitedAa = true,
                    ignitionOff = false,
                    serviceStopping = false,
                    otherSessionLive = false,
                    executiveAdmissionGate = { controller.allowsEarlyArrival(ProjectionProtocol.ANDROID_AUTO, it) },
                )
            },
        )
        assertEquals(1, servedUserExit)

        // 2. Executive Stop hold (onUserDisconnect)
        controller.onUserDisconnect()
        val servedExecStop = runAfterSessionScenario(
            secondChannelSteps = freshArrivalSteps(allowedMacBare),
            mayServePeer = { peerMac ->
                NativeAaHandshakeManager.shouldServeZbtHandshake(
                    peerMac = peerMac,
                    userExitedAa = false,
                    ignitionOff = false,
                    serviceStopping = false,
                    otherSessionLive = false,
                    executiveAdmissionGate = { controller.allowsEarlyArrival(ProjectionProtocol.ANDROID_AUTO, it) },
                )
            },
        )
        assertEquals(1, servedExecStop)
    }

    @Test
    fun `fresh arrival after a session is refused in Manual mode without a tap`() {
        val controller = controllerFor(ConnectionMode.MANUAL)
        val served = runAfterSessionScenario(
            secondChannelSteps = freshArrivalSteps(allowedMacBare),
            mayServePeer = { peerMac ->
                NativeAaHandshakeManager.shouldServeZbtHandshake(
                    peerMac = peerMac,
                    userExitedAa = false,
                    ignitionOff = false,
                    serviceStopping = false,
                    otherSessionLive = false,
                    executiveAdmissionGate = { controller.allowsEarlyArrival(ProjectionProtocol.ANDROID_AUTO, it) },
                )
            },
        )
        assertEquals(1, served)
    }

    @Test
    fun `fresh arrival after a session is refused for a phone without a profile`() {
        val controller = controllerFor(ConnectionMode.FIRST_AVAILABLE)
        val served = runAfterSessionScenario(
            secondChannelSteps = freshArrivalSteps(unknownMacBare),
            mayServePeer = { peerMac ->
                NativeAaHandshakeManager.shouldServeZbtHandshake(
                    peerMac = peerMac,
                    userExitedAa = false,
                    ignitionOff = false,
                    serviceStopping = false,
                    otherSessionLive = false,
                    executiveAdmissionGate = { controller.allowsEarlyArrival(ProjectionProtocol.ANDROID_AUTO, it) },
                )
            },
        )
        assertEquals(1, served)
    }

    @Test
    fun `fresh arrival after a session is refused while ignition is off, another session is live, or service stops`() {
        val controller = controllerFor(ConnectionMode.FIRST_AVAILABLE)

        val servedIgnitionOff = runAfterSessionScenario(
            secondChannelSteps = freshArrivalSteps(allowedMacBare),
            mayServePeer = { peerMac ->
                NativeAaHandshakeManager.shouldServeZbtHandshake(
                    peerMac = peerMac,
                    userExitedAa = false,
                    ignitionOff = true,
                    serviceStopping = false,
                    otherSessionLive = false,
                    executiveAdmissionGate = { controller.allowsEarlyArrival(ProjectionProtocol.ANDROID_AUTO, it) },
                )
            },
        )
        assertEquals(1, servedIgnitionOff)

        val servedOtherDriver = runAfterSessionScenario(
            secondChannelSteps = freshArrivalSteps(allowedMacBare),
            mayServePeer = { peerMac ->
                NativeAaHandshakeManager.shouldServeZbtHandshake(
                    peerMac = peerMac,
                    userExitedAa = false,
                    ignitionOff = false,
                    serviceStopping = false,
                    otherSessionLive = true,
                    executiveAdmissionGate = { controller.allowsEarlyArrival(ProjectionProtocol.ANDROID_AUTO, it) },
                )
            },
        )
        assertEquals(1, servedOtherDriver)

        assertFalse(
            NativeAaHandshakeManager.shouldServeZbtHandshake(
                peerMac = allowedMacColon,
                userExitedAa = false,
                ignitionOff = false,
                serviceStopping = true,
                otherSessionLive = false,
                executiveAdmissionGate = { controller.allowsEarlyArrival(ProjectionProtocol.ANDROID_AUTO, it) },
            )
        )
    }
}
