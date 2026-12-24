// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.connection.carplaynative.wireless

import com.andrerinas.openheadunit.connection.carplaynative.usb.BlockingDuplexByteStream
import java.io.Closeable
import java.util.Collections
import java.util.IdentityHashMap

/**
 * What the current start of wireless CarPlay published: its AirPlay server, mDNS responder, Bluetooth listener, the
 * way it serves an iPhone on the KSW module, and the iAP2 runner of the iPhone that came for it. Every change goes
 * through [owner], so a start or an event that a stop overtook can neither publish, nor stop or replace what a newer
 * start owns, and a stop takes everything in one step.
 */
internal class StartParts<S : Closeable, M : Closeable, B : Closeable, R : StartParts.Runner>(private val owner: StartOwner) {
    interface Runner {
        fun start()
        fun stop()
    }

    @Volatile var server: S? = null
        private set
    @Volatile var mdns: M? = null
        private set
    @Volatile var bluetooth: B? = null
        private set
    @Volatile var runner: R? = null
        private set
    @Volatile var moduleIphone: ((BlockingDuplexByteStream) -> Unit)? = null
        private set

    /** Each publishes only while [started] is current; [also] runs in that same step. False: the caller closes it. */
    fun publishServer(started: Int, value: S, also: () -> Unit = {}) = owner.commit(started, value) { server = it; also() }
    fun publishMdns(started: Int, value: M) = owner.commit(started, value) { mdns = it }
    fun publishBluetooth(started: Int, value: B) = owner.commit(started, value) { bluetooth = it }
    fun publishModuleIphone(started: Int, value: (BlockingDuplexByteStream) -> Unit) = owner.commit(started, value) { moduleIphone = it }

    /**
     * The runner of an iPhone that came for [started]: it replaces the one there is and is started, both only while
     * [started] is current. A late iPhone of an older start stops nothing. [also] runs first, in the same step.
     */
    fun startRunner(started: Int, value: R, also: () -> Unit = {}): Boolean = owner.commit(started, value) {
        runner?.stop()
        runner = it
        also()
        it.start()
    }

    /** Stops the runner there is now: the session ended, or the user asked for it. */
    fun stopRunner() = owner.locked { runner?.stop(); runner = null }

    /** As [stopRunner], only while [started] is current: an event of a server that a stop overtook stops nothing. */
    fun stopRunnerOf(started: Int): Boolean = owner.ifCurrent(started) { runner?.stop(); runner = null }

    /**
     * Stops any runner and captures [mdns] belonging to [started] only while [started] is current and [isRunning].
     * Stops the detached runner after releasing the owner lock; never touches a newer generation's runner or mDNS.
     */
    fun nudgeOf(started: Int, isRunning: () -> Boolean = { true }): Pair<Boolean, M?> {
        var matched = false
        var takenRunner: R? = null
        var targetMdns: M? = null
        owner.ifCurrent(started) {
            if (isRunning()) {
                matched = true
                takenRunner = runner
                runner = null
                targetMdns = mdns
            }
        }
        takenRunner?.let { runCatching { it.stop() } }
        return matched to targetMdns
    }

    /** Captures [bluetooth] only while [started] is current and [isRunning]. Never reads a newer generation's listener. */
    fun bluetoothOf(started: Int, isRunning: () -> Boolean = { true }): Pair<Boolean, B?> {
        var matched = false
        var targetBt: B? = null
        owner.ifCurrent(started) {
            if (isRunning()) {
                matched = true
                targetBt = bluetooth
            }
        }
        return matched to targetBt
    }

    /** Stops [expected] only while [started] is current and [expected] is still the installed runner; never kills a newer bootstrap. */
    fun stopRunnerIf(started: Int, expected: R?): Boolean {
        if (expected == null) return false
        var stopped = false
        owner.ifCurrent(started) {
            if (runner === expected) {
                runner = null
                expected.stop()
                stopped = true
            }
        }
        return stopped
    }

    /** Close only the bootstrap captured at projection admission. Leave a replacement alone. */
    fun handoff(started: Int, expected: R, preserve: () -> Boolean): Boolean {
        var released = false
        owner.ifCurrent(started) {
            if (runner === expected && preserve()) {
                runner = null
                expected.stop()
                released = true
            }
        }
        return released
    }

    /** True while an event of the start [started] may act. */
    fun admits(started: Int): Boolean = owner.isCurrent(started)

