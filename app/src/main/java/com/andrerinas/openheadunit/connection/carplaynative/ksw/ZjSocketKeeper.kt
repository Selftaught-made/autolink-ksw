// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.connection.carplaynative.ksw

import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * Holds data sockets that nobody uses any more, for the whole process. The unit's Bluetooth crashes when a phone sends
 * something after its socket was closed, so one is closed only after the module closed it, or [CLOSE_AFTER_MS] after a
 * newer one was opened. [ZjSharedStream] reads and drops what comes in meanwhile.
 */
object ZjSocketKeeper {
    const val CLOSE_AFTER_MS = 300L

    private val kept = ArrayList<ZjSharedStream>()
    private val timer: ScheduledExecutorService by lazy {
        Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "carplay-zj-keeper").apply { isDaemon = true } }
    }

    /** Test-only scheduler override so tests can prove exact [CLOSE_AFTER_MS] timing with a controlled clock. */
    @Volatile internal var schedulerForTest: ((Long, () -> Unit) -> Unit)? = null

    /** A socket is held here, so the module's socket file is known to accept connections. */
    val holding: Boolean get() = synchronized(this) { kept.any { !it.ended } }

    /** [replaced]: a newer socket is open already. */
    fun keep(stream: ZjSharedStream, replaced: Boolean) {
        val endedToClose: List<ZjSharedStream>
        var closeNow = false
        synchronized(this) {
            endedToClose = drainEndedLocked()
            if (!replaced) {
                if (stream.ended) closeNow = true else kept.add(stream)
            }
        }
        closeAllQuietly(endedToClose)
        if (closeNow) {
            runCatching { stream.close() }
        } else if (replaced) {
            if (stream.ended) runCatching { stream.close() } else closeLater(listOf(stream))
        }
    }

    /** Every opener calls this right after its connect succeeded. */
    fun newerOpened() {
        val endedToClose: List<ZjSharedStream>
        val liveToCloseLater: List<ZjSharedStream>
        synchronized(this) {
            endedToClose = drainEndedLocked()
            liveToCloseLater = ArrayList(kept)
            kept.clear()
        }
        closeAllQuietly(endedToClose)
        if (liveToCloseLater.isNotEmpty()) closeLater(liveToCloseLater)
    }

    /** Test-only cleanup so kept sockets never leak across tests. */
    internal fun resetForTest() {
        val all = synchronized(this) { ArrayList(kept).also { kept.clear() } }
        schedulerForTest = null
        closeAllQuietly(all)
    }

    private fun drainEndedLocked(): List<ZjSharedStream> {
        val ended = ArrayList<ZjSharedStream>()
        val i = kept.iterator()
        while (i.hasNext()) {
            val s = i.next()
            if (s.ended) {
                i.remove()
                ended.add(s)
            }
        }
        return ended
    }

    private fun closeAllQuietly(streams: List<ZjSharedStream>) {
        for (s in streams) runCatching { s.close() }
    }

    private fun closeLater(streams: List<ZjSharedStream>) {
        val task = { closeAllQuietly(streams) }
        val custom = schedulerForTest
        if (custom != null) {
            custom(CLOSE_AFTER_MS, task)
        } else {
            timer.schedule(task, CLOSE_AFTER_MS, TimeUnit.MILLISECONDS)
        }
    }
}
