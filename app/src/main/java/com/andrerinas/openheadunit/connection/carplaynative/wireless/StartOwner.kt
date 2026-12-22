package com.andrerinas.openheadunit.connection.carplaynative.wireless

import java.util.concurrent.atomic.AtomicInteger

/**
 * The starts and stops of one manager. A stop advances [generation]; a start publishes what it made only while no stop
 * came after it began, and in one step with that look, so a stop never misses a part that a start is just publishing.
 */
internal class StartOwner(val generation: AtomicInteger = AtomicInteger()) {
    private val lock = Any()

    fun stop(): Int = synchronized(lock) { generation.incrementAndGet() }

    fun isCurrent(started: Int): Boolean = generation.get() == started

    /** Runs [action] while [started] is current, in one step with that look; false when it was not. */
    fun ifCurrent(started: Int, action: () -> Unit): Boolean = synchronized(lock) {
        (generation.get() == started).also { if (it) action() }
    }

    /** Runs [action] while [started] is current and returns its result, or null when [started] is no longer current. */
    fun <T> ifCurrentOrNull(started: Int, action: () -> T): T? = synchronized(lock) {
        if (generation.get() == started) action() else null
    }

    /** Runs [action] under the lock of every commit and stop. */
    fun <T> locked(action: () -> T): T = synchronized(lock) { action() }

    /** Ends the current start, with [onlyIf] only when that one is still current; [detach] runs in the same step. Null: nothing ended. */
    fun <T : Any> retire(onlyIf: Int?, detach: () -> T): T? = synchronized(lock) {
        if (onlyIf != null && generation.get() != onlyIf) null else {
            generation.incrementAndGet()
            detach()
        }
    }

    /** Ends the current start only when [onlyIf] matches and [predicate] holds under the lock; [detach] runs in the same step. */
    fun <T : Any> retireIf(onlyIf: Int?, predicate: () -> Boolean, detach: () -> T): T? = synchronized(lock) {
        if (onlyIf != null && generation.get() != onlyIf) return null
        if (!predicate()) return null
        generation.incrementAndGet()
        detach()
    }

    /** Publishes [value] if the start of [started] is still current; false means the caller closes it. */
    fun <T> commit(started: Int, value: T, publish: (T) -> Unit): Boolean = synchronized(lock) {
        (generation.get() == started).also { if (it) publish(value) }
    }
}