    /** What a stop took; closed outside the lock, as closing a server can take a moment. */
    class Retired internal constructor(private val parts: List<Closeable>, private val runner: Runner?) {
        fun close() {
            runner?.let { runCatching { it.stop() } }
            parts.forEach { runCatching { it.close() } }
        }
    }

    /**
     * Ends the current start and takes all it published, in one step. With [onlyIf], only when that start is still the
     * current one: a failed older start then ends nothing of a newer one. [underLock] runs in the same step, for state
     * a new start must find either before or after the stop. Null when nothing was ended.
     */
    fun retire(onlyIf: Int? = null, underLock: () -> Unit = {}): Retired? = owner.retire(onlyIf) {
        val r = runner
        val taken = listOfNotNull<Closeable>(bluetooth, mdns, server)
        runner = null
        bluetooth = null
        mdns = null
        server = null
        moduleIphone = null
        underLock()
        Retired(taken, r)
    }

    /** Like [retire], but only advances the generation and detaches when [predicate] holds under the owner lock. */
    fun retireIf(onlyIf: Int? = null, predicate: () -> Boolean, underLock: () -> Unit = {}): Retired? =
        owner.retireIf(onlyIf, predicate) {
            val r = runner
            val taken = listOfNotNull<Closeable>(bluetooth, mdns, server)
            runner = null
            bluetooth = null
            mdns = null
            server = null
            moduleIphone = null
            underLock()
            Retired(taken, r)
        }
}

/**
 * The Wi-Fi Direct channels of one manager and the framework requests still open on each. A channel that is let go of
 * is closed once its requests are answered, and after [boundMs] in any case, as the framework may never answer. Each is
 * closed once.
 */
internal class P2pChannels<C : Any>(
    private val close: (C) -> Unit,
    /** Runs the action after the delay; returns what cancels it. */
    private val later: (Long, () -> Unit) -> (() -> Unit),
    private val boundMs: Long = BOUND_MS,
    private val failed: (C, Throwable) -> Unit = { _, _ -> },
) {
    /**
     * The state of one channel, kept with the channel itself: a timer holds the state it was made for, so no history of
     * closed channels is needed to close each one once. Weak keys: a channel nobody holds any more, and no request can
     * use, goes with its state. Channels compare by identity (the framework's do not override equals).
     */
    private class State {
        var pending = 0
        var retiring = false
        var closed = false
        var cancel: (() -> Unit)? = null
    }

    private val states = java.util.WeakHashMap<C, State>()

    private fun state(ch: C): State = states.getOrPut(ch) { State() }

    /** A request on [ch] is about to be made. False for a closed channel: nothing may be asked on it any more. */
    @Synchronized fun asked(ch: C): Boolean {
        val s = state(ch)
        if (s.closed) return false
        s.pending++
        return true
    }

    /** A request on [ch] was answered, or failed to be made. */
    fun answered(ch: C) {
        val s = synchronized(this) {
            val s = states[ch] ?: return
            if (s.pending > 0) s.pending--
            s.takeIf { it.pending == 0 && it.retiring && !it.closed }
        } ?: return
        closeNow(ch, s)
    }

    @Synchronized fun pending(ch: C): Boolean = (states[ch]?.pending ?: 0) > 0

    @Synchronized fun isClosed(ch: C): Boolean = states[ch]?.closed == true

    /** Nobody uses [ch] any more: closed at once, or once its requests are answered, at the latest after [boundMs]. */
    fun retire(ch: C) {
        val (s, now) = synchronized(this) {
            val s = state(ch)
            if (s.closed || s.retiring) return
            s.retiring = true
            s to (s.pending == 0)
        }
        if (now) closeNow(ch, s) else {
            val cancel = later(boundMs) { closeNow(ch, s) }
            val cancelNow = synchronized(this) { if (s.closed) true else { s.cancel = cancel; false } }
            if (cancelNow) cancel()
        }
    }

    /** Once per channel. A close that fails is reported, not tried again: the handle may be reused by then. */
    private fun closeNow(ch: C, s: State) {
        val cancel = synchronized(this) {
            if (s.closed) return
            s.closed = true
            s.pending = 0
            s.cancel.also { s.cancel = null }
        }
        cancel?.let { runCatching { it() } }
        try { close(ch) } catch (e: Exception) { failed(ch, e) }
    }

    companion object {
        const val BOUND_MS = 5_000L
    }
}

