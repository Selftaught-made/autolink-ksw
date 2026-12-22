// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.connection.carplaynative.ksw

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.provider.Settings
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.widget.Toast
import androidx.annotation.RequiresApi
import com.andrerinas.openheadunit.App
import com.andrerinas.openheadunit.R
import com.andrerinas.openheadunit.connection.carplaynative.CarPlaySigner
import com.andrerinas.openheadunit.connection.wifi.modes.nativeaa.hct.HctLocalSocket
import com.andrerinas.openheadunit.connection.wifi.modes.nativeaa.zjsocket.ZjSocketConnector
import com.andrerinas.openheadunit.utils.AppLog
import com.andrerinas.openheadunit.utils.ExternalBtPolicy
import com.andrerinas.openheadunit.connection.wifi.MacAddressPolicy
import com.andrerinas.openheadunit.utils.OemAppManager
import com.andrerinas.openheadunit.utils.SystemProperties
import com.andrerinas.openheadunit.utils.ToastUtils
import com.andrerinas.openheadunit.utils.adb.AdbManager
import java.io.File
import java.io.IOException

/** Wireless CarPlay with what a KSW unit already has: its Apple chip and its external Bluetooth module. */
object KswCarPlay {
    private const val CONTROL = "/dev/zj_bt_serial"
    /** ZLink uses the same chip and the same module, so nothing here runs beside it. */
    private val ZLINK = listOf("com.zjinnova.zlink", "com.zjinnova.zlink5")

    private var signer: CarPlaySigner? = null
    @Volatile private var mayPass = false
    @Volatile private var firewallVerifiedInProcess = false

    /** A KSW unit with both device nodes and without an enabled ZLink. Opens nothing. */
    fun available(context: Context): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.N &&
            Build.DISPLAY.contains("ksw", ignoreCase = true) &&
            File(KswRootStep.PATH).exists() && File(CONTROL).exists() &&
            ZLINK.none { OemAppManager.isPackageEnabled(context, it) }

    /** The user switched it on, which includes the root step, and this unit has the parts. */
    fun wanted(context: Context): Boolean = App.provide(context).settings.carPlayKswChip && available(context)

    /**
     * The unit's Apple chip, or null. Takes root for a moment on the first call after a restart. Blocks for seconds, or
     * for about a minute while the unit does not answer yet, as long as the start is [stillWanted].
     */
    fun signer(context: Context, stillWanted: () -> Boolean): CarPlaySigner? = try {
        KswRetry.first(stillWanted, { mayPass }, { Thread.sleep(it) }) { signerNow(context, stillWanted) }
    } catch (_: InterruptedException) {
        null
    }

    /**
     * Lets go of the chip: the feature was switched off, or the service ends. The next start opens it anew. Returns at
     * once: a start that is still setting the chip up is waited for on another thread, and what it made is let go too.
     */
    fun release() {
        // Only what was set up, or was being set up, when the release was asked for: a release that runs late never takes
        // a signer that a later setup made or took over. Each setup has its number before it does anything.
        val upTo = epochs.ceiling()
        Thread({ releaseNow(upTo) }, "carplay-ksw-release").apply { isDaemon = true }.start()
    }

    /** Which setup the signer belongs to; read and changed under this object's lock, except [SetupEpochs.ceiling]. */
    private val epochs = SetupEpochs()

    @Synchronized
    private fun releaseNow(upTo: Int = Int.MAX_VALUE) {
        if (signer != null && !epochs.releases(upTo)) return
        (signer as? SerialSigner)?.retire()
        signer = null
        bus?.let { runCatching { it.close() } }
        bus = null
    }

    private var bus: KswMfiBus? = null

    @Synchronized
    private fun signerNow(context: Context, stillWanted: () -> Boolean): CarPlaySigner? {
        if (!stillWanted()) return null
        return setUp(context, epochs.begin(), stillWanted)
    }

