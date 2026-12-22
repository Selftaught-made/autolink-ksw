package com.andrerinas.openheadunit.connection.carplaynative.airplay

import com.andrerinas.openheadunit.connection.carplaybox.CarPlayBoxAudioFormat
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock

/**
 * The format each audio channel plays now, and the stream that owns it. A stream that plays on a channel with another
 * format reconfigures it.
 *
 * Two live streams of one connection that map to one channel (main audio and main high audio both to music) share it
 * by this rule: the channel is the stream's that played last, and a different format is configured again. A stream that
 * was replaced or torn down takes it no more ([play] with its `live` look). Each channel has a lock of its own, so a
 * stream that hangs in a write holds only its own channel.
 *
 * @param clock milliseconds, for the pause after a configure that failed
 */
class AudioChannelFormats(private val clock: () -> Long = { System.nanoTime() / 1_000_000 }) {
    private data class ActiveConfig(val format: CarPlayBoxAudioFormat.Format, val reserveMs: Long?)

    private val current = HashMap<Int, ActiveConfig>()
    /** The stream that wrote last to each channel. */
    private val owners = HashMap<Int, Any>()
    /** When a configure of the channel last failed, so that the next try waits [RETRY_MS] and does not run per packet. */
    private val failedAt = HashMap<Int, Long>()
    /** When the active owner last wrote to each channel, used to prevent low-priority reserve oscillation. */
    private val lastWriteAt = HashMap<Int, Long>()
    private val channelLocks = ConcurrentHashMap<Int, ReentrantLock>()

    private fun lockOf(channel: Int): ReentrantLock = channelLocks.computeIfAbsent(channel) { ReentrantLock() }

    private inline fun <T> withChannel(channel: Int, block: () -> T): T {
        val lock = lockOf(channel)
        lock.lock()
        try { return block() } finally { lock.unlock() }
    }

    /** The stream of [owner] ended. True if it was the last to play on [channel], which is then free for any format. */
    fun release(channel: Int, owner: Any): Boolean = withChannel(channel) { releaseNow(channel, owner) }

    private fun releaseNow(channel: Int, owner: Any): Boolean = synchronized(this) {
        if (owners[channel] !== owner) return false
        owners.remove(channel)
        current.remove(channel)
        failedAt.remove(channel)
        lastWriteAt.remove(channel)
        true
    }

    /**
     * As [needsConfigure], and runs [configure] when it is needed, in one step on the channel with every other stream's
     * look and with [release]: a stream that ends never undoes a newer stream's configuration. A [configure] that throws
     * leaves the channel unconfigured, so that the next packet tries again.
     */
    fun configureIfNeeded(
        channel: Int,
        format: CarPlayBoxAudioFormat.Format,
        owner: Any,
        reserveMs: Long? = null,
        configure: () -> Unit,
    ): Boolean = withChannel(channel) { configureNow(channel, ActiveConfig(format, reserveMs), owner, configure, force = false) }

    private fun configureNow(channel: Int, config: ActiveConfig, owner: Any, configure: () -> Unit, force: Boolean): Boolean {
        val needed = synchronized(this) {
            owners[channel] = owner
            (force || current[channel] != config).also { if (it) current.remove(channel) }
        }
        if (!needed) return false
        configure()
        synchronized(this) { current[channel] = config; failedAt.remove(channel) }
        return true
    }

    /**
     * One packet of [owner]'s stream: in one step on [channel], it looks that the stream is still [live], configures the
     * channel when its format/reserve differs or its player is gone ([playerLive] false), then runs [write]. False when nothing
     * was written: the stream was retired, or the configure failed (it is tried again after [RETRY_MS], and its
     * exception goes to the caller once).
     */
    fun play(
        channel: Int,
        format: CarPlayBoxAudioFormat.Format,
        owner: Any,
        live: () -> Boolean,
        playerLive: () -> Boolean = { true },
        reserveMs: Long? = null,
        configure: () -> Unit,
        write: () -> Unit,
    ): Boolean = withChannel(channel) {
        if (!live()) return false
        val now = clock()
        val waiting = synchronized(this) { failedAt[channel]?.let { now - it < RETRY_MS } == true }
        if (waiting) return false
        val heldByHighReserve = synchronized(this) {
            val active = current[channel]
            val activeOwner = owners[channel]
            active != null && active.reserveMs != null && reserveMs == null &&
                activeOwner != null && activeOwner !== owner &&
                lastWriteAt[channel]?.let { now - it < RESERVE_HOLD_MS } == true
        }
        if (heldByHighReserve) return false
        val config = ActiveConfig(format, reserveMs)
        // The channel's player may be gone (it did not start, or ended) also when another stream configured it last: any
        // stream that would write with the format the channel has looks at the player first.
        val stale = synchronized(this) { current[channel] == config } && !playerLive()
        try {
            configureNow(channel, config, owner, configure, force = stale)
        } catch (e: RuntimeException) {
            synchronized(this) { failedAt[channel] = now }
            throw e
        }
        // A configure that hung until the stream was retired: its packet goes nowhere.
        if (!live()) return false
        write()
        synchronized(this) { lastWriteAt[channel] = now }
        true
    }

    /** As [release], and runs [ended] when it frees the channel, in the same step. */
    fun release(channel: Int, owner: Any, ended: () -> Unit): Boolean =
        withChannel(channel) { releaseNow(channel, owner).also { if (it) ended() } }

    /**
     * Frees every configured channel held by this connection without blocking on a hung driver thread.
     */
    fun releaseAll(ended: (Int) -> Unit) {
        val snapshot = synchronized(this) { current.keys.toList() }
        for (channel in snapshot) {
            val lock = lockOf(channel)
            if (!lock.tryLock()) continue
            try {
                val had = synchronized(this) {
                    val configured = current.remove(channel) != null
                    owners.remove(channel)
                    failedAt.remove(channel)
                    lastWriteAt.remove(channel)
                    configured
                }
                if (had) ended(channel)
            } finally {
                lock.unlock()
            }
        }
    }

    /** True when the sink must be configured before this stream writes. */
    @Synchronized
    fun needsConfigure(channel: Int, format: CarPlayBoxAudioFormat.Format, owner: Any? = null, reserveMs: Long? = null): Boolean {
        if (owner != null) owners[channel] = owner
        val config = ActiveConfig(format, reserveMs)
        if (current[channel] == config) return false
        current[channel] = config
        return true
    }

    companion object {
        const val RETRY_MS = 500L
        const val RESERVE_HOLD_MS = 500L
    }
}