/** Wakes a waiting start at once, for a new request of the user or a stop. A wake that came before the wait is not missed. */
internal class Kick {
    private val lock = Object()
    private var count = 0L

    fun seen(): Long = synchronized(lock) { count }

    fun kick() = synchronized(lock) {
        count++
        lock.notifyAll()
    }

    /** Wakes waiters to re-check their [wanted] predicate without advancing the external kick counter. */
    fun wakeWaiters() = synchronized(lock) {
        lock.notifyAll()
    }

    /** Waits up to [ms], less when a wake came after [seen] or [wanted] turned false. True when woken. */
    fun await(seen: Long, ms: Long, wanted: () -> Boolean): Boolean = synchronized(lock) {
        val end = System.nanoTime() + ms * 1_000_000
        while (count == seen && wanted()) {
            val left = (end - System.nanoTime()) / 1_000_000
            if (left <= 0) break
            lock.wait(left)
        }
        count != seen
    }
}

/**
 * Admits a start in one step with the look at [running]: a stop, which clears [running] under the same lock as it
 * advances the generation, comes either before (this start is admitted with the new generation) or after (it is
 * stopped). Null when a start already runs.
 */
internal fun StartOwner.admitStart(running: java.util.concurrent.atomic.AtomicBoolean, also: () -> Unit = {}): Int? =
    locked { if (running.compareAndSet(false, true)) generation.get().also { also() } else null }

/**
 * Atomically either admits a new start (returning `(newGen, null)`) or observes the currently running start's
 * generation (returning `(null, existingGen)`), or `(null, null)` if [running] flipped concurrently.
 * Never invokes callbacks that acquire `SessionSlot.lock` inside [onAdmit].
 */
internal fun StartOwner.admitOrCurrent(
    running: java.util.concurrent.atomic.AtomicBoolean,
    onAdmit: () -> Unit = {},
): Pair<Int?, Int?> = locked {
    if (running.compareAndSet(false, true)) {
        onAdmit()
        generation.get() to null
    } else {
        null to if (running.get()) generation.get() else null
    }
}

/**
 * The live CarPlay session, with the start it belongs to. A session is accepted only while its start is current, in
 * one step with that look; it is ended only by an end that names it (its own server's end, a stop of its start, or the
 * user's end of whatever runs). Its teardown runs outside the lock; a newer session waits for it, so an old teardown
 * never closes a newer session's audio, video or gate.
 */
internal class SessionSlot<K : Any, L>(private val waitMs: Long = 5_000) {
    enum class Accept { ACCEPTED, ALREADY, DECLINED, STALE, BUSY }

    private val lock = java.util.concurrent.locks.ReentrantLock()
    private val changed = lock.newCondition()
    private var of: K? = null
    private var live: L? = null
    private var tearingDown = false

    val active: Boolean get() { lock.lock(); try { return of != null } finally { lock.unlock() } }

    /** The key of the live session, or null. */
    val start: K? get() { lock.lock(); try { return of } finally { lock.unlock() } }

    /** Runs [action] only while [key] is the live session, in one step with that look: an event of an ended one changes nothing. */
    fun ifLive(key: K, action: () -> Unit): Boolean {
        lock.lock()
        try { return (of == key).also { if (it) action() } } finally { lock.unlock() }
    }

    fun withLive(key: K, action: (L) -> Unit) = ifLive(key) { live?.let(action) }

    fun isLive(key: K): Boolean { lock.lock(); try { return of == key } finally { lock.unlock() } }

    /**
     * Atomically inspects slot occupancy under [lock].
     * If a session is active, admitting, tearing down, or [alsoBusy] is true, runs [onBusy] under [lock] and
     * returns null. Otherwise runs [onIdle] under [lock] and returns its result.
     */
    fun <R> withIdleOrBusy(
        alsoBusy: () -> Boolean = { false },
        onBusy: () -> Unit = {},
        onIdle: () -> R,
    ): R? {
        lock.lock()
        try {
            if (of != null || tearingDown || alsoBusy()) {
                onBusy()
                return null
            }
            return onIdle()
        } finally {
            lock.unlock()
        }
    }

