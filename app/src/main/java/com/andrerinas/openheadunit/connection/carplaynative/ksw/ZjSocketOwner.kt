// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.connection.carplaynative.ksw

/**
 * Who may open the Bluetooth module's data socket in this process: one module generation, the Android Auto carrier
 * dialling it itself, or the socket probe. Each takes it before it opens the socket and gives it back once that socket
 * is closed, so two users never have it open at once, whatever their timing. A taker that does not get it opens
 * nothing and tries again later.
 */
object ZjSocketOwner {
    private var holder: Any? = null

    /** True when [who] holds the socket now, also when it held it already. Check and take are one step. */
    fun take(who: Any): Boolean = synchronized(this) {
        if (holder == null || holder === who) { holder = who; true } else false
    }

    /** Gives it back, only if [who] holds it. */
    fun give(who: Any) {
        synchronized(this) { if (holder === who) holder = null }
    }

    fun heldBy(who: Any): Boolean = synchronized(this) { holder === who }

    val held: Boolean get() = synchronized(this) { holder != null }
}
