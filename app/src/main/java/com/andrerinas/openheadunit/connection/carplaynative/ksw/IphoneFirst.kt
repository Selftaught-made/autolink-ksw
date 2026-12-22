// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.connection.carplaynative.ksw

import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Runs an Android Auto exchange that may be a guess, and ends it as soon as [iphoneTook] says that an iPhone has its
 * socket. Left alone it would notice only at its next write, seconds later, and until then CarPlay is refused because
 * a connection attempt is still in flight.
 */
object IphoneFirst {
    const val LOOK_MS = 50L

    /** True when an iPhone ended the exchange. A failure of [exchange] is passed on. */
    suspend fun serve(iphoneTook: () -> Boolean, exchange: suspend () -> Unit): Boolean = coroutineScope {
        var took = false
        val running = launch { exchange() }
        val watch = launch {
            while (!iphoneTook()) delay(LOOK_MS)
            took = true
            running.cancel()
        }
        running.join()
        watch.cancel()
        took
    }
}
