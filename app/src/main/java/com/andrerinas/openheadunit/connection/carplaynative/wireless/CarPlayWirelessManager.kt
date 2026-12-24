package com.andrerinas.openheadunit.connection.carplaynative.wireless

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.Context
import android.net.wifi.WifiManager
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Looper
import android.os.SystemClock
import com.andrerinas.openheadunit.BuildConfig
import com.andrerinas.openheadunit.connection.carplaybox.BoxAudioSink
import com.andrerinas.openheadunit.connection.carplaybox.BoxVideoSink
import com.andrerinas.openheadunit.connection.carplaynative.BoxGate
import com.andrerinas.openheadunit.connection.carplaynative.CarPlayIdentityFile
import com.andrerinas.openheadunit.connection.carplaynative.CarPlayNativeInfo
import com.andrerinas.openheadunit.connection.carplaynative.CarPlayNativeManager
import com.andrerinas.openheadunit.connection.carplaynative.CarPlayNativeProduct
import com.andrerinas.openheadunit.connection.carplaynative.CarPlayNativeSession.Phase
import com.andrerinas.openheadunit.connection.carplaynative.CarPlaySigner
import com.andrerinas.openheadunit.connection.carplaynative.SignerException
import com.andrerinas.openheadunit.connection.carplaynative.airplay.AirPlayServer
import com.andrerinas.openheadunit.connection.carplaynative.airplay.AirPlayStorage
import com.andrerinas.openheadunit.connection.carplaynative.airplay.AirPlayTouchReport
import com.andrerinas.openheadunit.connection.carplaynative.iap2.Iap2Csm
import com.andrerinas.openheadunit.connection.carplaynative.iap2.Iap2FormatException
import com.andrerinas.openheadunit.connection.carplaynative.iap2.Iap2Frame
import com.andrerinas.openheadunit.connection.carplaynative.iap2.Iap2Link
import com.andrerinas.openheadunit.connection.carplaynative.iap2.Iap2Messages
import com.andrerinas.openheadunit.connection.carplaynative.ksw.CallMicrophone
import com.andrerinas.openheadunit.connection.carplaynative.ksw.KswCarPlay
import com.andrerinas.openheadunit.connection.carplaynative.ksw.KswModule
import com.andrerinas.openheadunit.connection.wifi.P2pGroupClaims
import com.andrerinas.openheadunit.connection.carplaynative.ksw.Opus
import com.andrerinas.openheadunit.connection.carplaynative.ksw.StartSessionRepeat
import com.andrerinas.openheadunit.connection.carplaynative.ksw.StoppedIphone
import com.andrerinas.openheadunit.connection.carplaynative.ksw.ZjSharedStream
import com.andrerinas.openheadunit.connection.carplaynative.usb.BlockingDuplexByteStream
import com.andrerinas.openheadunit.connection.wifi.direct.WifiDirectCompat
import com.andrerinas.openheadunit.utils.AppLog
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.Closeable
import java.io.File
import java.io.IOException
import com.andrerinas.openheadunit.connection.carplaynative.ksw.KswAudioProfile
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Native Wireless CarPlay controller:
 * - Listens for Bluetooth RFCOMM iAP2 from a paired iPhone ([CarPlayBluetoothIap2])
 * - Runs iAP2 MFi auth, wireless identification, Wi-Fi info (0x5703), and wireless StartSession (0x4301)
 * - Advertises `_airplay._tcp.local` via [CarPlayMdnsResponder] on the active Wi-Fi/AP interface
 * - Serves AirPlay video/audio/touch over normal Android TCP/UDP sockets ([AirPlayServer]) on port 7000
 */
