// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.connection.carplaynative.ksw

import android.content.ContentResolver
import android.os.Build
import android.provider.Settings
import android.system.Os
import android.system.OsConstants
import androidx.annotation.RequiresApi
import com.andrerinas.openheadunit.utils.ExternalBtPolicy
import java.io.Closeable
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * When the unit's Bluetooth is told to stop copying an iPhone's contacts. Its own app passes the whole phone book on in
 * one message at the end of the copy; a large one is over Android's limit, that app crashes, and Bluetooth goes off.
 * CarPlay shows the iPhone's contacts without that copy. The copy starts about a second before the module announces the
 * iPhone, and that app may ask for it again a little later, so the stop is repeated. Not thread-safe.
 */
class ContactStopPolicy {
    private var since: Long? = null
    private var sent = 0

    /** True when the stop should be sent now. Starts anew with each connection of an iPhone. */
    fun due(now: Long, iphone: Boolean): Boolean {
        if (!iphone) {
            since = null
            return false
        }
        val from = since ?: now.also { since = it; sent = 0; failures = 0; retryAt = Long.MIN_VALUE }
        if (sent >= AT_MS.size || now - from < AT_MS[sent] || now < retryAt) return false
        sent++
        // Never two within a second, also when one was due late.
        retryAt = now + RETRY_MS
        return true
    }

    /**
     * The stop that [due] gave did not go out: it is due again, at most [MAX_NOT_SENT] times for one connection, and
     * not before [RETRY_MS], so the unit's Bluetooth never gets a burst of them.
     */
    fun notSent(now: Long) {
        if (sent == 0 || failures >= MAX_NOT_SENT) return
        failures++
        sent--
        retryAt = now + RETRY_MS
    }

    private var failures = 0
    private var retryAt = Long.MIN_VALUE

    companion object {
        val AT_MS = longArrayOf(0, 2_000, 5_000, 9_000)
        const val MAX_NOT_SENT = 3
        const val RETRY_MS = 1_000L
    }
}

/**
 * Lets one sender's commands to the unit's Bluetooth, and its requests to the service, through only while it is open.
 * [pass] looks at that, and at what the sender still needs, in one step with [close]: once [close] returned, nothing of
 * that sender goes out any more. A command is one short write, so nobody waits long here.
 */
class KswGate {
    @Volatile private var open = true

    fun close() = synchronized(this) { open = false }

    val isOpen: Boolean get() = open

    /** [action] while open and [still] holds; null when it did not run. */
    fun <T> pass(still: () -> Boolean = { true }, action: () -> T): T? = synchronized(this) { if (open && still()) action() else null }
}

/** Structured progress from a single UART write attempt on `/dev/goc_serial` (R4-12). */
enum class SerialWriteStatus {
    /** Zero bytes reached the UART before failing (open failure, API < 24, or EAGAIN/EINTR/error before byte 0). */
    NONE_WRITTEN,
    /** At least one byte was written, then a fatal error, deadline, or interrupt stopped the write mid-frame. */
    PARTIAL_FAILED,
    /** Every byte of the frame was written cleanly. */
    COMPLETE,
}

/** Outcome of an arbitrated serial command submitted through [KswBluetoothLine.sendIf] (R4-03 / R4-12). */
enum class SerialSendOutcome {
    /** Vetoed by the fresh pre-write check after acquiring serialLock and waiting the gap; zero bytes written. */
    VETOED,
    /** Admitted and written completely. */
    SENT,
    /** Admitted, but failed with zero bytes written (or interrupted while waiting gap / before byte 0). */
    FAILED_NONE_WRITTEN,
    /** Admitted, wrote a partial prefix, then failed; serial line is marked dirty for framing recovery. */
    FAILED_PARTIAL,
}

/** Minimal fd-scoped UART session allowing deterministic tests of [KswBluetoothLine.writeFully] (R4-12). */
internal interface SerialPortSession : Closeable {
    /**
     * Attempts one non-blocking write of up to [length] bytes from [bytes] starting at [offset].
     * Returns > 0 for bytes written, 0 for retryable EAGAIN/EINTR, or -1 for permanent I/O failure.
     */
    fun writeOnce(bytes: ByteArray, offset: Int, length: Int): Int
}

