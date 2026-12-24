package com.andrerinas.openheadunit.connection.wifi.modes.nativeaa.zjsocket

import android.os.SystemClock
import com.andrerinas.openheadunit.connection.carplaynative.ksw.KswModule
import com.andrerinas.openheadunit.connection.carplaynative.ksw.ZjSharedStream
import com.andrerinas.openheadunit.connection.carplaynative.ksw.ZjSocketKeeper
import com.andrerinas.openheadunit.connection.carplaynative.ksw.ZjSocketOwner
import com.andrerinas.openheadunit.connection.wifi.modes.nativeaa.hct.HctLocalSocket
import com.andrerinas.openheadunit.utils.AppLog
import com.andrerinas.openheadunit.utils.ExternalBtPolicy
import java.io.File
import java.io.IOException

/**
 * The connect answer for the ZJ socket. [answer] is the only read a UI path may make and never
 * connects; [measure] connects, so it runs on the IO dispatcher at bring-up and nowhere else.
 */
object ZjSocketProbe {

    internal data class ProbeDialResult(
        val stream: ZjSharedStream?,
        val outcome: ZjSocketPolicy.Outcome,
        val detail: String?,
    )

    @Volatile private var verdict: ZjSocketPolicy.Verdict? = null
    @Volatile private var connectedPath: String? = null
    @Volatile internal var existsForTest: ((String) -> Boolean)? = null
    @Volatile internal var dialForTest: ((String) -> ProbeDialResult)? = null

    private fun exists(path: String): Boolean = existsForTest?.invoke(path) ?: try { File(path).exists() } catch (e: Exception) { false }

    /** False with no socket file, else the cached answer; null means not measured yet. */
    fun answer(): Boolean? {
        if (ExternalBtPolicy.ZJ_SOCKET_PATHS.none { exists(it) }) return false
        return ZjSocketPolicy.cachedAnswer(verdict, SystemClock.elapsedRealtime())
    }

    /** The socket the carrier dials: the one that connected, else the first present, else the first. */
    fun path(): String = connectedPath
        ?: ExternalBtPolicy.ZJ_SOCKET_PATHS.firstOrNull { exists(it) }
        ?: ExternalBtPolicy.ZJ_SOCKET_PATHS.first()

    /** Connects once per path, closes at once, keeps the answer and logs one line. */
    fun measure(): ZjSocketPolicy.Probe {
        var detail: String? = null
        val result = ZjSocketPolicy.probe(ExternalBtPolicy.ZJ_SOCKET_PATHS, ::exists) { path ->
            // While the module listens, it alone opens the socket: a second client is never dialled beside it. Open now, or
            // opened by it before, is an answer; never opened yet is not known, and is asked again later.
            KswModule.shared()?.let { module ->
                detail = if (module.socketLive) "open by CarPlay's module" else "held by CarPlay's module"
                return@probe if (module.socketLive || module.socketOpened) ZjSocketPolicy.Outcome.CONNECTS else ZjSocketPolicy.Outcome.TIMED_OUT
            }
            if (ZjSocketKeeper.holding) {
                detail = "held by socket keeper"
                return@probe ZjSocketPolicy.Outcome.CONNECTS
            }
            // Dialled only as the socket's one owner; held by anyone else, also a module that still lets go, it is not.
            ownedDial(held = {
                detail = "held by another user of the socket"
                if (KswModule.socketOpenedByAny || ZjSocketKeeper.holding) ZjSocketPolicy.Outcome.CONNECTS else ZjSocketPolicy.Outcome.TIMED_OUT
            }) {
                if (ZjSocketKeeper.holding) {
                    detail = "held by socket keeper"
                    return@ownedDial ZjSocketPolicy.Outcome.CONNECTS
                }
                val attempt = dialStream(path)
                detail = attempt.detail
                attempt.stream?.let { stream ->
                    ZjSocketKeeper.newerOpened()
                    ZjSocketKeeper.keep(stream, false)
                }
                attempt.outcome
            }
        }
        verdict = ZjSocketPolicy.Verdict(ZjSocketPolicy.connects(result.outcome), SystemClock.elapsedRealtime())
        connectedPath = result.path.takeIf { ZjSocketPolicy.connects(result.outcome) }
        val shown = result.path ?: ExternalBtPolicy.ZJ_SOCKET_PATHS.first()
        AppLog.i("NativeAA: [ZJ] probe $shown: ${result.outcome}" + (detail?.let { " ($it)" } ?: ""))
        return result
    }

    private fun dialStream(path: String): ProbeDialResult {
        dialForTest?.let { return it(path) }
        val attempt = ZjSocketConnector.connect(path)
        val sock = attempt.socket ?: return ProbeDialResult(null, attempt.outcome, attempt.detail)
        val stream = try {
            ZjSharedStream(sock.inputStream, sock.outputStream, drains = false) { HctLocalSocket.close(sock) }
        } catch (e: IOException) {
            HctLocalSocket.close(sock)
            return ProbeDialResult(null, ZjSocketPolicy.Outcome.TIMED_OUT, "stream setup failed: ${e.message}")
        }
        return ProbeDialResult(stream, attempt.outcome, attempt.detail)
    }

    /**
     * [dial] as the socket's one owner, under a token of this attempt only: two measures at once are two owners, so the
     * second gets [held], and the first one's give never frees the socket under the second. Given back on every exit.
     */
    internal fun <T> ownedDial(held: () -> T, dial: () -> T): T {
        val attempt = Any()
        if (!ZjSocketOwner.take(attempt)) return held()
        try {
            return dial()
        } finally {
            ZjSocketOwner.give(attempt)
        }
    }

    /** A fresh arming keeps a positive answer and asks a negative one again. */
    fun beginArming() {
        if (!ZjSocketPolicy.keptAtArming(verdict)) forgetNegative()
    }

    fun forgetNegative() {
        if (verdict?.connects == false) verdict = null
    }
}