class CarPlayWirelessManager(
    private val context: Context,
    private val video: BoxVideoSink,
    private val audio: BoxAudioSink,
    private val gate: BoxGate,
    private val aaSessionLive: () -> Boolean,
    private val displaySize: () -> Pair<Int, Int>,
    private val densityDpi: () -> Int,
    private val onRaiseScreen: () -> Unit,
    private val clock: () -> Long = SystemClock::elapsedRealtime,
    private val options: () -> com.andrerinas.openheadunit.connection.carplaynative.CarPlayNativeOptions = {
        com.andrerinas.openheadunit.connection.carplaynative.CarPlayNativeOptions()
    },
    private val link: () -> LinkConfig = { LinkConfig(CarPlayWirelessLink.DEFAULT, "", "") },
    /** Android Auto is up and makes the Wi-Fi Direct group; two groups at once end each other. */
    private val androidAutoHostsGroup: () -> Boolean = { false },
    /** The network interfaces the iPhone may be offered; replaced only by tests, which have no Wi-Fi of their own. */
    private val networkInterfaces: () -> List<NetworkInterface>? = { NetworkInterface.getNetworkInterfaces()?.toList() },
    /** CR7-11: live night mode callback evaluated on each GET /info so connect value matches live value. */
    private val currentNightMode: (() -> Boolean)? = null,
) : Closeable {

    /** The link the user chose, read at each [start]. */
    class LinkConfig(val link: CarPlayWirelessLink, val ssid: String, val password: String)

    /** Effective `/info` capability identity captured when AirPlayServer starts (CR7-11: nightMode excluded; CR7-14: CarPlay fpsMode + dropped-frame fallback). */
    internal data class EffectiveOfferConfig(
        val disableAudioOutput: Boolean,
        val fps: Int,
        val rightHandDrive: Boolean,
        val overrideDpi: Int,
        val showOemIcon: Boolean,
        val fpsMode: com.andrerinas.openheadunit.utils.Settings.CarPlayFpsMode = com.andrerinas.openheadunit.utils.Settings.CarPlayFpsMode.AUTO,
        val droppedFramesFallback: Boolean = false,
        val primaryInputTouch: Boolean = false,
    )

    @Volatile private var activeOfferConfig: EffectiveOfferConfig? = null
    @Volatile private var restartListenerAfterSessionEnd: Boolean = false
    /** CR7-14: latched after dropped frames in a >30 fps session so the NEXT session negotiates 30 fps. */
    @Volatile internal var fallbackTo30NextSession: Boolean = false
        private set
    @Volatile private var activeNegotiatedFps: Int = 30
    @Volatile private var sessionStartDroppedFrames: Long = 0L

    /** Clears the dropped-frame 30 fps fallback latch when the user changes CarPlay's FPS setting. */
    fun clearDroppedFramesFpsFallback() {
        fallbackTo30NextSession = false
    }
    /** Authorized next generation produced by [retireIdleForOfferRefresh]; cleared on admit, Stop, or shutDown. */
    @Volatile private var pendingRefreshGen: Int? = null
    /**
     * Generations belonging to the current logical start and any automatic offer-refresh descendants
     * (guarded by [owner]). Cleared on explicit new start or non-refresh stop so deliberate Stop and
     * Executive cancellation for an earlier generation in the chain retire both pending and admitted
     * refresh successors without ever touching a genuine newer independent start.
     */
    private val activeLineageGens = HashSet<Int>()
    /** Optional test seams for deterministic race synchronization (null in production). */
    @Volatile internal var onRefreshAdmittedForTest: ((Int) -> Boolean)? = null
    @Volatile internal var onBeforeRefreshStartForTest: ((Int) -> Unit)? = null
    @Volatile internal var onBeforeDeferredRefreshForTest: (() -> Unit)? = null
    @Volatile internal var onAfterDeferredRefreshForTest: (() -> Unit)? = null

    internal fun currentOfferConfig(): EffectiveOfferConfig {
        val o = options()
        return EffectiveOfferConfig(
            disableAudioOutput = o.disableAudioOutput,
            fps = o.fps,
            rightHandDrive = o.rightHandDrive,
            overrideDpi = o.overrideDpi,
            showOemIcon = o.showOemIcon,
            fpsMode = o.fpsMode,
            droppedFramesFallback = fallbackTo30NextSession,
            primaryInputTouch = o.primaryInputTouch,
        )
    }

    /**
     * Synchronizes Audio Sink and CarPlay display/FPS option changes against a retained wireless listener:
     * - Immediately retires live playback tracks and audio focus when Audio Sink flips OFF.
     * - Atomically verifies idle session occupancy before retiring an idle listener generation so an
     *   in-flight M4 admission is never torn down and a stopped listener is never resurrected.
     * - Defers listener bounce until session end when a CarPlay session is live, admitting, or tearing down.
     */
    fun onAudioOrDisplaySettingsChanged() {
        val desired = currentOfferConfig()
        if (desired.disableAudioOutput) {
            runCatching { audio.retirePlaybackForAudioSinkDisabled() }
        }
        if (shutDown) return
        val active = activeOfferConfig
        if (active == null || active == desired) return
        val authorizedGen = retireIdleForOfferRefresh(
            expectedGen = null,
            desired = desired,
            deferIfBusy = true,
        )
        if (authorizedGen != null) {
            AppLog.i("CarPlayWireless: refreshing idle wireless listener for updated audio/display settings (disableAudio=${desired.disableAudioOutput}, fps=${desired.fps})")
            startAdmittedForRefresh(authorizedGen)
        } else if (restartListenerAfterSessionEnd) {
            AppLog.i("CarPlayWireless: audio/display settings changed during active session; scheduling listener refresh after session ends")
        }
    }

    /**
     * Atomically checks under `SessionSlot.lock` that no session is active, admitting, or tearing down,
     * then under `StartOwner.lock` retires only [expectedGen] (or the current running generation when null)
     * while `!shutDown && !stoppedByUser` and [activeOfferConfig] still disagrees with [desired].
     *
     * Closes retired parts outside both locks and returns the exact authorized refresh generation,
     * or null when busy (deferring if [deferIfBusy]), already matching, stopped, or superseded.
     */
    private fun retireIdleForOfferRefresh(
        expectedGen: Int?,
        desired: EffectiveOfferConfig,
        deferIfBusy: Boolean,
    ): Int? {
        var nextGen: Int? = null
        val retired = session.withIdleOrBusy(
            alsoBusy = { isLive },
            onBusy = {
                if (deferIfBusy && !shutDown && !stoppedByUser) {
                    val active = activeOfferConfig
                    if (active != null && active != desired) {
                        restartListenerAfterSessionEnd = true
                    }
                }
            },
            onIdle = {
                parts.retireIf(
                    onlyIf = expectedGen,
                    predicate = {
                        running.get() && !shutDown && !stoppedByUser &&
                            activeOfferConfig.let { it != null && it != desired }
                    },
                ) {
                    running.set(false)
                    activeOfferConfig = null
                    restartListenerAfterSessionEnd = false
                    val authorized = generation.get()
                    pendingRefreshGen = authorized
                    activeLineageGens.add(authorized)
                    nextGen = authorized
                    stopLocalHotspot()
                    releaseWifiLock(clearRefs = shutDown)
                    releaseMulticastLock()
                    groupKick.kick()
                }
            },
        ) ?: return null
        // Close retired parts outside both SessionSlot.lock and StartOwner.lock.
        retired.close()
        return nextGen
    }

    /**
     * Admits ONLY the exact [authorizedGen] returned by [retireIdleForOfferRefresh] if no user Stop,
     * shutdown, or newer start has superseded it. Never clears [stoppedByUser] and never recurses.
     */
    private fun startAdmittedForRefresh(
        authorizedGen: Int,
        onStartGeneration: ((Int) -> Unit)? = null,
    ): Boolean {
        onBeforeRefreshStartForTest?.invoke(authorizedGen)
        val admitted = owner.locked {
            if (shutDown || stoppedByUser || generation.get() != authorizedGen || pendingRefreshGen != authorizedGen) {
                false
            } else if (!running.compareAndSet(false, true)) {
                false
            } else {
                pendingRefreshGen = null
                true
            }
        }
        if (!admitted) return false
        val testHook = onRefreshAdmittedForTest
        if (testHook != null) {
            onStartGeneration?.invoke(authorizedGen)
            return testHook(authorizedGen)
        }
        var done = false
        try {
            onStartGeneration?.invoke(authorizedGen)
            return startAdmitted(authorizedGen).also { done = true }
        } catch (e: Exception) {
            AppLog.e("CarPlayWireless: refreshed start failed before it was published (${e.javaClass.simpleName}: ${e.message})", e)
            return false
        } finally {
            if (!done) retireFailedStart(authorizedGen)
        }
    }

    private val appContext = context.applicationContext
    private val storage = AirPlayStorage(
        File(CarPlayIdentityFile.privateDir(appContext), "carplay/airplay"),
    )
    private val product = CarPlayNativeProduct("AutoLink", "OpenHeadunit1,1", "AutoLink", BuildConfig.VERSION_NAME, "1.0")
    private val base64: (String) -> ByteArray = { android.util.Base64.decode(it, android.util.Base64.DEFAULT) }

    private val running = AtomicBoolean(false)

    /** Advanced by [stopAll]. A [start] that a stop overtook during its waits builds nothing, so no listener is orphaned. */
    private val generation = java.util.concurrent.atomic.AtomicInteger()
    private val owner = StartOwner(generation)
    /** Wakes a start that waits for its Wi-Fi Direct group: the user asked for CarPlay, or a stop came. */
    private val groupKick = Kick()
    /** Every channel this made, closed once nobody uses it and its requests are answered, or after a bound. */
    private val channels = P2pChannels<WifiP2pManager.Channel>(
        close = { if (Build.VERSION.SDK_INT >= 27) it.close() },
        later = { ms, then ->
            val handler = android.os.Handler(Looper.getMainLooper())
            handler.postDelayed(then, ms)
            ({ handler.removeCallbacks(then) })
        },
        failed = { _, e -> AppLog.w("CarPlayWireless: a Wi-Fi Direct channel did not close (${e.javaClass.simpleName})") },
    )

    private val phaseFlow = MutableStateFlow<Phase>(Phase.Idle)
    val phase: StateFlow<Phase> = phaseFlow.asStateFlow()

    private val endsFlow = MutableStateFlow(0)
    val ends: StateFlow<Int> = endsFlow.asStateFlow()

    private val hostUiRequestsFlow = MutableStateFlow(0)
    /** Incremented when the user taps the OEM "Return to Car" icon inside CarPlay (`requestUI`). */
    val hostUiRequests: StateFlow<Int> = hostUiRequestsFlow.asStateFlow()

    private val videoSizeFlow = MutableStateFlow<Pair<Int, Int>?>(null)
    val videoSize: StateFlow<Pair<Int, Int>?> = videoSizeFlow.asStateFlow()

    @Volatile var isLive: Boolean = false
        private set

    val isListening: Boolean get() = running.get()

    /** KSW units: an iPhone is in CarPlay or on its way there, so the network must not be replaced under it. */
    val servesModuleIphone: Boolean
        get() = kswModule != null &&
            (isLive || (activeIap2Runner?.running == true && clock() - iphoneStartedAt < IPHONE_START_MS))

    @Volatile var hasRealBluetoothMac: Boolean = true
        private set

    /** What the current start published, and the iPhone's runner: changed only together with the start's generation. */
    private val parts = StartParts<AirPlayServer, CarPlayMdnsResponder, CarPlayBluetoothIap2, WirelessIap2Runner>(owner)
    private val server: AirPlayServer? get() = parts.server
    private val mdns: CarPlayMdnsResponder? get() = parts.mdns
    private val bluetooth: CarPlayBluetoothIap2? get() = parts.bluetooth
    private val activeIap2Runner: WirelessIap2Runner? get() = parts.runner
    private var multicastLock: WifiManager.MulticastLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var lowLatencyWifiLock: WifiManager.WifiLock? = null
    private val wifiLockGuard = Any()
    private var p2pManager: WifiP2pManager? = null
    private var p2pChannel: WifiP2pManager.Channel? = null
    /** Only a group made here is removed here: Android Auto may be using one that was already there. */
    @Volatile private var createdGroup = false
    @Volatile private var shutDown = false
    @Volatile private var hotspotFrequencyMhz = 0
    /** KSW units: the external Bluetooth module, in place of [bluetooth]. */
    @Volatile private var kswModule: KswModule? = null
    private val moduleLock = Any()
    @Volatile private var hotspotSsid: String? = null
    @Volatile private var hotspotPassphrase: String? = null
    @Volatile private var hotspotInterface: String? = null
    @Volatile private var iphoneStartedAt = 0L
    private var airPlayPort: Int = 7000
    /** The live session and the start it belongs to; its server is the one its events came from. */
    private class Live(
        val server: AirPlayServer?,
        val module: KswModule?,
        val bootstrap: WirelessIap2Runner?,
        val sessionKeyTag: String,
        val connection: Int,
        val controllerId: String?,
        val peerHost: String,
        val peerMac: String?,
    )
    private val session = SessionSlot<SessionKey, Live>()
    private val media = MediaClaim(gate, video, audio)
    @Volatile private var promptHeld: Boolean = false
    @Volatile private var holdUntilMs: Long = 0L
    @Volatile private var targetPhoneMac: String? = null
    @Volatile private var targetPhoneUntilMs: Long = 0L
    @Volatile private var activeConfig: LinkConfig = LinkConfig(CarPlayWirelessLink.DEFAULT, "", "")

    /** Set by a user exit, cleared by the next [start]: a WiFi join must not bring back what the user closed. */
    @Volatile var stoppedByUser: Boolean = false
        private set

    /** 0.26: until then an iPhone whose CarPlay the user stopped is not started again when the module offers it. */
    @Volatile private var iphoneOutUntil = Long.MIN_VALUE

    /**
     * KSW units: the WiFi button asked for the Android phone after the user stopped CarPlay ([KswButtonPolicy]). The
     * stopped iPhone, offered again by the module meanwhile, is not served for [ms]; 0 ends that. Any [start] ends it too.
     */
    fun keepStoppedIphoneOut(ms: Long) {
        iphoneOutUntil = if (ms > 0) clock() + ms else Long.MIN_VALUE
    }

    private fun isDeferred(): Boolean =
        com.andrerinas.openheadunit.connection.wifi.modes.nativeaa.DriverPlatformPolicy.shouldDeferCarPlay(
            promptHeld = promptHeld,
            nowMs = clock(),
            holdUntilMs = holdUntilMs,
        )

    /** Pauses background CarPlay probing while the driver selection dialog is on screen. */
    fun setPromptHold(held: Boolean) {
        promptHeld = held
        if (held) {
            AppLog.i("CarPlayWireless: background probe held (driver selection prompt visible)")
        }
    }

    /** Defers background CarPlay probing/AirPlay for [durationMs] (e.g. after AA pick or Cancel). */
    fun deferBackground(durationMs: Long) {
        val until = clock() + durationMs.coerceAtLeast(0L)
        if (until > holdUntilMs) holdUntilMs = until
        parts.stopRunner()
        AppLog.i("CarPlayWireless: background probe deferred for ${durationMs}ms")
    }

    /** Test seam for the system Bluetooth adapter; production reads [BluetoothAdapter.getDefaultAdapter]. */
    @Volatile internal var bluetoothAdapterProvider: () -> BluetoothAdapter? = { BluetoothAdapter.getDefaultAdapter() }

    /**
     * Explicitly connects to a chosen iPhone [mac] from the driver selector: clears any hold,
     * ensures the wireless listener is started, and immediately dials the phone over BT iAP2.
     */
    @SuppressLint("MissingPermission")
    fun connectToPhone(mac: String, onStartGeneration: ((Int) -> Unit)? = null): Boolean {
        promptHeld = false
        holdUntilMs = 0L
        targetPhoneMac = mac
        targetPhoneUntilMs = clock() + com.andrerinas.openheadunit.connection.wifi.modes.nativeaa.NativeDriverSelectionPolicy.CHOSEN_EXCLUSIVE_MS
        val existingGen = owner.locked { if (running.get()) generation.get() else null }
        val startGen: Int
        if (existingGen == null) {
            var admittedGen: Int? = null
            val started = start { gen ->
                admittedGen = gen
                onStartGeneration?.invoke(gen)
            }
            if (!started) return false
            startGen = admittedGen ?: return false
        } else {
            startGen = existingGen
            onStartGeneration?.invoke(startGen)
            if (!owner.isCurrent(startGen) || !running.get()) return false
            val linkType = owner.ifCurrentOrNull(startGen) {
                if (running.get()) activeConfig.link else null
            } ?: return false
            if (linkType == CarPlayWirelessLink.WIFI_DIRECT) ensureWifiDirectApReady(startGen)
            if (!owner.isCurrent(startGen) || !running.get()) return false
            if (!nudgeReconnectFor(startGen)) return false
            if (!releaseModuleFor(startGen)) return false
        }
        val (stillCurrent, bt) = parts.bluetoothOf(startGen) { running.get() }
        if (!stillCurrent) return false
        val adapter = bluetoothAdapterProvider() ?: return true
        val targetBt = bt ?: return true
        Thread({
            if (!owner.isCurrent(startGen) || !running.get() || parts.bluetooth !== targetBt) return@Thread
            val dev = runCatching {
                adapter.bondedDevices.orEmpty().firstOrNull { it.address.equals(mac, ignoreCase = true) }
            }.getOrNull()
            // R6 / R4-13: fence explicit dial thread by the single captured startGen and its own bt instance
            // so a stale thread never dials after stop/restart or touches a replacement generation.
            if (dev != null && owner.isCurrent(startGen) && running.get() && parts.bluetooth === targetBt && !isLive && !aaSessionLive() && !isDeferred()) {
                AppLog.i("CarPlayWireless: explicit BT iAP2 dial to ${dev.name ?: dev.address}")
                if (targetBt.connectTo(dev)) {
                    recordKnownPhone(appContext, dev.address)
                }
            }
        }, "carplay-bt-explicit").apply { isDaemon = true; start() }
        return true
    }

    fun start(onStartGeneration: ((Int) -> Unit)? = null): Boolean {
        iphoneOutUntil = Long.MIN_VALUE
        // In one step with the admission, so that the user's Stop is either before it or after it, never lost between.
        val (admitted, existingGen) = owner.admitOrCurrent(running) {
            stoppedByUser = false
            pendingRefreshGen = null
            activeLineageGens.clear()
            activeLineageGens.add(generation.get())
        }
        if (admitted == null) {
            val reusedGen = existingGen ?: return false
            // Never reuse an idle listener whose immutable AirPlay /info offer disagrees with current settings.
            val desiredOffer = currentOfferConfig()
            val activeOffer = activeOfferConfig
            if (activeOffer != null && activeOffer != desiredOffer) {
                val authorizedGen = retireIdleForOfferRefresh(
                    expectedGen = reusedGen,
                    desired = desiredOffer,
                    deferIfBusy = true,
                )
                if (authorizedGen != null) {
                    AppLog.i("CarPlayWireless: restarting idle listener to refresh stale /info offer (disableAudio=${desiredOffer.disableAudioOutput}, fps=${desiredOffer.fps})")
                    return startAdmittedForRefresh(authorizedGen, onStartGeneration)
                }
                if (!owner.isCurrent(reusedGen) || !running.get() || stoppedByUser || shutDown) {
                    return false
                }
            }
            onStartGeneration?.invoke(reusedGen)
            if (!owner.isCurrent(reusedGen) || !running.get()) return false
            // An iPhone on its way in over the module would lose its running exchange.
            if (!isLive && !aaSessionLive() && !servesModuleIphone) {
                if (!nudgeReconnectFor(reusedGen)) return false
                if (!releaseModuleFor(reusedGen)) return false
            }
            // A start that still waits for its group tries again now: the app may be on the screen at last.
            return owner.ifCurrentOrNull(reusedGen) {
                if (running.get()) {
                    groupKick.kick()
                    true
                } else false
            } == true
        }
        val startedAt = admitted
        // Until it is published, a failure anywhere (identity, link settings, Wi-Fi wait, codec checks, module) ends this
        // start as a stop would, in one step with the look that it is still current: its number is never used again, what
        // it asked for is let go of, and the next start is admitted. A newer start is never touched.
        var done = false
        try {
            onStartGeneration?.invoke(startedAt)
            return startAdmitted(startedAt).also { done = true }
        } catch (e: Exception) {
            AppLog.e("CarPlayWireless: start failed before it was published (${e.javaClass.simpleName}: ${e.message})", e)
            return false
        } finally {
            if (!done) retireFailedStart(startedAt)
        }
    }

    private fun startAdmitted(startedAt: Int): Boolean {
        // Read after the admission: a shutDown from here on is seen as a stop of this start.
        if (shutDown || !owner.isCurrent(startedAt)) {
            failed(startedAt)
            return false
        }
        // Before the slow steps, so that a phone connecting during them is not missed. Only for a start that is still
        // current, in one step with that look, so a stop never misses a module made after it.
        val module = owner.locked {
            if (!owner.isCurrent(startedAt)) null else synchronized(moduleLock) {
                // One whose thread ended (it failed) is not used again: a new one is opened.
                kswModule?.takeIf { !it.gone } ?: run {
                    // The module's iPhones are told with the module they came from: one of a module that was replaced is closed.
                    var made: KswModule? = null
                    KswCarPlay.openModule(appContext, { isLive }) { stream -> onIphoneOnModule({ made }, stream) }?.also { made = it; kswModule = it }
                }
            }
        }
        val started = startListening(startedAt, module != null)
        // Only a start that is still current makes the module ready: an old one that ends late does not undo the user's hold.
        if (module != null) owner.locked {
            synchronized(moduleLock) {
                if (started) { if (owner.isCurrent(startedAt)) module.ready() }
                else if (!module.startFailed(kswModule === module, running.get(), stoppedByUser, shutDown) && kswModule === module) kswModule = null
            }
        }
        // A group that came up for a start that was stopped meanwhile is removed by that stop, or by the late answer.
        return started
    }

    /** KSW units: an iPhone may have CarPlay. After a user exit it is another one, or another phone had a session since. */
    /** A start that did not get through: it ends as a stop would, so that its number is never used again. */
    private fun failed(startedAt: Int) {
        owner.retire(startedAt) {
            running.set(false)
            pendingRefreshGen = null
            activeLineageGens.clear()
            activeOfferConfig = null
            restartListenerAfterSessionEnd = false
        }
    }

    private fun onIphoneOnModule(from: () -> KswModule?, stream: ZjSharedStream.Lease) {
        if (synchronized(moduleLock) { from().let { it == null || kswModule !== it } }) {
            AppLog.i("CarPlayWireless: an iPhone of a module that was replaced is not served")
            runCatching { stream.close() }
            return
        }
        parts.moduleIphone?.let { return it(stream) }
        val back = stoppedByUser
        if (back && StoppedIphone.keptOut(clock(), iphoneOutUntil)) {
            AppLog.i("CarPlayWireless: the iPhone whose CarPlay was stopped is not started again: the user asked for the other phone")
            runCatching { stream.close() }
            return
        }
        Thread({
            if (back) AppLog.i("CarPlayWireless: an iPhone may have CarPlay again after it was closed, starting")
            val serve = if (back && start()) parts.moduleIphone else null
            // Not served: the module offers it again in a moment.
            if (serve != null) serve(stream) else runCatching { stream.close() }
        }, "carplay-ksw-return").apply { isDaemon = true; start() }
    }

    private fun startListening(startedAt: Int, overModule: Boolean): Boolean {
        // The source is chosen in a fixed order and said: the unit's own chip when it is wanted and answers, else the
        // imported identity. A user who imported one keeps it as the fallback for a chip that does not answer.
        val chip = if (overModule && KswCarPlay.wanted(appContext)) KswCarPlay.signer(appContext) { generation.get() == startedAt } else null
        val signer = chip ?: CarPlayIdentityFile.signer(appContext, base64)
        AppLog.i("CarPlayWireless: identity: ${when {
            chip != null -> "the unit's Apple chip"
            signer != null && overModule && KswCarPlay.wanted(appContext) -> "the imported identity, as the unit's chip did not answer"
            signer != null -> "the imported identity"
            else -> "none"
        }}")
        if (generation.get() != startedAt) {
            AppLog.i("CarPlayWireless: start overtaken by a stop; this one builds nothing")
            return false
        }
        if (signer == null) {
            AppLog.i("CarPlayWireless: not started (no MFi identity configured)")
            // Only for this start: a stop and a newer start may have come since the look above.
            failed(startedAt)
            return false
        }
        val config = link()
        if (!owner.ifCurrent(startedAt) { activeConfig = config }) return false
        val wanted = { owner.isCurrent(startedAt) }
        val wifi = if (groupOnly()) {
            waitForOwnGroup(startedAt)
        } else if (config.link == CarPlayWirelessLink.WIFI_DIRECT) {
            startLocalHotspotIfSupported(startedAt)
            waitForWifiNetwork(wanted).also { if (it == null) owner.locked { if (wanted()) stopLocalHotspot() } }
        } else {
            waitForNamedNetwork(config, wanted)
        }
        if (!wanted()) {
            AppLog.i("CarPlayWireless: start overtaken by a stop; this one builds nothing")
            return false
        }
        // Before the last look at a stop, as the first answer can take seconds.
        val offerOpus = Opus.works()
        // Only where Opus does not work: a microphone in a format that does not work would leave the call silent.
        val offerEld = !offerOpus && com.andrerinas.openheadunit.connection.carplaynative.ksw.AacEld.works()
        val eldOutput = com.andrerinas.openheadunit.connection.carplaynative.ksw.AacEld.decodes()
        if (!eldOutput) AppLog.w("CarPlayNative: this unit's AAC-ELD decoder does not open; the phone's sounds are offered in PCM")
        // Offered either way, as the phone needs an answer; the log then says why a call has no voice from us.
        com.andrerinas.openheadunit.connection.carplaynative.ksw.CallMicrophone.problem(appContext)?.let {
            AppLog.w("CarPlayMic: calls and Siri will get no microphone from this unit: $it")
        }
        if (generation.get() != startedAt) {
            AppLog.i("CarPlayWireless: start overtaken by a stop; this one builds nothing")
            return false
        }
        if (wifi == null) {
            AppLog.w("CarPlayWireless: not started (no active Wi-Fi/AP IPv4 address, link ${config.link})")
            failed(startedAt)
            return false
        }
        val (btMacBytes, hasRealBtMac) = resolveBluetoothMac()
        hasRealBluetoothMac = hasRealBtMac
        val macText = formatMac(btMacBytes)
        val identity = storage.identity()
        val publicKeyHex = hex(identity.publicKey)
        val (width, height) = displaySize()

        // What this start made, closed here when a stop came first; once published, the stop closes it.
        var madeServer: AirPlayServer? = null
        var madeMdns: CarPlayMdnsResponder? = null
        var madeBluetooth: CarPlayBluetoothIap2? = null
        fun closeMade() {
            runCatching { madeBluetooth?.close() }
            runCatching { madeMdns?.close() }
            runCatching { madeServer?.close() }
        }
        fun overtaken(): Boolean {
            AppLog.i("CarPlayWireless: start overtaken by a stop while it built; it closes what it made")
            closeMade()
            return false
        }
        return try {
            val wildcard = InetAddress.getByName("0.0.0.0")
            // The events know their own server before it accepts anything: a connection never finds another start's.
            val events = airPlayEvents(startedAt)
            val currentOptions = options()
            val offerIdentity = EffectiveOfferConfig(
                disableAudioOutput = currentOptions.disableAudioOutput,
                fps = currentOptions.fps,
                rightHandDrive = currentOptions.rightHandDrive,
                overrideDpi = currentOptions.overrideDpi,
                showOemIcon = currentOptions.showOemIcon,
                fpsMode = currentOptions.fpsMode,
                droppedFramesFallback = fallbackTo30NextSession,
                primaryInputTouch = currentOptions.primaryInputTouch,
            )
            val (openW, openH) = com.andrerinas.openheadunit.connection.carplaybox.CarPlayBoxMessages.openSize(width, height)
            val reqFps = currentOptions.fps.coerceIn(
                com.andrerinas.openheadunit.connection.carplaynative.CarPlayNativeOptions.MIN_FPS,
                com.andrerinas.openheadunit.connection.carplaynative.CarPlayNativeOptions.MAX_FPS,
            )
            val mime = com.andrerinas.openheadunit.decoder.video.VideoDecoder.CodecType.H264.mimeType
            val capReq = runCatching {
                com.andrerinas.openheadunit.decoder.video.DecoderCapabilityReport.query(mime, openW, openH, reqFps)
            }.getOrNull()
            val sustainsReq = capReq?.sustains
            val rateSupported = capReq?.rateSupported
            val cap30 = if (sustainsReq == false && reqFps > com.andrerinas.openheadunit.connection.carplaynative.CarPlayFpsPolicy.CAP_FPS) {
                runCatching {
                    com.andrerinas.openheadunit.decoder.video.DecoderCapabilityReport.query(
                        mime,
                        openW,
                        openH,
                        com.andrerinas.openheadunit.connection.carplaynative.CarPlayFpsPolicy.CAP_FPS,
                    )
                }.getOrNull()
            } else null
            val sustains30 = cap30?.sustains
            val fpsDecision = com.andrerinas.openheadunit.connection.carplaynative.CarPlayFpsPolicy.decideForMode(
                mode = currentOptions.fpsMode,
                requestedFps = reqFps,
                sustainsRequestedFps = sustainsReq,
                sustainsCapFps = sustains30,
                rateSupported = rateSupported,
                droppedFramesFallback = fallbackTo30NextSession,
            )
            val airPlayInfo = CarPlayNativeInfo.config(
                product, macText, width, height, densityDpi(), currentOptions, wireless = true,
                offerOpus = offerOpus, offerEld = offerEld, eldOutput = eldOutput, overKswModule = overModule,
                sustainsRequestedFps = sustainsReq, sustains30Fps = sustains30,
                rateSupported = rateSupported, droppedFramesFallback = fallbackTo30NextSession,
            )
            val negotiatedFps = airPlayInfo.main.fps?.toInt() ?: reqFps
            activeNegotiatedFps = negotiatedFps
            val perfPoints = com.andrerinas.openheadunit.connection.carplaynative.CarPlayFpsPolicy
                .formatPerformancePoints(capReq?.codecName, mime)
            AppLog.i(
                "CarPlayWireless: /info offer ${openW}x${openH}@${negotiatedFps}fps (mode=${currentOptions.fpsMode}, " +
                    "requested=$reqFps, reason=${fpsDecision.reason}, codec=${capReq?.codecName ?: "unknown"}, " +
                    "rateSupported=$rateSupported, sustainsReq=$sustainsReq, sustains30=$sustains30, " +
                    "perfPoints=[$perfPoints], fallback30=$fallbackTo30NextSession, disableAudio=${offerIdentity.disableAudioOutput})"
            )
            if (fpsDecision.reason == com.andrerinas.openheadunit.connection.carplaynative.CarPlayFpsPolicy.Reason.CAPPED_BEST_EFFORT_UNPROVEN_30) {
                AppLog.w(
                    "CarPlayWireless: decoder ${capReq?.codecName ?: "unknown"} reported sustains=false at both " +
                        "${reqFps}fps and ${negotiatedFps}fps for ${openW}x${openH}; offering ${negotiatedFps}fps as " +
                        "unverified conservative best-effort fallback"
                )
            }
            val pcmSupported = KswAudioProfile.eligible(airPlayInfo) &&
                runCatching { KswAudioProfile.platformSupportsPcm() }.getOrDefault(false)
            val transportSourceVersion = if (pcmSupported) {
                KswAudioProfile.SOURCE_VERSION
            } else {
                CarPlayNativeInfo.WIRELESS_SOURCE_VERSION
            }
            val airPlay = AirPlayServer(
                bindAddress = wildcard,
                info = airPlayInfo,
                identity = identity,
                pairings = storage.pairings(),
                signer = signer,
                video = video,
                audio = audio,
                listener = events,
                elapsed = clock,
                acceptsPeer = { peer -> !peer.isLoopbackAddress },
                microphone = CallMicrophone(appContext),
                supportsPcm = { pcmSupported },
                currentNightMode = currentNightMode,
                tunnelIdentity = if (overModule && hasRealBtMac) {
                    wirelessIdentity(product, identity.pairingId, btMacBytes, true, emptySet(), true)
                } else null,
            )
            madeServer = airPlay
            events.server = airPlay
            val port = airPlay.start()
            // The port and the multicast lock only for a start that is still current, in one step with publishing.
            if (!parts.publishServer(startedAt, airPlay) {
                    airPlayPort = port
                    activeOfferConfig = offerIdentity
                    restartListenerAfterSessionEnd = false
                    acquireMulticastLock()
                }
            ) return overtaken()
            // Published: from here on the stop closes it, and only the stop.
            madeServer = null
            AppLog.i("CarPlayWireless: AirPlay listening on port $airPlayPort (wifi=${wifi.ipv4.hostAddress}, ssid='${wifi.ssid}', wpa=${wifi.passphrase != null}, ch=${wifi.channel}, id=${if (overModule) "the module's" else macText}, realBtMac=$hasRealBtMac)")

            val advertisement = CarPlayMdnsResponder.Config(
                displayName = product.name,
                deviceIdMac = macText,
                model = product.modelIdentifier,
                pairingId = identity.pairingId,
                publicKeyHex = publicKeyHex,
                airPlayPort = airPlayPort,
                sourceVersion = transportSourceVersion,
                features = if (pcmSupported) KswAudioProfile.MDNS_FEATURES else "0x4c140380,0x61",
                protocolVersion = if (pcmSupported) KswAudioProfile.MDNS_PROTOCOL_VERSION else "1.0",
            )
            val responder = CarPlayMdnsResponder(
                config = advertisement,
                bindAddress = wifi.ipv4,
                onPhoneService = {
                    AppLog.i("CarPlayWireless: phone control service discovered via mDNS")
                },
            )
            madeMdns = responder
            responder.start()
            if (!parts.publishMdns(startedAt, responder)) return overtaken()
            madeMdns = null

            val adapter = BluetoothAdapter.getDefaultAdapter()
            if (overModule) {
                val serve: (BlockingDuplexByteStream) -> Unit = { stream ->
                    Thread({
                        // The network may have been made or replaced since the start, by Android Auto for example.
                        if (activeConfig.link == CarPlayWirelessLink.WIFI_DIRECT && !aaSessionLive() && !isDeferred()) {
                            useGroup(startedAt, IPHONE_GROUP_WAIT_MS) { running.get() && owner.isCurrent(startedAt) }
                        }
                        onBluetoothIap2Connected(startedAt, "the Bluetooth module", null, stream, signer, btMacBytes, hasRealBtMac, macText, identity.pairingId, publicKeyHex, transportSourceVersion)
                    }, "carplay-ksw-iphone").apply { isDaemon = true; start() }
                }
                if (!parts.publishModuleIphone(startedAt, serve)) return overtaken()
                AppLog.i("CarPlayWireless: waiting for an iPhone on the external Bluetooth module")
            } else if (adapter != null) {
                val bt = CarPlayBluetoothIap2(
                    adapter = adapter,
                    isBusy = { isLive || aaSessionLive() || isDeferred() },
                    onIap2Connected = { device, stream ->
                        onBluetoothIap2Connected(startedAt, device.address, device.address, stream, signer, btMacBytes, hasRealBtMac, macText, identity.pairingId, publicKeyHex, transportSourceVersion)
                    },
                )
                madeBluetooth = bt
                if (bt.start()) {
                    if (!parts.publishBluetooth(startedAt, bt)) return overtaken()
                    madeBluetooth = null
                    startBondedProbe(adapter, bt)
                }
            } else {
                AppLog.w("CarPlayWireless: no Bluetooth adapter available; mDNS/AirPlay only")
            }
            maybeSchedulePostPublishOfferRefresh(startedAt, offerIdentity)
            true
        } catch (e: Exception) {
            AppLog.e("CarPlayWireless: start failed (${e.javaClass.simpleName}: ${e.message})", e)
            // Only if this start is still the current one, in one step with that look: a newer start (including
            // an automatic refresh descendant) is never ended here. Unpublished resources are closed either way.
            retireFailedStart(startedAt)
            closeMade()
            false
        }
    }

    fun onSurfaceReady(width: Int, height: Int) {
        AppLog.i("CarPlayWireless: surface ready ${width}x$height")
        server?.requestKeyframe("new surface")
    }

    fun sendTouch(contacts: List<AirPlayTouchReport.Contact>): Boolean {
        val size = videoSizeFlow.value ?: return false
        return server?.sendTouch(contacts, size.first, size.second) == true
    }

    fun sendHidReport(uid: Long, report: ByteArray): Boolean =
        server?.sendHidReport(uid, report) == true

    /** CR7-11: forwards a live night-mode change to the active AirPlayServer connection without rebuilding it. */
    fun setNightMode(nightMode: Boolean) {
        server?.setNightMode(nightMode)
    }

    /**
     * N5: explicit Executive mode gate! When `false` (default OFF), ALL Executive-specific rekey/admission
     * restrictions are bypassed so legacy wireless CarPlay behavior is 100% preserved.
     */
    @Volatile
    var executiveModeEnabled: () -> Boolean = { false }

    /**
     * Optional early Executive admission hook evaluated BEFORE iAP2 Wi-Fi handoff and BEFORE
     * AirPlay opens media/sets `isLive = true` (E05/R6/N5).
     * Receives `(stage, sessionKeyTag, verifiedPeerMac, verifiedControllerId)` — never desired `targetPhoneMac`!
     */
    @Volatile
    var onBeforeAdmitPeer: ((stage: String, sessionKeyTag: String, peerMac: String?, controllerId: String?) -> Boolean)? = null

    /** Called immediately if `media.open` returns false OR throws after AirPlay admission so no reservation can leak (R6/N5). */
    @Volatile
    var onAirPlayOpenFailed: ((sessionKeyTag: String) -> Unit)? = null

    /** Called with the exact terminated sessionKeyTag + reason when a CarPlay session ends (N5/N6/N7). */
    @Volatile
    var onSessionEndedKey: ((sessionKeyTag: String, reason: String) -> Unit)? = null

    /** CR7-10: reports real CarPlay bring-up step labels ("Joining Wi-Fi", "Starting CarPlay") to Executive UI. */
    @Volatile
    var onAttemptStage: ((String) -> Unit)? = null

    @Volatile
    var onSessionStreamingKey: ((String) -> Unit)? = null

    /** Optional Executive user-exit hook invoked ONLY for genuine external USER_EXIT (never internal Executive timeout/stop, R7). */
    @Volatile
    var onBeforeUserExit: ((sessionKeyTag: String?) -> Unit)? = null

    /** Bonded iAP2 peer MAC observed for the current start generation only (never a desired target). */
    @Volatile
    private var iap2ObservedPeer: Pair<Int, String>? = null

    /** Snapshot of the currently active AirPlay session's `(sessionKeyTag, peerMac, controllerId)` for N11 adoption / N6 teardown. */
    @Volatile
    private var currentLiveSnapshot: Triple<String, String?, String?>? = null
    val currentSessionInfo: Triple<String, String?, String?>?
        get() = if (isLive) currentLiveSnapshot else null

    /** Ends the current active wireless CarPlay projection session without stopping the background listener. */
    fun stopSession(reason: String) = endSession(reason) { true }

    val currentStartGeneration: Int get() = generation.get()

    /** Ends the logical authenticated session, including a same-controller control connection rekey. */
    fun stopSessionIfKey(
        expectedKeyTag: String?,
        reason: String,
        keepGroupForUserStop: Boolean = false,
    ): Boolean {
        if (expectedKeyTag == null) return false
        return endSession(reason, expectedKeyTag = expectedKeyTag, keepGroupForUserStop = keepGroupForUserStop) { true }
    }

    /** Retires an owned pending listener start (and any automatic refresh descendant), never a newer independent start. */
    fun stopExecutiveStart(
        expectedStart: Int,
        keepGroupForUserStop: Boolean = false,
    ): Boolean = stopAll(
        keepModule = true,
        onlyIf = expectedStart,
        followRefreshLineage = true,
        keepGroupForUserStop = keepGroupForUserStop,
    )

    /**
     * Exact-generation internal startup failure cleanup used by [start], [startAdmittedForRefresh], and [startListening].
     * Never follows refresh lineage so an obsolete failed start cannot retire a refresh successor.
     */
    internal fun retireFailedStart(failedGen: Int): Boolean =
        stopAll(keepModule = false, onlyIf = failedGen, followRefreshLineage = false)

    /**
     * Coalesces a setting change that landed between snapshotting `options()` and publishing
     * [activeOfferConfig] during [startListening]. Reuses the same lineage- and idle-scoped refresh
     * path so active sessions defer and deliberate Stop / Executive cancellation fail closed.
     */
    internal fun maybeSchedulePostPublishOfferRefresh(
        startedAt: Int,
        publishedOffer: EffectiveOfferConfig,
    ): Thread? {
        if (shutDown || stoppedByUser || !owner.isCurrent(startedAt)) return null
        if (currentOfferConfig() == publishedOffer) return null
        return Thread({
            try {
                onBeforeDeferredRefreshForTest?.invoke()
                val desired = currentOfferConfig()
                val authorizedGen = retireIdleForOfferRefresh(
                    expectedGen = startedAt,
                    desired = desired,
                    deferIfBusy = true,
                )
                if (authorizedGen != null) {
                    AppLog.i("CarPlayWireless: refreshing wireless listener after settings changed during startup (disableAudio=${desired.disableAudioOutput}, fps=${desired.fps})")
                    startAdmittedForRefresh(authorizedGen)
                }
            } finally {
                onAfterDeferredRefreshForTest?.invoke()
            }
        }, "carplay-wireless-offer-refresh").apply { isDaemon = true; start() }
    }

    /** Ends only the named control connection or logical session. */
    private fun endSession(
        reason: String,
        expectedKeyTag: String? = null,
        keepGroupForUserStop: Boolean = false,
        which: (SessionKey) -> Boolean,
    ): Boolean {
        val isExternalUserExit = reason == CarPlayNativeManager.USER_EXIT
        val isInternalExecutiveStop = reason == EXECUTIVE_INTERNAL_STOP
        val startAtRequest = generation.get()
        var endedTag: String? = null
        var endedStart: Int? = null
        var userExitTag: String? = null
        var shouldRefreshAfterEnd = false
        val ended = session.end(
            which,
            taken = {
                if (isExternalUserExit) {
                    userExitTag = currentLiveSnapshot?.first
                }
                isLive = false
                currentLiveSnapshot = null
            },
            matchesLive = expectedKeyTag?.let { tag -> { live: Live -> live.sessionKeyTag == tag } },
            afterTeardownLocked = {
                if (activeNegotiatedFps > com.andrerinas.openheadunit.connection.carplaynative.CarPlayFpsPolicy.CAP_FPS &&
                    runCatching { video.droppedFrames() }.getOrDefault(0L) > sessionStartDroppedFrames
                ) {
                    if (!fallbackTo30NextSession) {
                        fallbackTo30NextSession = true
                        restartListenerAfterSessionEnd = true
                        AppLog.w("CarPlayWireless: dropped frames observed at ${activeNegotiatedFps}fps; falling back to 30fps on next session")
                    }
                }
                if (!isExternalUserExit && !isInternalExecutiveStop && restartListenerAfterSessionEnd) {
                    restartListenerAfterSessionEnd = false
                    shouldRefreshAfterEnd = true
                }
            },
        ) { of, live ->
            // Run onBeforeUserExit outside SessionSlot.lock so coordinatorLock/disk I/O never contend
            // on the slot lock, while preserving N6/D4 ordering before disconnect/stopAll/onSessionEndedKey.
            if (isExternalUserExit) {
                runCatching { onBeforeUserExit?.invoke(userExitTag) }
            }
            endedTag = live.sessionKeyTag
            endedStart = of.start
            if (isExternalUserExit || isInternalExecutiveStop) live.module?.hold()
            cancelJoinLimitTimer()
            if (!isExternalUserExit && !isInternalExecutiveStop && running.get() && !shutDown) {
                com.andrerinas.openheadunit.connection.wifi.P2pGroupClaims.acquire(
                    com.andrerinas.openheadunit.connection.wifi.P2pGroupClaims.Owner.CARPLAY,
                    com.andrerinas.openheadunit.connection.wifi.P2pGroupClaims.ClaimKind.WAITING,
                    com.andrerinas.openheadunit.connection.wifi.P2pGroupClaims.DEFAULT_WAITING_MS,
                )
            }
            AppLog.i("CarPlayWireless: session ended ($reason)")
            runCatching { live.server?.disconnect(of.connection, reason) }
            live.module?.forgetPhone()
            parts.stopRunnerIf(of.start, live.bootstrap)
            releaseWifiLock()
            media.close("CarPlay wireless ended")
            videoSizeFlow.value = null
            phaseFlow.value = Phase.Idle
            endsFlow.value = endsFlow.value + 1
            mdns?.resetDiscovery()
        }
        // A stale scoped stop must not hold the module, close a newer start or signal its terminal.
        if (isExternalUserExit || isInternalExecutiveStop) {
            if (ended) {
                stopAll(
                    keepModule = true,
                    onlyIf = endedStart,
                    byUser = isExternalUserExit,
                    keepGroupForUserStop = isExternalUserExit || keepGroupForUserStop,
                    followRefreshLineage = true,
                )
            } else if (expectedKeyTag == null && isExternalUserExit) {
                // Preserve explicit legacy user Stop during an uncommitted bring-up; hold module only if retirement succeeds.
                runCatching { onBeforeUserExit?.invoke(null) }
                stopAll(
                    keepModule = true,
                    onlyIf = startAtRequest,
                    byUser = true,
                    keepGroupForUserStop = true,
                    followRefreshLineage = true,
                    holdModule = true,
                )
            }
        }
        // Notify after the originating session and (when requested) its listener start have retired.
        endedTag?.let { tag -> runCatching { onSessionEndedKey?.invoke(tag, reason) } }
        val targetStart = endedStart
        if (ended && shouldRefreshAfterEnd && targetStart != null && running.get() && !shutDown && !stoppedByUser) {
            Thread({
                try {
                    onBeforeDeferredRefreshForTest?.invoke()
                    val desired = currentOfferConfig()
                    val authorizedGen = retireIdleForOfferRefresh(
                        expectedGen = targetStart,
                        desired = desired,
                        deferIfBusy = true,
                    )
                    if (authorizedGen != null) {
                        AppLog.i("CarPlayWireless: applying deferred audio/display offer refresh after session end")
                        startAdmittedForRefresh(authorizedGen)
                    }
                } finally {
                    onAfterDeferredRefreshForTest?.invoke()
                }
            }, "carplay-wireless-offer-refresh").apply { isDaemon = true; start() }
        }
        return ended
    }

    /** The service that owns this is ending: stops everything, and nothing starts again. */
    fun shutDown(onRetired: () -> Unit = {}) {
        shutDown = true
        restartListenerAfterSessionEnd = false
        if (!stopAll(keepModule = false, asyncOnMain = true, onRetired = onRetired)) onRetired()
    }

    /** Stops CarPlay for ignition off / feature off / hard override, bypassing keep timers (CR7-05/CR7-08). */
    internal fun stopAllWithOverride(
        override: com.andrerinas.openheadunit.connection.wifi.P2pGroupClaims.RemovalOverride,
        keepModule: Boolean = true,
    ): Boolean = stopAll(keepModule = keepModule, byUser = false, override = override)

    fun stopAll() {
        stopAll(keepModule = false)
    }

    /**
     * Ends the current start. Taking its parts, the running flag, the module, the group's removal and the multicast lock
     * is one step with the generation's advance, so a newer start finds all of it either before or after. With [onlyIf],
     * defaults to exact-generation matching; set [followRefreshLineage] only at explicit user/Executive cancellation sites
     * so obsolete startup failure cleanup can never retire an automatic refresh descendant.
     */
    private fun stopAll(
        keepModule: Boolean,
        onlyIf: Int? = null,
        byUser: Boolean = false,
        keepGroupForUserStop: Boolean = byUser,
        asyncOnMain: Boolean = false,
        followRefreshLineage: Boolean = false,
        holdModule: Boolean = false,
        override: com.andrerinas.openheadunit.connection.wifi.P2pGroupClaims.RemovalOverride =
            com.andrerinas.openheadunit.connection.wifi.P2pGroupClaims.RemovalOverride.NONE,
        onRetired: () -> Unit = {},
    ): Boolean {
        var module: KswModule? = null
        val retired = parts.retireIf(
            onlyIf = null,
            predicate = {
                onlyIf == null ||
                    generation.get() == onlyIf ||
                    (followRefreshLineage && onlyIf in activeLineageGens)
            },
        ) {
            running.set(false)
            pendingRefreshGen = null
            activeLineageGens.clear()
            activeOfferConfig = null
            restartListenerAfterSessionEnd = false
            if (byUser) stoppedByUser = true
            if (holdModule) synchronized(moduleLock) {
                kswModule?.hold()
            }
            if (!keepModule) synchronized(moduleLock) {
                module = kswModule
                kswModule = null
            }
            // Only asks the framework; the answers come later and change nothing of a newer start.
            cancelJoinLimitTimer()
            stopLocalHotspot(
                byUserStop = keepGroupForUserStop,
                override = if (shutDown) {
                    com.andrerinas.openheadunit.connection.wifi.P2pGroupClaims.RemovalOverride.SHUTDOWN
                } else {
                    override
                },
            )
            releaseWifiLock(clearRefs = shutDown)
            releaseMulticastLock()
            groupKick.kick()
        } ?: return false
        val finishTeardown = {
            module?.close()
            // Only a session of a start that was stopped: one that a newer start accepted meanwhile stays.
            endSession("wireless manager stopped") { it.start != generation.get() }
            retired.close()
            onRetired()
        }
        // Keep AapService.onDestroy() off blocking socket/worker joins on Android's main thread (RC5-11).
        if (asyncOnMain && runCatching { Looper.myLooper() == Looper.getMainLooper() }.getOrDefault(false)) {
            isLive = false
            Thread({ finishTeardown() }, "carplay-wireless-shutdown").apply { isDaemon = true; start() }
        } else {
            finishTeardown()
        }
        return true
    }

    /** Clears any stale BT iAP2 handoff and refreshes mDNS discovery so an idle iPhone reconnects. */
    fun nudgeReconnect() {
        val currentGen = owner.locked { if (running.get()) generation.get() else null } ?: return
        nudgeReconnectFor(currentGen)
    }

    /** Generation-scoped reconnect nudge: stops the runner and resets mDNS only while [expectedGen] is current. */
    internal fun nudgeReconnectFor(expectedGen: Int): Boolean {
        val (matched, targetMdns) = parts.nudgeOf(expectedGen) { running.get() }
        if (!matched) return false
        AppLog.i("CarPlayWireless: nudging idle reconnect")
        targetMdns?.resetDiscovery()
        return true
    }

    /** Generation-scoped KSW module release: releases the module only while [expectedGen] is current and idle. */
    internal fun releaseModuleFor(expectedGen: Int): Boolean {
        if (isLive || aaSessionLive() || servesModuleIphone) {
            return owner.isCurrent(expectedGen) && running.get()
        }
        var matched = false
        owner.ifCurrent(expectedGen) {
            if (running.get()) {
                matched = true
                if (!isLive && !servesModuleIphone) {
                    synchronized(moduleLock) {
                        kswModule?.release()
                    }
                }
            }
        }
        return matched
    }

    /** Test-only helper to admit and publish a generation on the real manager without platform radios. */
    internal fun installActiveGenerationForTest(
        mdns: CarPlayMdnsResponder? = null,
        bluetooth: CarPlayBluetoothIap2? = null,
        module: KswModule? = null,
        linkConfig: LinkConfig = LinkConfig(CarPlayWirelessLink.NAMED_NETWORK, "TestNet", "secret12"),
        runnerStream: BlockingDuplexByteStream? = null,
        runnerSigner: CarPlaySigner? = null,
        activeOffer: EffectiveOfferConfig? = null,
    ): Int {
        val gen = owner.admitStart(running) {
            stoppedByUser = false
            pendingRefreshGen = null
            activeLineageGens.clear()
            activeLineageGens.add(generation.get())
            activeOfferConfig = activeOffer
            restartListenerAfterSessionEnd = false
            activeConfig = linkConfig
            if (module != null) synchronized(moduleLock) { kswModule = module }
        } ?: error("CarPlayWirelessManager already has an active generation")
        if (mdns != null) check(parts.publishMdns(gen, mdns))
        if (bluetooth != null) check(parts.publishBluetooth(gen, bluetooth))
        if (runnerStream != null && runnerSigner != null) {
            val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)) as Inet4Address
            val runner = WirelessIap2Runner(
                stream = runnerStream,
                signer = runnerSigner,
                product = product,
                serialNumber = "test-serial",
                btMacBytes = byteArrayOf(0x02, 0x11, 0x22, 0x33, 0x44, 0x55),
                includeBluetoothComponent = true,
                deviceIdMac = "02:11:22:33:44:55",
                publicKeyHex = "00112233",
                airPlayPort = airPlayPort,
                wifi = WifiNetworkInfo(loopback, listOf("127.0.0.1"), linkConfig.ssid, linkConfig.password, 36),
                clock = clock,
                repeat = null,
            )
            check(parts.startRunner(gen, runner))
        }
        return gen
    }

    internal fun hasActiveRunnerForTest(): Boolean = parts.runner != null

    override fun close() = stopAll()

    @SuppressLint("MissingPermission")
    private fun onBluetoothIap2Connected(
        startedAt: Int,
        peer: String,
        bondedAddress: String?,
        stream: BlockingDuplexByteStream,
        signer: CarPlaySigner,
        btMacBytes: ByteArray,
        hasRealBtMac: Boolean,
        macText: String,
        pairingId: String,
        publicKeyHex: String,
        sourceVersion: String = CarPlayNativeInfo.WIRELESS_SOURCE_VERSION,
    ) {
        // An iPhone of a start that a stop overtook stops nothing; the runner before is replaced only in [startRunner].
        if (!parts.admits(startedAt)) {
            AppLog.i("CarPlayWireless: BT iAP2 from $peer dropped (CarPlay was stopped meanwhile)")
            runCatching { stream.close() }
            return
        }
        if (aaSessionLive() || isDeferred()) {
            AppLog.i("CarPlayWireless: BT iAP2 from $peer ignored (AA active or CarPlay deferred)")
            runCatching { stream.close() }
            return
        }
        // E05/R6/N5: early Executive admission gate before iAP2 Wi-Fi credential handoff (only when Executive ON).
        val iap2PeerMac = bondedAddress ?: KswModule.sessionPhone(carPlay = true)
        if (executiveModeEnabled() && onBeforeAdmitPeer?.invoke("iap2", "cp-iap2:$startedAt", iap2PeerMac, null) == false) {
            AppLog.i("CarPlayWireless: BT iAP2 from $peer rejected by Executive admission gate")
            runCatching { stream.close() }
            return
        }
        bondedAddress?.let {
            iap2ObservedPeer = startedAt to it
            recordKnownPhone(appContext, it)
        }
        val config = activeConfig
        val wifi = CarPlayWirelessLinkPolicy.networkFor(config.link, ::resolveWifiNetwork) { currentNamedNetwork(config) }
        if (wifi == null) {
            AppLog.w("CarPlayWireless: BT iAP2 from $peer dropped (no active Wi-Fi)")
            runCatching { stream.close() }
            return
        }
        val runner = WirelessIap2Runner(
            stream = stream,
            signer = signer,
            product = product,
            serialNumber = pairingId,
            btMacBytes = btMacBytes,
            includeBluetoothComponent = true,
            deviceIdMac = macText,
            publicKeyHex = publicKeyHex,
            airPlayPort = airPlayPort,
            wifi = wifi,
            clock = clock,
            repeat = if (kswModule != null) StartSessionRepeat() else null,
            sourceVersion = sourceVersion,
            onWifiDetailsSent = { onWifiDetailsSentForJoin(startedAt) },
        )
        // Not for a start that a stop overtook: its listener is gone, and a runner would have nobody to stop it. Started
        // in the same step, so a stop either finds it running or it never starts.
        if (!parts.startRunner(startedAt, runner) {
                iphoneStartedAt = clock()
            }) {
            AppLog.i("CarPlayWireless: BT iAP2 from $peer dropped (CarPlay was stopped meanwhile)")
            runCatching { stream.close() }
        }
    }

    /** Events of the server of the start [started]; once a stop overtook that start, they change nothing. */
    /** The AirPlay events of start [started], over [SessionListener]: each control connection is a session key of its own. */
    internal fun createAirPlayEventsForTest(started: Int): AirPlayServer.Listener = airPlayEvents(started)

    private fun airPlayEvents(started: Int): SessionListener<Live> {
        val declinedRunner = java.util.concurrent.atomic.AtomicReference<WirelessIap2Runner?>()
        return SessionListener(
            start = started,
            slot = session,
            admits = { parts.admits(started) },
            openWithContext = { peer, connection, controllerId, server ->
                // R6 / N5: NEVER use desired targetPhoneMac as verified peer identity! Use only verified module
                // lease or the bonded iAP2 peer observed in this exact start generation, PLUS the cryptographic
                // Ed25519 controllerId proven by Pair-Verify M4. Session key includes exact connection number!
                val airPlayPeerMac = KswModule.sessionPhone(carPlay = true)
                    ?: iap2ObservedPeer?.takeIf { it.first == started }?.second
                val sessionKeyTag = "cp:$started:$connection"
                if (aaSessionLive() || isDeferred()) {
                    declinedRunner.set(parts.runner)
                    null
                } else if (executiveModeEnabled() &&
                    onBeforeAdmitPeer?.invoke("airplay", sessionKeyTag, airPlayPeerMac, controllerId) == false
                ) {
                    AppLog.i("CarPlayWireless: AirPlay session from $peer rejected by Executive admission gate before media open")
                    declinedRunner.set(parts.runner)
                    null
                } else {
                    val mediaOpened = try {
                        media.open("wireless $peer", aaSessionLive()) { reason -> server?.requestKeyframe(reason) }
                    } catch (t: Throwable) {
                        // N5: release Executive reservation immediately when media.open throws!
                        runCatching { onAirPlayOpenFailed?.invoke(sessionKeyTag) }
                        throw t
                    }
                    if (!mediaOpened) {
                        // R6: release any Executive admission reservation immediately when media.open refuses!
                        runCatching { onAirPlayOpenFailed?.invoke(sessionKeyTag) }
                        null
                    } else {
                        isLive = true
                        sessionStartDroppedFrames = runCatching { video.droppedFrames() }.getOrDefault(0L)
                        currentLiveSnapshot = Triple(sessionKeyTag, airPlayPeerMac, controllerId)
                        cancelJoinLimitTimer()
                        com.andrerinas.openheadunit.connection.wifi.P2pGroupClaims.acquire(
                            com.andrerinas.openheadunit.connection.wifi.P2pGroupClaims.Owner.CARPLAY,
                            com.andrerinas.openheadunit.connection.wifi.P2pGroupClaims.ClaimKind.LIVE,
                        )
                        acquireWifiLock()
                        onAttemptStage?.invoke("Starting CarPlay")
                        phaseFlow.value = Phase.AirPlay
                        Live(server, kswModule, parts.runner, sessionKeyTag, connection, controllerId, peer, airPlayPeerMac)
                    }
                }
            },
            declined = {
                val target = declinedRunner.getAndSet(null)
                if (target != null && (aaSessionLive() || isDeferred())) parts.stopRunnerIf(started, target)
            },
            end = { reason, which -> endSession(reason, which = which) },
            pendingOpened = { conn -> onAirPlayPendingOpened(started, conn) },
            pendingEnded = { conn -> onAirPlayPendingEnded(started, conn) },
            raise = { onRaiseScreen() },
            size = { w, h -> videoSizeFlow.value = w to h },
            streaming = {
                AppLog.i("CarPlayWireless: streaming live!")
                phaseFlow.value = Phase.Streaming
                currentLiveSnapshot?.first?.let { tag -> onSessionStreamingKey?.invoke(tag) }
            },
            bootstrap = { live ->
                val module = live.module
                val runner = live.bootstrap
                val released = module != null && module === kswModule && runner != null &&
                    runner.running && !aaSessionLive() && parts.handoff(started, runner, module::preservePhone)
                AppLog.i("CarPlayWireless: KSW bootstrap released=$released")
            },
            canJoinWithContext = { peer, _, controllerId, live ->
                // N5 CRITICAL OFF REGRESSION FIX: when Executive is OFF (default), preserve exact legacy
                // same-start rekey behavior unconditionally!
                if (!executiveModeEnabled()) {
                    true
                } else {
                    // When Executive is ON, require cryptographic Ed25519 same-controller continuity
                    // (NOT merely peer IP host continuity or absent lease!).
                    val sameController = controllerId != null && live.controllerId != null && controllerId == live.controllerId
                    if (!sameController) {
                        AppLog.i("CarPlayWireless: AirPlay same-start rekey from $peer rejected (controller continuity unproven)")
                    }
                    sameController
                }
            },
            refresh = { old ->
                videoSizeFlow.value = null
                Live(
                    old.server,
                    kswModule ?: old.module,
                    parts.runner ?: old.bootstrap,
                    old.sessionKeyTag,
                    old.connection,
                    old.controllerId,
                    old.peerHost,
                    old.peerMac,
                )
            },
        requestUi = { hostUiRequestsFlow.value = hostUiRequestsFlow.value + 1 },
        log = { AppLog.i("CarPlayWireless: $it") },
        )
    }

    private data class WifiNetworkInfo(
        val ipv4: Inet4Address,
        val addresses: List<String>,
        val ssid: String,
        val passphrase: String?,
        val channel: Int,
    )

    /**
     * Re-creates the Wi-Fi Direct AP if the P2P group was torn down externally (for example when
     * the Settings screen stopped the wireless stack) while [CarPlayWirelessManager] stayed armed.
     */
    private fun ensureWifiDirectApReady(started: Int) {
        val current = resolveWifiNetwork()
        if (current != null && !current.passphrase.isNullOrEmpty()) return
        AppLog.i("CarPlayWireless: Wi-Fi Direct AP missing (current ssid='${current?.ssid ?: "none"}', wpa=${current?.passphrase != null}); recreating group before dialing")
        // The name and key are cleared by the call below, only for a start that is still current.
        startLocalHotspotIfSupported(started)
        waitForWifiNetwork { owner.isCurrent(started) }
    }

    @SuppressLint("MissingPermission")
    /** For the start [started], which its caller looked at before: answers after a stop of that start change nothing. */
    private fun startLocalHotspotIfSupported(started: Int, create: Boolean = true) {
        val mgr = appContext.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager ?: return
        // CR7-05 / CR8-06: only hold CARPLAY STARTING claim when actually creating/adopting a group
        // (never when create=false is merely peeking for Android Auto's group!).
        if (create) {
            com.andrerinas.openheadunit.connection.wifi.P2pGroupClaims.acquire(
                com.andrerinas.openheadunit.connection.wifi.P2pGroupClaims.Owner.CARPLAY,
                com.andrerinas.openheadunit.connection.wifi.P2pGroupClaims.ClaimKind.STARTING,
                com.andrerinas.openheadunit.connection.wifi.P2pGroupClaims.DEFAULT_STARTING_MS,
            )
        }
        // The channel is taken in one step with the look at the start: a stopped start neither makes nor reuses one.
        val ch = owner.locked {
            if (!owner.isCurrent(started)) return@locked null
            hotspotSsid = null
            hotspotPassphrase = null
            hotspotInterface = null
            (p2pChannel ?: mgr.initialize(appContext, Looper.getMainLooper(), null))?.also {
                p2pManager = mgr
                p2pChannel = it
            }
        } ?: return
        val current = { owner.isCurrent(started) && p2pChannel === ch }
        // Only adopt/accept a Group Owner AP with real SSID and passphrase; never a client-side or passwordless group.
        fun keep(g: android.net.wifi.p2p.WifiP2pGroup?, what: String): Boolean =
            g != null && g.isGroupOwner && !g.networkName.isNullOrBlank() && !g.passphrase.isNullOrBlank() && owner.locked {
                current().also {
                    if (it) {
                        hotspotSsid = g.networkName
                        hotspotPassphrase = g.passphrase
                        hotspotInterface = runCatching { g.`interface` }.getOrNull()?.takeIf { iface -> iface.isNotBlank() }
                        hotspotFrequencyMhz = WifiDirectCompat.getGroupFrequency(g)
                        AppLog.i("CarPlayWireless: Wi-Fi Direct AP $what (ssid='${hotspotSsid}', hasPass=${!hotspotPassphrase.isNullOrEmpty()})")
                    }
                }
            }
        val done = AtomicBoolean(false)
        fun signalDone() {
            if (done.compareAndSet(false, true)) groupKick.wakeWaiters()
        }
        fun readGroup() {
            mgr.requestGroupInfo(ch) { group ->
                keep(group, "ready")
                signalDone()
            }
        }
        val sharedIdentity = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching {
                com.andrerinas.openheadunit.connection.wifi.direct.WifiDirectManager.chooseSharedGroupIdentity(appContext)
            }.getOrNull()
        } else null
        val sharedBand = if (sharedIdentity != null) {
            runCatching {
                com.andrerinas.openheadunit.connection.wifi.direct.WifiDirectManager.resolveSharedGroupBand(appContext)
            }.getOrNull()
        } else null

        try {
            // Check if a P2P group already exists, otherwise create a fresh Group Owner AP.
            mgr.requestGroupInfo(ch) { existing ->
                if (!current()) {
                    signalDone()
                } else if (keep(existing, "reused")) {
                    // CR7-04: if the existing group matches our shared name & passphrase, take over duty to remove it;
                    // a foreign group is left untouched (createdGroup stays false).
                    val matchesOurs = sharedIdentity != null && existing != null &&
                        com.andrerinas.openheadunit.connection.wifi.direct.P2pIdentityRotationPolicy.readsExistingGroup(
                            sdkInt = Build.VERSION.SDK_INT,
                            isGroupOwner = existing.isGroupOwner,
                            liveName = existing.networkName,
                            requestedName = sharedIdentity.networkName,
                            livePassphrase = existing.passphrase,
                            requestedPassphrase = sharedIdentity.passphrase,
                        )
                    if (matchesOurs) {
                        owner.locked { if (current()) createdGroup = true }
                    }
                    signalDone()
                } else {
                    // CR7-04: 3-step create ladder on API 29+:
                    //   step 0: named + Android Auto's band/frequency
                    //   step 1: named without band/frequency
                    //   step 2: plain mgr.createGroup(ch, listener)
                    fun requestCreateStep(step: Int) {
                        val effectiveStep = when {
                            Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || sharedIdentity == null -> 2
                            step == 0 && (sharedBand == null || sharedBand.skipBandedRequest) -> 1
                            else -> step
                        }
                        val listener = object : WifiP2pManager.ActionListener {
                            override fun onSuccess() {
                                // The group is this start's only in one step with the look at it; else the late answer
                                // decides, and asks for its removal before this answer lets the channel close.
                                if (!owner.locked { current().also { if (it) createdGroup = true } }) {
                                    lateCreate(mgr, ch, made = true)
                                    channels.answered(ch)
                                    signalDone()
                                    return
                                }
                                channels.answered(ch)
                                Thread({
                                    try {
                                        repeat(12) {
                                            val seen = groupKick.seen()
                                            if (!hotspotSsid.isNullOrEmpty() || !current()) return@Thread
                                            try {
                                                groupKick.await(seen, 250L) { hotspotSsid.isNullOrEmpty() && current() }
                                            } catch (_: InterruptedException) {
                                                return@Thread
                                            }
                                            if (!hotspotSsid.isNullOrEmpty() || !current()) return@Thread
                                            mgr.requestGroupInfo(ch) { g -> if (keep(g, "created")) signalDone() }
                                        }
                                    } finally {
                                        signalDone()
                                    }
                                }, "carplay-p2p-wait").apply { isDaemon = true; start() }
                            }

                            override fun onFailure(reason: Int) {
                                channels.answered(ch)
                                if (!current()) return signalDone()
                                if (effectiveStep < 2) {
                                    val desc = if (effectiveStep == 0) "named+band" else "named no-band"
                                    AppLog.w("CarPlayWireless: Wi-Fi Direct createGroup ($desc) failed (reason=$reason); trying next fallback")
                                    requestCreateStep(effectiveStep + 1)
                                    return
                                }
                                AppLog.w("CarPlayWireless: Wi-Fi Direct createGroup failed (reason=$reason); checking existing group")
                                readGroup()
                            }
                        }
                        var thrownInNamedStep = false
                        val asked = owner.locked {
                            if (!create || !current() || channels.pending(ch) || !channels.asked(ch)) false
                            else try {
                                if (effectiveStep < 2 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && sharedIdentity != null) {
                                    val builder = android.net.wifi.p2p.WifiP2pConfig.Builder()
                                        .setNetworkName(sharedIdentity.networkName)
                                        .setPassphrase(sharedIdentity.passphrase)
                                    if (sharedIdentity.persistent) builder.enablePersistentMode(true)
                                    if (effectiveStep == 0 && sharedBand != null) {
                                        if (sharedBand.requestedFrequencyMhz > 0) {
                                            builder.setGroupOperatingFrequency(sharedBand.requestedFrequencyMhz)
                                        } else {
                                            builder.setGroupOperatingBand(
                                                if (sharedBand.band == com.andrerinas.openheadunit.connection.wifi.direct.NativeGroupBandPolicy.Band.GHZ_2_4) {
                                                    android.net.wifi.p2p.WifiP2pConfig.GROUP_OWNER_BAND_2GHZ
                                                } else {
                                                    android.net.wifi.p2p.WifiP2pConfig.GROUP_OWNER_BAND_5GHZ
                                                }
                                            )
                                        }
                                    }
                                    val cfg = builder.build()
                                    val modeDesc = if (effectiveStep == 0) "named+band" else "named no-band"
                                    AppLog.i("CarPlayWireless: requesting Wi-Fi Direct group '${sharedIdentity.networkName}' ($modeDesc)")
                                    mgr.createGroup(ch, cfg, listener)
                                } else {
                                    mgr.createGroup(ch, listener)
                                }
                                true
                            } catch (e: Exception) {
                                // Not asked after all: the count goes back, so the channel is not kept for an answer that never comes.
                                channels.answered(ch)
                                AppLog.w("CarPlayWireless: Wi-Fi Direct createGroup could not be asked (${e.javaClass.simpleName})")
                                if (effectiveStep < 2) thrownInNamedStep = true
                                false
                            }
                        }
                        if (thrownInNamedStep && current()) {
                            requestCreateStep(effectiveStep + 1)
                        } else if (!asked) {
                            signalDone()
                        }
                    }
                    requestCreateStep(0)
                }
            }
            val deadlineNs = System.nanoTime() + 5_000_000_000L
            while (!done.get() && current()) {
                val leftMs = (deadlineNs - System.nanoTime()) / 1_000_000L
                if (leftMs <= 0L) break
                val seen = groupKick.seen()
                if (done.get() || !current()) break
                try {
                    groupKick.await(seen, leftMs) { !done.get() && current() }
                } catch (_: InterruptedException) {
                    break
                }
            }
        } catch (e: Exception) {
            AppLog.w("CarPlayWireless: Wi-Fi Direct unavailable (${e.javaClass.simpleName}: ${e.message})")
        }
    }

    internal fun cancelJoinLimitTimer() {
        synchronized(joinLimitLock) {
            joinPendingConnection = null
            joinLimitCancel?.invoke()
            joinLimitCancel = null
        }
    }

    /** F3: unverified AirPlay connection opened for [startedAt]; remember `(start, connection)` as joined and cancel timer. */
    internal fun onAirPlayPendingOpened(startedAt: Int, connection: Int) {
        synchronized(joinLimitLock) {
            if (isLive || !running.get() || shutDown || !owner.isCurrent(startedAt)) return
            joinPendingConnection = startedAt to connection
            joinLimitCancel?.invoke()
            joinLimitCancel = null
        }
    }

    /** F3: still-pending AirPlay connection ended before pair-verify; clear joined and arm fresh 15 s once if rebuild unused. */
    internal fun onAirPlayPendingEnded(startedAt: Int, connection: Int) {
        synchronized(joinLimitLock) {
            if (joinPendingConnection != (startedAt to connection)) return
            joinPendingConnection = null
            if (isLive || !running.get() || shutDown || !owner.isCurrent(startedAt)) return
            if (joinRebuildUsedForGen == startedAt) return
            armJoinLimitTimerLocked(startedAt)
        }
    }

    private fun armJoinLimitTimerLocked(startedAt: Int) {
        if (joinLimitCancel != null) return
        val onTimeout: () -> Unit = {
            synchronized(joinLimitLock) { joinLimitCancel = null }
            handleJoinTimeout(startedAt)
        }
        val custom = joinTimerSchedulerForTest
        joinLimitCancel = if (custom != null) {
            custom(JOIN_LIMIT_MS, onTimeout)
        } else {
            val h = android.os.Handler(Looper.getMainLooper())
            val r = Runnable { onTimeout() }
            h.postDelayed(r, JOIN_LIMIT_MS)
            ({ h.removeCallbacks(r) })
        }
    }

    /** CR7-05 / O2 / CR8-09b / F3: arm a 15 s join timer when Wi-Fi details are sent; no-op while an iPhone connection is already joined. */
    internal fun onWifiDetailsSentForJoin(startedAt: Int) {
        synchronized(joinLimitLock) {
            if (isLive || !running.get() || shutDown || !owner.isCurrent(startedAt)) return
            if (joinPendingConnection?.first == startedAt) return
            onAttemptStage?.invoke("Joining Wi-Fi")
            com.andrerinas.openheadunit.connection.wifi.P2pGroupClaims.acquire(
                com.andrerinas.openheadunit.connection.wifi.P2pGroupClaims.Owner.CARPLAY,
                com.andrerinas.openheadunit.connection.wifi.P2pGroupClaims.ClaimKind.WAITING,
                JOIN_LIMIT_MS + 5_000L,
            )
            armJoinLimitTimerLocked(startedAt)
        }
    }

    private fun handleJoinTimeout(startedAt: Int) {
        if (isLive || !running.get() || shutDown || !owner.isCurrent(startedAt)) return
        val alreadyRebuilt = synchronized(joinLimitLock) {
            if (joinPendingConnection?.first == startedAt) return
            if (joinRebuildUsedForGen == startedAt) true
            else {
                if (aaSessionLive() ||
                    com.andrerinas.openheadunit.connection.wifi.P2pGroupClaims.hasActiveClaim(
                        com.andrerinas.openheadunit.connection.wifi.P2pGroupClaims.Owner.ANDROID_AUTO
                    )
                ) {
                    AppLog.i("CarPlayWireless: 15s join limit elapsed, but Android Auto is joining/live — skipping group rebuild")
                    return
                }
                joinRebuildUsedForGen = startedAt
                false
            }
        }
        if (alreadyRebuilt) return
        AppLog.w("CarPlayWireless: iPhone did not join Wi-Fi within ${JOIN_LIMIT_MS}ms; rebuilding P2P group once")
        onJoinTimeoutRebuildForTest?.let {
            it.invoke()
            return
        }
        Thread({
            val joinedAtStart = synchronized(joinLimitLock) { joinPendingConnection?.first == startedAt }
            if (joinedAtStart || isLive || !running.get() || shutDown || !owner.isCurrent(startedAt)) return@Thread
            // CR8-09c / F3: check joined right before removing the group, and await the removal result before recreating.
            val removedLatch = java.util.concurrent.CountDownLatch(1)
            var skippedBecauseJoined = false
            owner.locked {
                val joinedNow = synchronized(joinLimitLock) { joinPendingConnection?.first == startedAt }
                if (joinedNow || isLive) {
                    skippedBecauseJoined = true
                    removedLatch.countDown()
                } else if (owner.isCurrent(startedAt)) {
                    // Keep CARPLAY STARTING claim held across the rebuild so AA cannot race in between teardown and recreate.
                    P2pGroupClaims.acquire(
                        P2pGroupClaims.Owner.CARPLAY,
                        P2pGroupClaims.ClaimKind.STARTING,
                        P2pGroupClaims.DEFAULT_STARTING_MS,
                    )
                    stopLocalHotspot(byUserStop = false, releaseClaim = false, onRemovalDone = { removedLatch.countDown() })
                } else {
                    removedLatch.countDown()
                }
            }
            if (skippedBecauseJoined) return@Thread
            runCatching { removedLatch.await(2_000L, java.util.concurrent.TimeUnit.MILLISECONDS) }
            // The old group was asked to go: a new one must come, also when a connection was seen meanwhile.
            if (!isLive && running.get() && !shutDown && owner.isCurrent(startedAt)) {
                startLocalHotspotIfSupported(startedAt, create = true)
                val refreshed = resolveWifiNetwork()
                if (refreshed != null) {
                    (parts.runner as? WirelessIap2Runner)?.updateWifiAndResend(refreshed)
                }
            }
        }, "carplay-join-rebuild").apply { isDaemon = true; start() }
    }

    private val joinLimitLock = Any()
    private var joinLimitCancel: (() -> Unit)? = null
    private var joinPendingConnection: Pair<Int, Int>? = null
    private var joinRebuildUsedForGen: Int = -1
    internal var joinTimerSchedulerForTest: ((delayMs: Long, action: () -> Unit) -> () -> Unit)? = null
    internal var onJoinTimeoutRebuildForTest: (() -> Unit)? = null

    private fun stopLocalHotspot(
        byUserStop: Boolean = false,
        override: P2pGroupClaims.RemovalOverride = P2pGroupClaims.RemovalOverride.NONE,
        releaseClaim: Boolean = true,
        onRemovalDone: (() -> Unit)? = null,
    ) {
        val mgr = p2pManager
        val ch = p2pChannel
        val effectiveOverride = when {
            override != P2pGroupClaims.RemovalOverride.NONE -> override
            shutDown -> P2pGroupClaims.RemovalOverride.SHUTDOWN
            else -> P2pGroupClaims.RemovalOverride.NONE
        }
        val keepSeconds = if (byUserStop && effectiveOverride == P2pGroupClaims.RemovalOverride.NONE) {
            runCatching { com.andrerinas.openheadunit.App.provide(appContext).settings.carPlayKeepGroupSeconds }.getOrDefault(60)
        } else 0

        fun executeRemoval(
            targetMgr: WifiP2pManager,
            targetCh: WifiP2pManager.Channel,
            done: (() -> Unit)? = null,
        ) {
            if (channels.asked(targetCh)) {
                runCatching {
                    targetMgr.removeGroup(targetCh, object : WifiP2pManager.ActionListener {
                        override fun onSuccess() {
                            channels.answered(targetCh)
                            done?.invoke()
                        }
                        override fun onFailure(reason: Int) {
                            AppLog.w("CarPlayWireless: Wi-Fi Direct group not removed (reason=$reason)")
                            channels.answered(targetCh)
                            done?.invoke()
                        }
                    })
                }.onFailure {
                    channels.answered(targetCh)
                    done?.invoke()
                }
            } else {
                done?.invoke()
            }
            channels.retire(targetCh)
        }

        // CR7-05 / O1: after a CarPlay Stop with keepSeconds > 0, keep the group, createdGroup, and channel alive
        // until the keep window expires (non-extending on a second Stop) or another start reuses it.
        if (keepSeconds > 0 && mgr != null && ch != null && createdGroup) {
            if (P2pGroupClaims.activeClaimKind(P2pGroupClaims.Owner.CARPLAY) == P2pGroupClaims.ClaimKind.KEEP) {
                // Already in keep time on this group: never extend deadline and never discard our own channel.
                onRemovalDone?.invoke()
                return
            }
            P2pGroupClaims.acquire(
                P2pGroupClaims.Owner.CARPLAY,
                P2pGroupClaims.ClaimKind.KEEP,
                keepSeconds * 1_000L,
            )
            AppLog.i("CarPlayWireless: keeping Wi-Fi Direct group up for ${keepSeconds}s after Stop")
            P2pGroupClaims.recordOwedRemoval(
                requester = P2pGroupClaims.Owner.CARPLAY,
                action = {
                    owner.locked {
                        if (p2pChannel === ch && createdGroup) {
                            p2pManager = null
                            p2pChannel = null
                            createdGroup = false
                            hotspotSsid = null
                            hotspotPassphrase = null
                            hotspotInterface = null
                            // CR8-07: when keep ends, do NOT remove a group that Android Auto hosts or waits on;
                            // hand removal duty cleanly to Android Auto.
                            if (androidAutoHostsGroup()) {
                                AppLog.i("CarPlayWireless: keep ended while Android Auto hosts/waits on group; handing removal duty to Android Auto")
                                channels.retire(ch)
                            } else {
                                executeRemoval(mgr, ch)
                            }
                        }
                    }
                },
                onDiscarded = {
                    owner.locked {
                        if (p2pChannel === ch) {
                            p2pManager = null
                            p2pChannel = null
                            createdGroup = false
                            hotspotSsid = null
                            hotspotPassphrase = null
                            hotspotInterface = null
                            channels.retire(ch)
                        }
                    }
                },
            )
            onRemovalDone?.invoke()
            return
        }

        // Decided and asked for in one step with Android Auto's claim of the group (see [P2pGroupClaims]).
        var deferred = false
        var asyncRemovalStarted = false
        P2pGroupClaims.locked {
            if (mgr != null && ch != null && createdGroup) {
                val hardOverride = effectiveOverride == P2pGroupClaims.RemovalOverride.IGNITION_OFF ||
                    effectiveOverride == P2pGroupClaims.RemovalOverride.SHUTDOWN ||
                    effectiveOverride == P2pGroupClaims.RemovalOverride.FEATURE_OFF
                val aaHasClaim = P2pGroupClaims.hasActiveClaim(P2pGroupClaims.Owner.ANDROID_AUTO)
                if (!hardOverride && androidAutoHostsGroup() && !aaHasClaim) {
                    // Legacy AA handoff (no P2pGroupClaims claim registered): AA owns removal of this group.
                    p2pManager = null
                    p2pChannel = null
                    createdGroup = false
                    channels.retire(ch)
                } else {
                    val decision = P2pGroupClaims.requestRemoval(
                        requester = P2pGroupClaims.Owner.CARPLAY,
                        override = effectiveOverride,
                        deferredRemoval = {
                            owner.locked {
                                if (p2pChannel === ch && createdGroup) {
                                    p2pManager = null
                                    p2pChannel = null
                                    createdGroup = false
                                    hotspotSsid = null
                                    hotspotPassphrase = null
                                    hotspotInterface = null
                                    if (androidAutoHostsGroup()) {
                                        channels.retire(ch)
                                    } else {
                                        executeRemoval(mgr, ch)
                                    }
                                }
                            }
                        },
                        onDeferredDiscarded = {
                            owner.locked {
                                if (p2pChannel === ch) {
                                    p2pManager = null
                                    p2pChannel = null
                                    createdGroup = false
                                    channels.retire(ch)
                                }
                            }
                        },
                    )
                    if (decision == P2pGroupClaims.RemovalDecision.ALLOWED) {
                        p2pManager = null
                        p2pChannel = null
                        createdGroup = false
                        asyncRemovalStarted = true
                        executeRemoval(mgr, ch, done = onRemovalDone)
                    } else {
                        // CR7-05 rule 2: keep createdGroup and channel until the owed removal runs!
                        deferred = true
                        AppLog.i("CarPlayWireless: Wi-Fi Direct group removal deferred — Android Auto holds a claim")
                    }
                }
            } else {
                p2pManager = null
                p2pChannel = null
                createdGroup = false
                ch?.let(channels::retire)
            }
        }
        if (!asyncRemovalStarted) {
            onRemovalDone?.invoke()
        }
        if (!deferred) {
            hotspotSsid = null
            hotspotPassphrase = null
            hotspotInterface = null
        }
        if (releaseClaim) {
            P2pGroupClaims.release(P2pGroupClaims.Owner.CARPLAY)
        }
    }

    /**
     * A group creation answered after the stop of its start. A newer start that runs now takes the group over, and its
     * stop removes it; else it is removed here, unless Android Auto uses it. Its channel was let go of by that stop.
     */
    private fun lateCreate(mgr: WifiP2pManager, ch: WifiP2pManager.Channel, made: Boolean) {
        if (!made) return
        owner.locked {
            P2pGroupClaims.locked {
                val newer = running.get() && !shutDown
                if (newer) createdGroup = true
                if (newer || (!shutDown && androidAutoHostsGroup() && !P2pGroupClaims.hasActiveClaim(P2pGroupClaims.Owner.ANDROID_AUTO))) return@locked
                val override = if (shutDown) P2pGroupClaims.RemovalOverride.SHUTDOWN else P2pGroupClaims.RemovalOverride.NONE
                val doRemove = {
                    if (channels.asked(ch)) {
                        runCatching {
                            mgr.removeGroup(ch, object : WifiP2pManager.ActionListener {
                                override fun onSuccess() = channels.answered(ch)
                                override fun onFailure(reason: Int) = channels.answered(ch)
                            })
                        }.onFailure { channels.answered(ch) }
                    }
                }
                if (P2pGroupClaims.requestRemoval(
                        requester = P2pGroupClaims.Owner.CARPLAY,
                        override = override,
                        deferredRemoval = doRemove,
                    ) == P2pGroupClaims.RemovalDecision.ALLOWED
                ) {
                    AppLog.i("CarPlayWireless: a Wi-Fi Direct group came up after CarPlay was stopped; removing it")
                    doRemove()
                } else {
                    AppLog.i("CarPlayWireless: late Wi-Fi Direct group removal deferred — Android Auto holds a claim")
                }
            }
        }
    }

    /**
     * KSW units: only this unit's own Wi-Fi Direct group is offered to the iPhone. The home Wi-Fi it may also be on has
     * a password this app does not know, so telling the iPhone about that one cannot work.
     */
    private fun groupOnly(): Boolean = kswModule != null && activeConfig.link == CarPlayWirelessLink.WIFI_DIRECT

    /**
     * Tries until the group is up or this start is stopped. Android 10 refuses a group to an app that is not on the
     * screen and may not use the location all the time, which is the case after a restart of the unit.
     */
    private fun waitForOwnGroup(startedAt: Int): WifiNetworkInfo? {
        val wanted = { generation.get() == startedAt }
        var refused = false
        var waiting = false
        val began = clock()
        while (generation.get() == startedAt) {
            // Taken before the try, so that a wake during it is not missed by the wait after it.
            val seen = groupKick.seen()
            useGroup(startedAt, START_GROUP_WAIT_MS, wanted)
            waitForWifiNetwork(wanted)?.let { return it }
            if (!wanted()) return null
            if (!refused) {
                refused = true
                AppLog.w("CarPlayWireless: no Wi-Fi Direct group yet, trying on. Open the app, or allow it Location all the time")
            }
            val pause = groupRetryPause(clock() - began)
            if (pause == GROUP_IDLE_RETRY_MS && !waiting) {
                waiting = true
                AppLog.w("CarPlayWireless: still no Wi-Fi Direct group; now trying once a minute, and at once when the app is opened")
            }
            // A stop wakes it at once too.
            try { groupKick.await(seen, pause, wanted) } catch (_: InterruptedException) { return null }
        }
        return null
    }

    /** Takes the group that is there. While Android Auto is making one, waits up to [maxWaitMs] for it before making its own. */
    private fun useGroup(started: Int, maxWaitMs: Long, wanted: () -> Boolean) {
        val from = clock()
        while (groupOnly() && wanted() && leavesGroupToAndroidAuto(androidAutoHostsGroup(), clock() - from, maxWaitMs)) {
            startLocalHotspotIfSupported(started, create = false)
            if (!hotspotSsid.isNullOrEmpty()) return
            val seen = groupKick.seen()
            if (!wanted() || !hotspotSsid.isNullOrEmpty()) return
            try { groupKick.await(seen, 300L, wanted) } catch (_: InterruptedException) { return }
        }
        if (wanted()) startLocalHotspotIfSupported(started)
    }

    /** Up to about 4.5 s; at once null when [wanted] turns false, so a stopped start does not go on. */
    private fun waitForWifiNetwork(wanted: () -> Boolean): WifiNetworkInfo? {
        repeat(15) {
            if (!wanted()) return null
            resolveWifiNetwork()?.let { return it }
            val seen = groupKick.seen()
            if (!wanted()) return null
            try { groupKick.await(seen, 300L, wanted) } catch (_: InterruptedException) { return null }
        }
        return null
    }

    /** Waits for the named network as [waitForWifiNetwork] does; any refusal but a missing address ends it at once. */
    private fun waitForNamedNetwork(config: LinkConfig, wanted: () -> Boolean = { true }): WifiNetworkInfo? {
        var refusal = CarPlayWirelessLinkPolicy.Refusal.NO_ADDRESS
        repeat(15) {
            if (!wanted()) return null
            when (val pick = resolveNamedNetwork(config)) {
                is CarPlayWirelessLinkPolicy.Pick.Use -> return namedNetworkInfo(pick)
                is CarPlayWirelessLinkPolicy.Pick.Refuse -> {
                    refusal = pick.refusal
                    if (refusal != CarPlayWirelessLinkPolicy.Refusal.NO_ADDRESS) {
                        AppLog.w(refusal.line)
                        return null
                    }
                }
            }
            val seen = groupKick.seen()
            if (!wanted()) return null
            try { groupKick.await(seen, 300L, wanted) } catch (_: InterruptedException) { return null }
        }
        AppLog.w(refusal.line)
        return null
    }

    /** The named network as it is now, for an iAP2 connect after start; a refusal is logged and drops the connect. */
    private fun currentNamedNetwork(config: LinkConfig): WifiNetworkInfo? =
        when (val pick = resolveNamedNetwork(config)) {
            is CarPlayWirelessLinkPolicy.Pick.Use -> namedNetworkInfo(pick)
            is CarPlayWirelessLinkPolicy.Pick.Refuse -> { AppLog.w(pick.refusal.line); null }
        }

    @Suppress("DEPRECATION")
    private fun resolveNamedNetwork(config: LinkConfig): CarPlayWirelessLinkPolicy.Pick {
        val interfaces = runCatching { networkInterfaces() }.getOrNull().orEmpty()
            .filter { runCatching { it.isUp && !it.isLoopback }.getOrDefault(false) }
            .mapNotNull { iface ->
                iface.inetAddresses.toList().filterIsInstance<Inet4Address>().firstOrNull { !it.isLoopbackAddress }?.hostAddress
                    ?.let { CarPlayWirelessLinkPolicy.Interface(iface.name, it) }
            }
        val wifiManager = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val info = runCatching { wifiManager?.connectionInfo }.getOrNull()
        val stationSsid = CarPlayWirelessLinkPolicy.stationSsid(info?.ssid)
        val stationIpv4 = info?.let { CarPlayWirelessLinkPolicy.ipv4Text(it.ipAddress) }
        return CarPlayWirelessLinkPolicy.pick(config.ssid, config.password, stationSsid, stationIpv4, interfaces)
    }

    /** Only the IPv4 address goes out: the iPhone dials it on a shared network, where a scope-less link-local IPv6 is ambiguous. */
    @Suppress("DEPRECATION")
    private fun namedNetworkInfo(pick: CarPlayWirelessLinkPolicy.Pick.Use): WifiNetworkInfo {
        val ipv4 = InetAddress.getByName(pick.ipv4) as Inet4Address
        val channel = if (pick.station) {
            val info = runCatching { (appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager)?.connectionInfo }.getOrNull()
            channelOf(Build.VERSION.SDK_INT) { info?.frequency }
        } else 0
        AppLog.i("CarPlayWireless: named network '${pick.ssid}' on ${pick.interfaceName} (${pick.ipv4}, ch=$channel)")
        return WifiNetworkInfo(ipv4, listOf(pick.ipv4), pick.ssid, pick.passphrase, channel)
    }

    @Suppress("DEPRECATION")
    private fun resolveWifiNetwork(): WifiNetworkInfo? {
        val ifaces = runCatching { networkInterfaces() }.getOrNull() ?: return null
        val apSsid = hotspotSsid
        val apPass = hotspotPassphrase
        val apIface = hotspotInterface?.lowercase(Locale.ROOT)
        val candidates = ifaces.filter { iface ->
            runCatching { iface.isUp && !iface.isLoopback && !iface.isVirtual }.getOrDefault(false)
        }.sortedByDescending { iface ->
            val name = iface.name.lowercase(Locale.ROOT)
            when {
                !apSsid.isNullOrEmpty() && apIface != null && name == apIface -> 6
                !apSsid.isNullOrEmpty() && name.startsWith("p2p") -> 5
                name.startsWith("ap") || name.startsWith("swlan") -> 4
                name.startsWith("wlan") -> 3
                name.startsWith("p2p") -> 2
                else -> 1
            }
        }
        for (iface in candidates) {
            val addrs = iface.inetAddresses.toList()
            val v4 = addrs.filterIsInstance<Inet4Address>().firstOrNull { !it.isLoopbackAddress } ?: continue
            val v6 = addrs.filterIsInstance<Inet6Address>()
                .filter { !it.isLoopbackAddress && !it.isMulticastAddress }
                .mapNotNull { it.hostAddress?.substringBefore('%') }
            val allAddrs = buildList {
                v4.hostAddress?.let(::add)
                addAll(v6)
            }
            val ifaceName = iface.name.lowercase(Locale.ROOT)
            val onGroup = !apSsid.isNullOrEmpty() && if (apIface != null) ifaceName == apIface else ifaceName.startsWith("p2p")
            if (!mayOffer(groupOnly(), onGroup, apPass)) continue
            if (apSsid != null && onGroup) {
                val ipv4Only = listOfNotNull(v4.hostAddress)
                return WifiNetworkInfo(v4, ipv4Only, apSsid, passphrase = apPass, channel = p2pChannelOf(hotspotFrequencyMhz))
            }
            val wifiManager = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            val info = runCatching { wifiManager?.connectionInfo }.getOrNull()
            val rawSsid = info?.ssid?.trim('"').orEmpty()
            val ssid = if (rawSsid.isNotEmpty() && rawSsid != "<unknown ssid>") rawSsid else "OpenHeadunit"
            if (rawSsid.isEmpty() || rawSsid == "<unknown ssid>") {
                AppLog.w("CarPlayWireless: Wi-Fi SSID unavailable (got '$rawSsid'); grant Location permission for exact SSID")
            }
            val channel = channelOf(Build.VERSION.SDK_INT) { info?.frequency }
            return WifiNetworkInfo(v4, allAddrs, ssid, passphrase = null, channel = channel)
        }
        return null
    }

    @SuppressLint("MissingPermission", "HardwareIds")
    private fun resolveBluetoothMac(): Pair<ByteArray, Boolean> {
        if (kswModule != null) parseMac(KswCarPlay.moduleAddress())?.let { return it to true }
        // 0.26: on a KSW unit the stored address and the helper's can be the last iPhone's (`persist.zj.BTmac`): never that one.
        val phone = if (kswModule != null) parseMac(KswCarPlay.lastPhoneAddress()) else null
        fun notPhone(mac: ByteArray) = phone == null || !mac.contentEquals(phone)
        val configured = runCatching { com.andrerinas.openheadunit.App.provide(appContext).settings.bluetoothAddress }.getOrNull()
        parseMac(configured)?.takeIf { !it.contentEquals(FAKE_BT_MAC) && notPhone(it) }?.let { return it to true }

        val helperMac = runCatching {
            com.andrerinas.openheadunit.utils.BluetoothHelper.getBluetoothMacAddress(appContext)
        }.getOrNull()
        parseMac(helperMac)?.takeIf { !it.contentEquals(FAKE_BT_MAC) && notPhone(it) }?.let { return it to true }

        val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val saved = prefs.getString(KEY_BT_MAC, null)
        parseMac(saved)?.let { return it to false }

        val generated = ByteArray(6)
        SecureRandom().nextBytes(generated)
        generated[0] = ((generated[0].toInt() and 0xFC) or 0x02).toByte()
        prefs.edit().putString(KEY_BT_MAC, formatMac(generated)).apply()
        return generated to false
    }

    @SuppressLint("MissingPermission")
    private fun startBondedProbe(adapter: BluetoothAdapter, bt: CarPlayBluetoothIap2) {
        Thread({
            while (running.get()) {
                if (!isLive && !aaSessionLive() && !isDeferred() && !bt.isIap2Connected && runCatching { adapter.isEnabled }.getOrDefault(false)) {
                    val exclusiveTarget = targetPhoneMac?.takeIf { clock() < targetPhoneUntilMs }
                    val lastPhone = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getString(KEY_LAST_PHONE_BT, null)
                    val bonded = runCatching { adapter.bondedDevices.orEmpty() }.getOrDefault(emptySet())
                        .let { all ->
                            if (exclusiveTarget != null) all.filter { it.address.equals(exclusiveTarget, ignoreCase = true) }
                            else all
                        }
                        .sortedByDescending { dev ->
                            val name = runCatching { dev.name }.getOrNull().orEmpty().lowercase(Locale.ROOT)
                            when {
                                dev.address.equals(lastPhone, ignoreCase = true) -> 3
                                "iphone" in name -> 2
                                else -> 1
                            }
                        }
                    for (dev in bonded) {
                        if (!running.get() || isLive || aaSessionLive() || isDeferred() || bt.isIap2Connected) break
                        if (bt.connectTo(dev)) {
                            recordKnownPhone(appContext, dev.address)
                            break
                        }
                    }
                }
                try {
                    Thread.sleep(6_000L)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }, "carplay-bt-probe").apply { isDaemon = true; start() }
    }

    private fun acquireMulticastLock() = synchronized(wifiLockGuard) {
        if (!running.get() || shutDown) return@synchronized
        releaseMulticastLockLocked()
        runCatching {
            val wifiManager = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return@runCatching
            val lock = wifiManager.createMulticastLock("openhu-carplay-mdns")
            lock.setReferenceCounted(false)
            lock.acquire()
            multicastLock = lock
            AppLog.i("CarPlayWireless: multicast lock held=${lock.isHeld}")
        }.onFailure { AppLog.w("CarPlayWireless: multicast lock unavailable") }
    }

    private fun releaseMulticastLock() = synchronized(wifiLockGuard) {
        releaseMulticastLockLocked()
    }

    private fun releaseMulticastLockLocked() {
        runCatching { multicastLock?.takeIf { it.isHeld }?.release() }
        multicastLock = null
    }

    @Suppress("DEPRECATION")
    private fun acquireWifiLock() = synchronized(wifiLockGuard) {
        if (!running.get() || shutDown) return@synchronized
        runCatching {
            val wifiManager = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return@runCatching
            if (wifiLock == null) {
                wifiLock = wifiManager.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "OpenHeadunit:CarPlayHighPerf").apply {
                    setReferenceCounted(false)
                }
            }
            if (wifiLock?.isHeld == false) {
                wifiLock?.acquire()
                AppLog.i("CarPlayWireless: WifiLock acquired (HIGH_PERF)")
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                if (lowLatencyWifiLock == null) {
                    lowLatencyWifiLock = wifiManager.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "OpenHeadunit:CarPlayLowLatency").apply {
                        setReferenceCounted(false)
                    }
                }
                if (lowLatencyWifiLock?.isHeld == false) {
                    lowLatencyWifiLock?.acquire()
                    AppLog.i("CarPlayWireless: WifiLock acquired (LOW_LATENCY)")
                }
            }
        }.onFailure { AppLog.w("CarPlayWireless: WifiLock unavailable (${it.javaClass.simpleName})") }
    }

    private fun releaseWifiLock(clearRefs: Boolean = false) = synchronized(wifiLockGuard) {
        runCatching {
            if (lowLatencyWifiLock?.isHeld == true) {
                lowLatencyWifiLock?.release()
                AppLog.i("CarPlayWireless: Low-latency WifiLock released")
            }
        }
        runCatching {
            if (wifiLock?.isHeld == true) {
                wifiLock?.release()
                AppLog.i("CarPlayWireless: WifiLock released")
            }
        }
        if (clearRefs) {
            lowLatencyWifiLock = null
            wifiLock = null
        }
    }

    /**
     * Keep the Bluetooth identity unchanged. The Wi-Fi control link also advertises the media remote.
     */
    private fun wirelessIdentity(
        product: CarPlayNativeProduct, serialNumber: String, btMacBytes: ByteArray,
        includeBluetoothComponent: Boolean, omitted: Set<Int>, remote: Boolean,
    ): Iap2Frame = Iap2Csm.build(Iap2Messages.IDENTIFICATION_INFORMATION) {
        string(0, product.name)
        string(1, product.modelIdentifier)
        string(2, product.manufacturer)
        string(3, serialNumber)
        string(4, product.firmwareVersion)
        string(5, product.hardwareVersion)
        u16List(6, WIRELESS_SENT.filter { it !in omitted })
        u16List(7, WIRELESS_RECEIVED.filter { it !in omitted })
        u8(8, 0)
        u16(9, 0)
        string(12, "en")
        string(13, "en")
        if (includeBluetoothComponent) {
            group(17) {
                u16(0, 0xF0F1)
                string(1, "Bluetooth")
                void(2)
                bytes(3, btMacBytes)
            }
        }
        if (remote) group(18) {
            u16(0, Iap2Messages.MEDIA_REMOTE_COMPONENT)
            string(1, "Media Playback Remote")
            u8(2, 1)
        }
        group(20) {
            u16(0, 0xF0F2)
            string(1, "VehicleInfo")
            u8(2, 0)
            bytes(3, btMacBytes)
            string(6, product.name)
        }
        group(24) {
            u16(0, 0xF0F0)
            string(1, "CarPlay")
            void(2)
            void(4)
        }
    }

    private inner class WirelessIap2Runner(
        private val stream: BlockingDuplexByteStream,
        private val signer: CarPlaySigner,
        private val product: CarPlayNativeProduct,
        private val serialNumber: String,
        private val btMacBytes: ByteArray,
        private val includeBluetoothComponent: Boolean,
        private val deviceIdMac: String,
        private val publicKeyHex: String,
        private val airPlayPort: Int,
        @Volatile private var wifi: WifiNetworkInfo,
        private val clock: () -> Long,
        private val repeat: StartSessionRepeat?,
        private val sourceVersion: String = CarPlayNativeInfo.WIRELESS_SOURCE_VERSION,
        private val onWifiDetailsSent: (() -> Unit)? = null,
    ) : StartParts.Runner {
        val running: Boolean get() = thread?.isAlive == true
        private val link = Iap2Link()
        private val framer = Iap2Csm.Framer()
        private val stopped = AtomicBoolean(false)
        private var thread: Thread? = null
        private var omitted: Set<Int> = emptySet()
        private var retriedIdentify = false
        private var wifiInfoSent = 0
        private var startSent = false

        @Volatile private var pendingResendWifi: WifiNetworkInfo? = null

        /** CR7-05 / O2: delivers fresh Wi-Fi credentials after a 15 s join-limit group rebuild. */
        fun updateWifiAndResend(newWifi: WifiNetworkInfo) {
            wifi = newWifi
            pendingResendWifi = newWifi
        }

        override fun start() {
            thread = Thread({ run() }, "carplay-bt-iap2-ctrl").apply { isDaemon = true; start() }
        }

        override fun stop() {
            if (!stopped.compareAndSet(false, true)) return
            runCatching { stream.close() }
            thread?.interrupt()
        }

        private fun run() {
            try {
                // On Bluetooth RFCOMM, send the detect marker and negotiate as accessory.
                link.start(initiateNegotiate = true, clock())
                flush()
                while (!stopped.get()) {
                    val chunk = stream.recv(4096, 250L)
                    if (stopped.get()) break
                    val now = clock()
                    when {
                        chunk == null -> Unit
                        chunk.isEmpty() -> { link.feedEof(); break }
                        else -> link.feed(chunk, now)
                    }
                    link.advanceTime(now)
                    drain()
                    pendingResendWifi?.let {
                        pendingResendWifi = null
                        sendWifiInformation()
                        sendStartWirelessSession(force = true, again = true)
                    }
                    if (repeat?.due(now, connected = isLive || aaSessionLive()) == true) sendStartWirelessSession(force = true, again = true)
                    flush()
                }
            } catch (e: IOException) {
                if (!stopped.get()) AppLog.w("CarPlayWireless: BT iAP2 ended (${e.message})")
            } catch (e: RuntimeException) {
                if (!stopped.get()) AppLog.w("CarPlayWireless: BT iAP2 failed (${e.javaClass.simpleName}: ${e.message})")
            } finally {
                runCatching { stream.close() }
            }
        }

        private fun drain() {
            while (true) {
                val event = link.pollEvent() ?: return
                when (event) {
                    is Iap2Link.Event.Control -> {
                        val frames = try { framer.offer(event.bytes) } catch (e: Iap2FormatException) {
                            AppLog.w("CarPlayWireless: iAP2 framing error (${e.message})")
                            stop()
                            return
                        }
                        for (frame in frames) onFrame(frame)
                    }
                    is Iap2Link.Event.FileTransfer -> Unit
                    is Iap2Link.Event.Dead -> {
                        AppLog.i("CarPlayWireless: BT iAP2 link closed (${event.error?.text ?: "eof"})")
                        stop()
                        return
                    }
                }
            }
        }

        private fun onFrame(frame: Iap2Frame) {
            when (frame.messageId) {
                Iap2Messages.REQUEST_CERTIFICATE -> {
                    val cert = try { signer.certificate() } catch (e: SignerException) {
                        AppLog.w("CarPlayWireless: MFi cert failed (${e.message})")
                        stop()
                        return
                    }
                    sendFrame(Iap2Messages.certificate(cert))
                }
                Iap2Messages.REQUEST_CHALLENGE -> {
                    val challenge = Iap2Messages.challenge(frame) ?: return
                    val sig = try { signer.sign(challenge) } catch (e: SignerException) {
                        AppLog.w("CarPlayWireless: MFi sign failed (${e.message})")
                        stop()
                        return
                    }
                    sendFrame(Iap2Messages.response(sig))
                }
                Iap2Messages.AUTHENTICATION_SUCCEEDED -> AppLog.i("CarPlayWireless: BT iAP2 authentication succeeded")
                Iap2Messages.AUTHENTICATION_FAILED -> {
                    AppLog.w("CarPlayWireless: BT iAP2 authentication failed")
                    stop()
                }
                Iap2Messages.START_IDENTIFICATION -> sendFrame(buildWirelessIdentification())
                Iap2Messages.IDENTIFICATION_ACCEPTED -> AppLog.i("CarPlayWireless: BT iAP2 identification accepted")
                Iap2Messages.IDENTIFICATION_REJECTED -> {
                    val rej = runCatching { Iap2Messages.rejection(frame) }.getOrNull()
                    if (!retriedIdentify && rej != null && rej.messageIds.isNotEmpty() && rej.otherParams.isEmpty()) {
                        retriedIdentify = true
                        omitted = rej.messageIds
                        AppLog.i("CarPlayWireless: retrying BT identification without ${omitted.joinToString(",") { Iap2Messages.hexId(it) }}")
                        sendFrame(buildWirelessIdentification())
                    } else {
                        AppLog.w("CarPlayWireless: BT iAP2 identification rejected")
                    }
                }
                Iap2Messages.REQUEST_WIFI_INFORMATION -> sendWifiInformation()
                Iap2Messages.PHONE_TRANSPORT_INFO -> {
                    // 0.26: the phone's own address is not logged; it was, in full, through 0.25.
                    AppLog.i("CarPlayWireless: phone BT transport info (${if (Iap2Messages.phoneBluetoothAddress(frame) != null) "with" else "without"} an address)")
                    if (wifiInfoSent < 2) {
                        wifiInfoSent++
                        sendWifiInformation()
                    }
                }
                Iap2Messages.CARPLAY_AVAILABILITY -> {
                    val wireless = runCatching { Iap2Messages.wirelessAvailable(frame) }.getOrNull()
                    AppLog.i("CarPlayWireless: CarPlay availability (wireless=$wireless)")
                    sendStartWirelessSession(force = true)
                }
                Iap2Messages.WIRELESS_CARPLAY_UPDATE -> {
                    val avail = runCatching { Iap2Messages.wirelessUpdateAvailable(frame) }.getOrNull()
                    AppLog.i("CarPlayWireless: WirelessCarPlayUpdate available=$avail")
                    if (avail == true) sendStartWirelessSession(force = false)
                }
            }
        }

        private fun buildWirelessIdentification() =
            wirelessIdentity(product, serialNumber, btMacBytes, includeBluetoothComponent, omitted, false)

        private fun sendWifiInformation() {
            AppLog.i("CarPlayWireless: sending WiFiInformation (ssid='${wifi.ssid}', ch=${wifi.channel})")
            sendFrame(Iap2Messages.wifiInformation(wifi.ssid, wifi.passphrase, wifi.channel))
            onWifiDetailsSent?.invoke()
        }

        private var lastStartSentMs = 0L

        private fun sendStartWirelessSession(force: Boolean = false, again: Boolean = false) {
            val now = clock()
            if (!force && startSent && now - lastStartSentMs < 2_000L) return
            startSent = true
            lastStartSentMs = now
            if (!again) repeat?.told(now)
            val msg = Iap2Messages.StartWirelessSession(
                addresses = wifi.addresses,
                port = airPlayPort,
                ssid = wifi.ssid,
                passphrase = wifi.passphrase,
                deviceIdentifier = deviceIdMac,
                publicKey = publicKeyHex,
                sourceVersion = sourceVersion,
                channel = wifi.channel,
            )
            AppLog.i("CarPlayWireless: sending wireless StartSession (${wifi.addresses.joinToString(",")}:$airPlayPort, ssid='${wifi.ssid}')")
            sendFrame(msg.frame())
            onWifiDetailsSent?.invoke()
        }

        private fun sendFrame(frame: Iap2Frame) {
            link.send(Iap2Link.CONTROL_SESSION_ID, frame.encode(), clock())
        }

        private fun flush() {
            val out = link.takeOutput()
            if (out.isNotEmpty()) stream.send(out)
        }
    }

    companion object {
        const val PREFS_NAME = "carplay_wireless"
        const val KEY_BT_MAC = "generated_bt_mac"
        const val KEY_LAST_PHONE_BT = "last_phone_bt"
        const val KEY_PROVEN_PHONES = "proven_carplay_phones"
        val FAKE_BT_MAC = byteArrayOf(0x02, 0x00, 0x00, 0x00, 0x00, 0x00)

        fun lastPhoneMac(context: Context): String? =
            context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(KEY_LAST_PHONE_BT, null)

        /** Internal Executive stop/timeout reason: retires CarPlay without invoking deliberate-exit hold (R7 / C3). */
        const val EXECUTIVE_INTERNAL_STOP = "executive_internal_stop"

        fun knownPhoneMacs(context: Context): Set<String> {
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val set = prefs.getStringSet(KEY_PROVEN_PHONES, emptySet()).orEmpty().toMutableSet()
            prefs.getString(KEY_LAST_PHONE_BT, null)?.takeIf { it.isNotBlank() }?.let { set.add(it) }
            return set
        }

        fun recordKnownPhone(context: Context, mac: String) {
            if (mac.isBlank()) return
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val updated = prefs.getStringSet(KEY_PROVEN_PHONES, emptySet()).orEmpty().toMutableSet()
            updated.add(mac)
            prefs.edit()
                .putString(KEY_LAST_PHONE_BT, mac)
                .putStringSet(KEY_PROVEN_PHONES, updated)
                .apply()
        }

        val WIRELESS_SENT = listOf(
            Iap2Messages.START_NOW_PLAYING, Iap2Messages.STOP_NOW_PLAYING,
            Iap2Messages.START_COMMUNICATIONS, Iap2Messages.STOP_COMMUNICATIONS,
            Iap2Messages.START_CALL_STATE, Iap2Messages.STOP_CALL_STATE,
            Iap2Messages.START_HID, Iap2Messages.ACCESSORY_HID_REPORT, Iap2Messages.STOP_HID,
            Iap2Messages.CARPLAY_START_SESSION,
            Iap2Messages.WIFI_INFORMATION,
        )

        val WIRELESS_RECEIVED = listOf(
            Iap2Messages.NOW_PLAYING_UPDATE,
            Iap2Messages.COMMUNICATIONS_UPDATE,
            Iap2Messages.CALL_STATE_UPDATE,
            Iap2Messages.DEVICE_HID_REPORT,
            Iap2Messages.CARPLAY_AVAILABILITY,
            Iap2Messages.WIRELESS_CARPLAY_UPDATE,
            Iap2Messages.PHONE_TRANSPORT_INFO,
            Iap2Messages.REQUEST_WIFI_INFORMATION,
        )

        fun formatMac(mac: ByteArray): String =
            mac.joinToString(":") { "%02X".format(Locale.US, it.toInt() and 0xff) }

        fun parseMac(text: String?): ByteArray? {
            if (text.isNullOrBlank()) return null
            val parts = text.trim().split(':', '-')
            if (parts.size != 6) return null
            return try {
                ByteArray(6) { parts[it].toInt(16).toByte() }
            } catch (_: NumberFormatException) {
                null
            }
        }

        fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(Locale.US, it.toInt() and 0xff) }

        /** `WifiInfo.getFrequency` is API 21; below it the channel is unknown and goes out as 0. */
        fun channelOf(sdk: Int, frequencyMhz: () -> Int?): Int =
            if (sdk >= Build.VERSION_CODES.LOLLIPOP) frequencyToChannel(frequencyMhz() ?: 5180) else 0

        private const val GROUP_RETRY_MS = 5_000L
        private const val GROUP_IDLE_RETRY_MS = 60_000L
        /** How long a start tries for its group every few seconds; after that once a minute, or when the app is opened. */
        private const val GROUP_ACTIVE_MS = 120_000L

        fun groupRetryPause(triedMs: Long): Long = if (triedMs < GROUP_ACTIVE_MS) GROUP_RETRY_MS else GROUP_IDLE_RETRY_MS

        /** How long CarPlay waits for Android Auto's group: at its start, and with an iPhone already connected. */
        private const val START_GROUP_WAIT_MS = 20_000L
        private const val IPHONE_GROUP_WAIT_MS = 8_000L

        fun leavesGroupToAndroidAuto(hosts: Boolean, waitedMs: Long, maxWaitMs: Long): Boolean = hosts && waitedMs < maxWaitMs

        /** How long an iPhone may take from its Bluetooth connection to CarPlay before the WiFi button acts again. */
        private const val IPHONE_START_MS = 40_000L

        /** CR7-05 / O2: join limit from when Wi-Fi details are sent to the iPhone before at most one rebuild. */
        internal const val JOIN_LIMIT_MS = 15_000L

        /** With [groupOnly] the iPhone is told only about this unit's own group, and only once its password is known. */
        fun mayOffer(groupOnly: Boolean, onGroup: Boolean, passphrase: String?): Boolean =
            !groupOnly || (onGroup && !passphrase.isNullOrEmpty())

        /** The group's own channel where Android tells it (API 29); 36 is what most units use otherwise. */
        fun p2pChannelOf(freqMhz: Int): Int = if (freqMhz > 0) frequencyToChannel(freqMhz) else 36

        fun frequencyToChannel(freqMhz: Int): Int = when {
            freqMhz in 2412..2472 -> (freqMhz - 2407) / 5
            freqMhz == 2484 -> 14
            freqMhz in 5170..5825 -> (freqMhz - 5000) / 5
            else -> 36
        }
    }
}
