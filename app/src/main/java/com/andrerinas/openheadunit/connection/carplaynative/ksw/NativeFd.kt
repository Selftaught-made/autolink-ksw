// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.connection.carplaynative.ksw

/**
 * One native descriptor. It is closed once only, and only when no call uses it any more: a number that was closed may
 * already belong to another file, so it is never used after [close]. A call under way finishes first; the module's reads
 * wait at most their poll time, and the chip's calls are short.
 */
internal class NativeFd(private val fd: Int, private val closeFd: (Int) -> Unit) {
    private var users = 0
    private var closed = false
    private var released = false

    /** [op] with the descriptor, or null once [close] was called. */
    fun <T> use(op: (Int) -> T): T? {
        synchronized(this) {
            if (closed) return null
            users++
        }
        try {
            return op(fd)
        } finally {
            leave(-1)
        }
    }

    fun close() {
        synchronized(this) {
            if (closed) return
            closed = true
        }
        leave(0)
    }

    private fun leave(change: Int) {
        val last = synchronized(this) {
            users += change
            (closed && users == 0 && !released).also { if (it) released = true }
        }
        if (last) closeFd(fd)
    }
}
