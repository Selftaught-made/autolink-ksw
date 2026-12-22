// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.connection.carplaynative.ksw

/**
 * When to tell the iPhone again to start CarPlay. It tries the head unit's address right when it is told and again when
 * it joins the Wi-Fi, but not later: an iPhone that needs a second or more to get its own address there misses both, and
 * stays on the Wi-Fi without CarPlay until its Bluetooth connects anew. One thread uses this.
 */
internal class StartSessionRepeat {
    private var lastAt = 0L
    private var left = 0

    /** The iPhone was told in answer to one of its messages. */
    fun told(now: Long) {
        lastAt = now
        left = MAX_REPEATS
    }

    /** True when it has to be told again now; that counts as done. */
    fun due(now: Long, connected: Boolean): Boolean {
        if (connected) left = 0
        if (left == 0 || now - lastAt < INTERVAL_MS) return false
        left--
        lastAt = now
        return true
    }

    companion object {
        const val INTERVAL_MS = 2_000L
        const val MAX_REPEATS = 15
    }
}