/**
 * Writes commands to the line of the unit's own Bluetooth app. Nothing is read there, as that would take the module's
 * answers from that app.
 *
 * Unified serial command arbiter (H-03 / R4-03 / R4-12):
 * 1. Acquires [serialLock] and enforces [MIN_COMMAND_GAP_MS] BEFORE evaluating pre-write admission or claiming.
 * 2. Evaluates fresh non-blocking pre-write checks (never taking KswGate, coordinatorLock, or blocking Binder IPC
 *    under [serialLock]) immediately before writing bytes.
 * 3. Tracks partial write failures ([SerialWriteStatus.PARTIAL_FAILED]) and terminates any dirty partial frame with
 *    [FRAMING_RECOVERY_BYTES] (respecting [MIN_COMMAND_GAP_MS] and re-evaluating pre-write checks) before writing the
 *    next admitted command, without blindly retrying the failed command.
 */
object KswBluetoothLine {
    private const val LINE = "/dev/goc_serial"
    /** Disconnects the hands-free profile of the phone whose 12-hex address follows (or current phone if bare). */
    const val RELEASE_CALLS = "SE"
    /** Disconnects A2DP and AVRCP of the phone whose 12-hex address follows (or current phone if bare). */
    const val RELEASE_MEDIA = "DA"
    /** Disconnects HFP, A2DP, and SPP for the phone whose 12-hex address follows. */
    const val DISCONNECT_DEVICE = "CD"
    /** Ends a running copy of the phone book. */
    const val STOP_CONTACTS = "PS"
    /** Hangs up on every phone, then connects the one whose address follows. */
    const val CALL_PHONE = "CC"
    private const val START_MS = 8_000L
    internal const val MIN_COMMAND_GAP_MS = 25L
    internal const val WRITE_DEADLINE_NS = 100_000_000L
    internal const val RETRY_SLEEP_MS = 5L
    internal val FRAMING_RECOVERY_BYTES: ByteArray = "\r\n".toByteArray()

    /** Leaf lock serializing all `/dev/goc_serial` AT writes across KswCallBack, KswCallRelease, and KswModule (H-03). */
    private val serialLock = Any()
    private var hasLastWrite = false
    private var lastWriteAtMs = 0L
    @Volatile private var lineDirty = false

    /** Lock-free registry of live ContentResolvers so STOP_CONTACTS can check `isCalling` right before write. */
    private val callingResolvers = ConcurrentHashMap<Any, ContentResolver>()

    internal val isLineDirty: Boolean get() = lineDirty

    internal fun registerCallingResolver(owner: Any, resolver: ContentResolver) {
        callingResolvers[owner] = resolver
    }

    internal fun unregisterCallingResolver(owner: Any) {
        callingResolvers.remove(owner)
    }

    internal fun resetForTest() {
        synchronized(serialLock) {
            hasLastWrite = false
            lastWriteAtMs = 0L
            lineDirty = false
        }
        callingResolvers.clear()
    }