    private fun setUp(context: Context, mine: Int, stillWanted: () -> Boolean): CarPlaySigner? {
        // Kept only while this start is still wanted, feature is enabled, and the chip's node is still this app's.
        if (!stillWanted()) return null
        signer?.let {
            if (stillWanted() && wanted(context) && firewallVerifiedInProcess && File(KswRootStep.PATH).let { f -> f.canRead() && f.canWrite() }) {
                epochs.own(mine)
                return it
            } else {
                releaseNow()
            }
        }
        mayPass = false
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N || !wanted(context) || !stillWanted()) return null
        mayPass = true
        val outcome = try {
            rootStep(context).run()
        } catch (e: Exception) {
            // Reading or making the ADB key; nothing was asked of adbd yet.
            AppLog.w("CarPlayKsw: root step not started (${e.javaClass.simpleName})")
            return null
        }
        val line = "CarPlayKsw: root step ${outcome.result} in ${outcome.totalMs} ms: ${outcome.detail}"
        if (outcome.ok) AppLog.i(line) else AppLog.e(line)
        if (outcome.result == KswRootResult.ADBD_IS_ROOT) Handler(Looper.getMainLooper()).post {
            ToastUtils.showToast(context, R.string.carplay_ksw_restart_now, Toast.LENGTH_LONG, force = true)
        }
        if (!outcome.ok) {
            mayPass = outcome.result.mayPass
            return null
        }
        firewallVerifiedInProcess = true
        if (!stillWanted() || !wanted(context)) return null
        val bus = KswNative.openMfi()?.let(::KswMfiBus)
        if (bus == null) {
            AppLog.w("CarPlayKsw: the chip's bus does not open")
            return null
        }
        // A probe that throws leaves no open bus behind either.
        val chip = runCatching { SerialSigner.alone { bus.signer() } }.getOrNull()
        if (chip == null) {
            AppLog.w("CarPlayKsw: no answer from the Apple chip")
            bus.close()
            return null
        }
        // Switched off or start cancelled while the chip was set up: nothing is kept (RC5-23).
        if (!stillWanted() || !wanted(context)) {
            bus.close()
            return null
        }
        AppLog.i("CarPlayKsw: Apple chip ready")
        this.bus = bus
        return SerialSigner(chip) { broken ->
            synchronized(this) {
                if (signer !== broken) return@synchronized
                AppLog.w("CarPlayKsw: the Apple chip stopped answering; it is opened anew at the next start")
                releaseNow()
            }
        }.also { signer = it; epochs.own(mine) }
    }

    /** Starts listening to the Bluetooth module, or null where [wanted] is false. */
    fun openModule(context: Context, busy: () -> Boolean, onIphone: (ZjSharedStream.Lease) -> Unit): KswModule? {
        if (!wanted(context)) return null
        // As in Android Auto: with "keep calls on the phone", the unit's Bluetooth lets go of the iPhone's calls.
        val calls = KswCallRelease(context)
        return KswModule(
            openControl = KswNative::openControl,
            openData = {
                ZjSocketConnector.connect(ExternalBtPolicy.ZJ_SOCKET_PATHS.first()).socket?.let { s ->
                    try {
                        ZjSharedStream(s.inputStream, s.outputStream, drains = false) { HctLocalSocket.close(s) }
                    } catch (_: IOException) {
                        HctLocalSocket.close(s)
                        null
                    }
                }
            },
            busy = busy,
            onCarPlay = onIphone,
            log = { AppLog.i("CarPlayKsw: $it") },
            clock = SystemClock::elapsedRealtime,
            stopContacts = {
                val sent = KswBluetoothLine.send(KswBluetoothLine.STOP_CONTACTS)
                AppLog.i("CarPlayKsw: contact copy to this unit: ${if (sent) "asked to stop" else "the line does not open"}")
                sent
            },
            onCarPlayLive = { live -> if (live && App.provide(context).settings.keepCallsOnPhone) calls.begin(carPlay = true) else calls.end() },
        )
    }

    /**
     * The module's own Bluetooth address, the one the phone is paired with, as `AA:BB:CC:DD:EE:FF`.
     *
     * 0.26: from [MODULE_ADDRESS_PROPERTY]. Through 0.25 it came from `persist.zj.BTmac`, which on the AVIN holds the
     * last iPhone's address, not this unit's: compared on 12-16 and 12-17, it was the iPhone's, while
     * `persist.sys.zj.bt` was the address the unit's Bluetooth app reports as its own (`onLocalAddress`). So CarPlay told
     * the iPhone, in its identification and its AirPlay device ID, that the car's Bluetooth was the iPhone itself.
     */
    fun moduleAddress(): String? = moduleAddressOf(SystemProperties.get(MODULE_ADDRESS_PROPERTY, ""), lastPhoneAddress())

    /** `persist.zj.BTmac`: on the AVIN the address of the last iPhone, never this unit's. Not for any log. */
    fun lastPhoneAddress(): String? =
        MacAddressPolicy.parse(SystemProperties.get(ExternalBtPolicy.ZJ_MODULE_ADDRESS_PROPERTY, ""), allowBare = true)

    /** The unit's own address from [own], never one that is the phone's. */
    internal fun moduleAddressOf(own: String?, phone: String?): String? =
        MacAddressPolicy.parse(own, allowBare = true)?.takeIf { it != phone }

    /** Where the unit's Bluetooth module keeps its own address, as `AA:BB:CC:DD:EE:FF`. */
    const val MODULE_ADDRESS_PROPERTY = "persist.sys.zj.bt"

    @RequiresApi(Build.VERSION_CODES.N)
    private fun rootStep(context: Context) = KswRootStep(
        adb = KswAdbClient(AdbManager.setupCrypto(context.filesDir)),
        node = ChipNode::state,
        uid = Process.myUid(),
        mark = rootMark(context),
        now = SystemClock::elapsedRealtime,
        verifyFirewall = true,
    )

    @RequiresApi(Build.VERSION_CODES.N)
    private fun rootMark(context: Context) = object : KswRootMark {
        private val prefs = context.getSharedPreferences("carplay_ksw", Context.MODE_PRIVATE)
        private val boot = Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)
        override var hotspotBlocked: Boolean
            get() = boot >= 0 && prefs.getInt("blockedInBoot", -1) == boot
            set(value) { prefs.edit().putInt("blockedInBoot", if (value) boot else -1).apply() }
    }
}