    /**
     * For the connection [key]. Waits up to [waitMs] while an older session ends; [open] runs in the same step as the
     * last look at [admits], and declines with null. A live session that [joins] says is the same one goes on with
     * [key] as its key: the end of the connection it had then ends nothing. An [open] that throws leaves no session;
     * it gives back what it took itself.
     */
    fun accept(
        key: K,
        admits: () -> Boolean,
        joins: (K) -> Boolean = { false },
        canJoin: ((L) -> Boolean)? = null,
        refresh: ((L) -> L)? = null,
        open: () -> L?,
    ): Accept {
        lock.lock()
        try {
            var left = java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(waitMs)
            while (tearingDown || of.let { it != null && it != key && !joins(it) }) {
                if (!admits()) return Accept.STALE
                if (left <= 0L) return Accept.BUSY
                left = try { changed.awaitNanos(left) } catch (e: InterruptedException) { Thread.currentThread().interrupt(); return Accept.BUSY }
            }
            if (!admits()) return Accept.STALE
            if (of == key) return Accept.ALREADY
            if (of != null) {
                val cur = live
                if (canJoin != null && cur != null && !canJoin(cur)) return Accept.DECLINED
                of = key
                if (refresh != null && cur != null) {
                    live = refresh(cur)
                }
                return Accept.ALREADY
            }
            val opened = open() ?: return Accept.DECLINED
            of = key
            live = opened
            return Accept.ACCEPTED
        } finally {
            lock.unlock()
        }
    }

    /**
     * Ends the live session if [which] names its start. [taken] runs in the same step; [teardown] after it, outside the
     * lock, once. False when no session, or another one, was live.
     */
    fun end(
        which: (K) -> Boolean,
        taken: () -> Unit = {},
        matchesLive: ((L) -> Boolean)? = null,
        afterTeardownLocked: () -> Unit = {},
        teardown: (K, L) -> Unit,
    ): Boolean {
        val (start, ended) = run {
            lock.lock()
            try {
                val o = of ?: return false
                if (!which(o)) return false
                val l = live ?: return false
                if (matchesLive != null && !matchesLive(l)) return false
                of = null
                live = null
                tearingDown = true
                taken()
                o to l
            } finally {
                lock.unlock()
            }
        }
        try {
            @Suppress("UNCHECKED_CAST")
            teardown(start, ended as L)
        } finally {
            lock.lock()
            try {
                tearingDown = false
                afterTeardownLocked()
                changed.signalAll()
            } finally {
                lock.unlock()
            }
        }
        return true
    }
}

/** A wireless session: that of start [start] over control connection [connection] of that start's AirPlay server. */
internal data class SessionKey(val start: Int, val connection: Int)

/**
 * What a wireless session holds of the shared media: the arbiter's flag, the video decoder's key frame hooks and an
 * audio session. [open] takes them in one step: when one fails, what it took is given back and it throws, so no session
 * is left half open and no flag is owed. [close] gives back all of it, each part on its own, also when one fails.
 */
internal class MediaClaim(
    private val gate: com.andrerinas.openheadunit.connection.carplaynative.BoxGate,
    private val video: com.andrerinas.openheadunit.connection.carplaybox.BoxVideoSink,
    private val audio: com.andrerinas.openheadunit.connection.carplaybox.BoxAudioSink,
) {
    /** False when the arbiter refused. */
    fun open(what: String, aaSessionLive: Boolean, keyframe: (String) -> Unit): Boolean {
        if (!gate.begin(what, aaSessionLive)) return false
        try {
            video.hookKeyframeRequests(keyframe)
            audio.open()
        } catch (e: Exception) {
            runCatching { video.unhookKeyframeRequests() }
            runCatching { audio.close() }
            runCatching { gate.end() }
            throw e
        }
        return true
    }

    fun close(reason: String) {
        runCatching { video.unhookKeyframeRequests() }
        runCatching { video.stop(reason) }
        runCatching { audio.close() }
        runCatching { gate.end() }
    }
}

/**
 * The AirPlay events of one start, [start]. Each control connection of its server is a session key of its own: a
 * second connection of the same start carries the session on (re-keyed), and the end of the first one then ends
 * nothing. An event of a connection that does not have the live session changes nothing; the look and the change are
 * one step. [server] is set before the server accepts anything, so a connection never finds another start's server.
 */