    private val defaultPortOpener: (String) -> SerialPortSession? = { path ->
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) null else KswBluetoothPort.open(path)
    }
    private val defaultWriter: (String, ByteArray) -> Boolean = { path, bytes ->
        writePort(path, bytes) == SerialWriteStatus.COMPLETE
    }

    internal var portOpener: (String) -> SerialPortSession? = defaultPortOpener
    internal var portNanoClock: () -> Long = { System.nanoTime() }
    internal var portRetrySleepMs: (Long) -> Unit = { Thread.sleep(it) }
    internal var structuredWriter: ((String, ByteArray) -> SerialWriteStatus)? = null
    internal var writer: (String, ByteArray) -> Boolean = defaultWriter
    internal var clockMs: () -> Long = { System.nanoTime() / 1_000_000L }
    internal var sleepMs: (Long) -> Unit = { Thread.sleep(it) }
    internal var startingCheck: () -> Boolean = { starting() }

    /** The unit's Bluetooth makes its socket anew as it starts. A command before it is up can make it crash again. */
    fun starting(madeAt: Long = File(ExternalBtPolicy.ZJ_SOCKET_PATHS.first()).lastModified(), now: Long = System.currentTimeMillis()): Boolean =
        now - madeAt in 0 until START_MS

    /** Sends [command] through the unified arbiter; returns true only if all bytes were written cleanly. */
    fun send(command: String): Boolean = sendIf(command) == SerialSendOutcome.SENT

    /**
     * Unified serial command arbiter (R4-03 / R4-12):
     * - Acquires [serialLock] and waits [MIN_COMMAND_GAP_MS] FIRST.
     * - Evaluates [beforeWrite] (plus built-in [STOP_CONTACTS] startup & call-safety checks) fresh right before writing.
     * - If a previous command failed mid-frame ([isLineDirty]), performs controlled framing recovery with
     *   [FRAMING_RECOVERY_BYTES], waits [MIN_COMMAND_GAP_MS], and RE-EVALUATES [beforeWrite] before claiming/writing.
     * - Invokes [claim] atomically ONLY immediately before writing [command]'s bytes.
     */
    fun sendIf(
        command: String,
        beforeWrite: () -> Boolean = { true },
        claim: () -> Boolean = { true },
    ): SerialSendOutcome {
        val bytes = "AT#$command\r\n".toByteArray()
        return synchronized(serialLock) {
            if (!waitGapLocked()) return@synchronized SerialSendOutcome.FAILED_NONE_WRITTEN
            if (!basePreCheck(command) || !beforeWrite()) return@synchronized SerialSendOutcome.VETOED

            if (lineDirty) {
                val recovery = writeInternal(LINE, FRAMING_RECOVERY_BYTES)
                if (recovery != SerialWriteStatus.NONE_WRITTEN) {
                    lastWriteAtMs = clockMs()
                    hasLastWrite = true
                }
                if (recovery != SerialWriteStatus.COMPLETE) {
                    return@synchronized SerialSendOutcome.FAILED_NONE_WRITTEN
                }
                lineDirty = false
                if (!waitGapLocked()) return@synchronized SerialSendOutcome.FAILED_NONE_WRITTEN
                if (!basePreCheck(command) || !beforeWrite()) return@synchronized SerialSendOutcome.VETOED
            }

            val usesPortOpener = structuredWriter == null && writer === defaultWriter
            val status = if (usesPortOpener) {
                val session = try {
                    portOpener(LINE)
                } catch (_: RuntimeException) {
                    return@synchronized SerialSendOutcome.FAILED_NONE_WRITTEN
                } ?: return@synchronized SerialSendOutcome.FAILED_NONE_WRITTEN
                try {
                    if (!basePreCheck(command) || !beforeWrite()) {
                        return@synchronized SerialSendOutcome.VETOED
                    }
                    if (!claim()) {
                        return@synchronized SerialSendOutcome.VETOED
                    }
                    writeFully(
                        session = session,
                        bytes = bytes,
                        deadlineDurationNs = WRITE_DEADLINE_NS,
                        retrySleepMs = RETRY_SLEEP_MS,
                        nanoClock = portNanoClock,
                        sleep = portRetrySleepMs,
                    )
                } finally {
                    runCatching { session.close() }
                }
            } else {
                if (!claim()) return@synchronized SerialSendOutcome.VETOED
                writeInternal(LINE, bytes)
            }
            if (status != SerialWriteStatus.NONE_WRITTEN) {
                lastWriteAtMs = clockMs()
                hasLastWrite = true
            }
            when (status) {
                SerialWriteStatus.COMPLETE -> SerialSendOutcome.SENT
                SerialWriteStatus.NONE_WRITTEN -> SerialSendOutcome.FAILED_NONE_WRITTEN
                SerialWriteStatus.PARTIAL_FAILED -> {
                    lineDirty = true
                    SerialSendOutcome.FAILED_PARTIAL
                }
            }
        }
    }

    private fun waitGapLocked(): Boolean {
        if (hasLastWrite) {
            val elapsed = clockMs() - lastWriteAtMs
            if (elapsed in 0 until MIN_COMMAND_GAP_MS) {
                val wait = MIN_COMMAND_GAP_MS - elapsed
                try {
                    sleepMs(wait)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return false
                }
            }
        }
        return true
    }

    private fun basePreCheck(command: String): Boolean {
        if (command == STOP_CONTACTS) {
            if (startingCheck()) return false
            if (!isStopContactsCallSafe()) return false
        }
        return true
    }

    private fun isStopContactsCallSafe(): Boolean {
        if (KswStatus.vendorCallState(requireWhenAbsent = KswStatus.isVendorCallStatusRequired()) != KswStatus.VendorCallState.CLEAR) {
            return false
        }
        val resolver = callingResolvers.values.firstOrNull() ?: return true
        return KswSettingsCallCache.readCalling(resolver) == KswSettingsCallCache.CallingRead.CLEAR
    }

    private fun writeInternal(path: String, bytes: ByteArray): SerialWriteStatus {
        structuredWriter?.let { return it(path, bytes) }
        val customWriter = writer
        if (customWriter !== defaultWriter) {
            return if (customWriter(path, bytes)) SerialWriteStatus.COMPLETE else SerialWriteStatus.NONE_WRITTEN
        }
        return writePort(path, bytes)
    }

    internal fun writePort(path: String, bytes: ByteArray): SerialWriteStatus {
        val session = try {
            portOpener(path)
        } catch (_: RuntimeException) {
            return SerialWriteStatus.NONE_WRITTEN
        } ?: return SerialWriteStatus.NONE_WRITTEN
        return try {
            writeFully(
                session = session,
                bytes = bytes,
                deadlineDurationNs = WRITE_DEADLINE_NS,
                retrySleepMs = RETRY_SLEEP_MS,
                nanoClock = portNanoClock,
                sleep = portRetrySleepMs,
            )
        } finally {
            runCatching { session.close() }
        }
    }

    internal fun writeFully(
        session: SerialPortSession,
        bytes: ByteArray,
        deadlineDurationNs: Long = WRITE_DEADLINE_NS,
        retrySleepMs: Long = RETRY_SLEEP_MS,
        nanoClock: () -> Long = { System.nanoTime() },
        sleep: (Long) -> Unit = { Thread.sleep(it) },
    ): SerialWriteStatus {
        var offset = 0
        val startedNs = nanoClock()
        while (offset < bytes.size) {
            val written = try {
                session.writeOnce(bytes, offset, bytes.size - offset)
            } catch (_: RuntimeException) {
                -1
            }
            when {
                written > 0 -> offset += minOf(written, bytes.size - offset)
                written < 0 -> return if (offset > 0) SerialWriteStatus.PARTIAL_FAILED else SerialWriteStatus.NONE_WRITTEN
                else -> {
                    if (nanoClock() - startedNs >= deadlineDurationNs) {
                        return if (offset > 0) SerialWriteStatus.PARTIAL_FAILED else SerialWriteStatus.NONE_WRITTEN
                    }
                    try {
                        sleep(retrySleepMs)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return if (offset > 0) SerialWriteStatus.PARTIAL_FAILED else SerialWriteStatus.NONE_WRITTEN
                    }
                }
            }
        }
        return SerialWriteStatus.COMPLETE
    }
}

/** Isolated behind API 21 so Dalvik (API 16/19) never verifies android.system.Os on class load. */
@RequiresApi(Build.VERSION_CODES.LOLLIPOP)
private object KswBluetoothPort {
    fun open(path: String): SerialPortSession? {
        val fd = try {
            Os.open(path, OsConstants.O_WRONLY or OsConstants.O_NOCTTY or OsConstants.O_NONBLOCK, 0)
        } catch (_: android.system.ErrnoException) {
            return null
        } catch (_: RuntimeException) {
            return null
        }
        return object : SerialPortSession {
            override fun writeOnce(bytes: ByteArray, offset: Int, length: Int): Int = try {
                Os.write(fd, bytes, offset, length)
            } catch (e: android.system.ErrnoException) {
                if (e.errno == OsConstants.EAGAIN || e.errno == OsConstants.EINTR) 0 else -1
            } catch (_: RuntimeException) {
                -1
            }

            override fun close() {
                runCatching { Os.close(fd) }
            }
        }
    }
}