/** Apart, because older Android versions crash on merely loading a class that catches [ErrnoException]. */
@RequiresApi(Build.VERSION_CODES.N)
private object ChipNode {
    private const val I2C_MAJOR = 89L

    fun state(): KswNodeState? = try {
        val s = Os.lstat(KswRootStep.PATH)
        // Linux dev_t: major in bits 8-19, minor in bits 0-7 and 20-31.
        val major = (s.st_rdev shr 8) and 0xfff
        val minor = (s.st_rdev and 0xff) or ((s.st_rdev shr 12) and 0xfff00)
        KswNodeState(OsConstants.S_ISCHR(s.st_mode) && major == I2C_MAJOR && minor == 5L, s.st_uid, s.st_gid, s.st_mode and 0b111_111_111)
    } catch (_: ErrnoException) { null }
}

/**
 * The numbers of the chip's setups. Each setup takes the next number as it begins; the signer belongs to the setup that
 * made it or last took it over. A release asked for at some moment takes the signer only if it belongs to a setup that
 * had begun by then: one that begins after the release was asked for keeps it.
 */
internal class SetupEpochs {
    private val epoch = java.util.concurrent.atomic.AtomicInteger()
    @Volatile private var owner = 0

    /** A setup begins: its number. */
    fun begin(): Int = epoch.incrementAndGet()

    /** For a release asked for now: every setup up to this one had begun. */
    fun ceiling(): Int = epoch.get()

    /** The signer is setup [no]'s now. */
    fun own(no: Int) { owner = no }

    /** True when a release asked for at [upTo] may take the signer. */
    fun releases(upTo: Int): Boolean = owner <= upTo
}