internal class SessionListener<L : Any>(
    private val start: Int,
    private val slot: SessionSlot<SessionKey, L>,
    private val admits: () -> Boolean,
    /** Opens the media of a session for [server], in one step with the slot's look; null declines. Throws: nothing held. */
    private val open: (peer: String, server: com.andrerinas.openheadunit.connection.carplaynative.airplay.AirPlayServer?) -> L? = { _, _ -> null },
    private val openWithContext: ((peer: String, connection: Int, controllerId: String?, server: com.andrerinas.openheadunit.connection.carplaynative.airplay.AirPlayServer?) -> L?)? = null,
    private val declined: () -> Unit,
    private val end: (reason: String, which: (SessionKey) -> Boolean) -> Unit,
    private val raise: () -> Unit = {},
    private val size: (Int, Int) -> Unit = { _, _ -> },
    private val streaming: () -> Unit = {},
    private val requestUi: () -> Unit = {},
    private val bootstrap: (L) -> Unit = {},
    private val canJoin: ((peer: String, live: L) -> Boolean)? = null,
    private val canJoinWithContext: ((peer: String, connection: Int, controllerId: String?, live: L) -> Boolean)? = null,
    private val refresh: ((L) -> L)? = null,
    private val pendingOpened: (Int) -> Unit = {},
    private val pendingEnded: (Int) -> Unit = {},
    private val log: (String) -> Unit = {},
) : com.andrerinas.openheadunit.connection.carplaynative.airplay.AirPlayServer.Listener {
    @Volatile var server: com.andrerinas.openheadunit.connection.carplaynative.airplay.AirPlayServer? = null

    private fun key(connection: Int) = SessionKey(start, connection)

    private fun ifLive(connection: Int, what: String, action: () -> Unit) {
        if (!slot.ifLive(key(connection), action)) log("$what of an ended session ignored")
    }

    // Only the numbered events reach a session; the server does not use the plain ones.
    override fun onControlConnectionAccepted(peer: String): Boolean = false
    override fun onControlConnection(peer: String) = Unit
    override fun onVideoSize(width: Int, height: Int) = Unit
    override fun onStreaming() = Unit
    override fun onEnded(reason: String) = Unit
    override fun onEndedBeforeSetup(reason: String) = Unit

    override fun onControlConnectionAccepted(peer: String, connection: Int): Boolean =
        onControlConnectionAccepted(peer, connection, null)

    override fun onControlConnectionAccepted(peer: String, connection: Int, controllerId: String?): Boolean {
        if (!admits()) { log("a connection of a stopped AirPlay server ignored"); return false }
        val mine = server
        val joinGate: ((L) -> Boolean)? = when {
            canJoinWithContext != null -> { live -> canJoinWithContext.invoke(peer, connection, controllerId, live) }
            canJoin != null -> { live -> canJoin.invoke(peer, live) }
            else -> null
        }
        return when (slot.accept(
            key(connection),
            admits,
            joins = { it.start == start },
            canJoin = joinGate,
            refresh = refresh,
        ) {
            if (openWithContext != null) openWithContext.invoke(peer, connection, controllerId, mine)
            else open(peer, mine)
        }) {
            SessionSlot.Accept.ACCEPTED, SessionSlot.Accept.ALREADY -> true
            SessionSlot.Accept.DECLINED -> { log("AirPlay connection from $peer refused (AA active or deferred)"); declined(); false }
            SessionSlot.Accept.STALE -> { log("a connection of a stopped AirPlay server ignored"); false }
            SessionSlot.Accept.BUSY -> { log("AirPlay connection from $peer refused (the session before has not ended yet)"); false }
        }
    }

    override fun onControlConnection(peer: String, connection: Int) {
        // The raise itself goes to the main thread; it is asked for only while this connection has the session, in one
        // step with that look, so that the session the asker reads is this one. [raise] only posts: it never blocks.
        slot.ifLive(key(connection)) { raise() }
    }

    override fun onVideoSize(width: Int, height: Int, connection: Int) = ifLive(connection, "a video size") { size(width, height) }
    override fun onBootstrapComplete(connection: Int) {
        slot.withLive(key(connection), bootstrap)
    }

    override fun onStreaming(connection: Int) = ifLive(connection, "streaming") { streaming() }
    override fun onRequestUi(connection: Int) = ifLive(connection, "a request for the screen") { requestUi() }

    // A newer session, also a newer connection of this start, is not this connection's to end.
    override fun onEnded(reason: String, connection: Int) = end(reason) { it == key(connection) }
    override fun onEndedBeforeSetup(reason: String, connection: Int) = end(reason) { it == key(connection) }
    override fun onPendingConnectionOpened(connection: Int) {
        if (admits()) pendingOpened(connection)
    }
    override fun onPendingConnectionEnded(connection: Int) {
        if (admits()) pendingEnded(connection)
    }
}
