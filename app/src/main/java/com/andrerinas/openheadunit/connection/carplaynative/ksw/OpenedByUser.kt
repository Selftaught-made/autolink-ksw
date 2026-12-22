// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.connection.carplaynative.ksw

/**
 * A tap on the app's icon that came before the service was ready for it. It is kept for [KEEP_MS] and taken once, so a
 * cold start still asks for the last phone, and an old tap never does.
 */
object OpenedByUser {
    private var at = 0L

    fun note(now: Long) = synchronized(this) { at = now }

    fun take(now: Long): Boolean = synchronized(this) { (at != 0L && now - at in 0..KEEP_MS).also { at = 0L } }

    const val KEEP_MS = 60_000L
}
