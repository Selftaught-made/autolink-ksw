// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.connection.carplaynative.ksw

import com.andrerinas.openheadunit.app.BootLoopPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** This unit sends two boot broadcasts per start; together they are one start. */
class BootStrikeTest {
    private fun start(strikes: Int, boot: Int?, counted: Int?) = BootLoopPolicy.strikesAfterStart(strikes, boot, counted)

    @Test fun twoBroadcastsOfOneStartCountOnce() {
        val first = start(0, boot = 7, counted = 6)
        assertEquals(1, first)
        assertEquals(1, start(first, boot = 7, counted = 7))
    }

    @Test fun oneShortStartDoesNotPauseTheNext() {
        val short = start(start(0, 7, null), 7, 7)
        assertFalse(BootLoopPolicy.shouldPauseWireless(start(short, 8, 7)))
    }

    @Test fun threeStartsInARowStillPause() {
        var strikes = 0
        for (boot in 1..3) { strikes = start(strikes, boot, boot - 1); strikes = start(strikes, boot, boot) }
        assertTrue(BootLoopPolicy.shouldPauseWireless(strikes))
    }

    @Test fun aClearedCountStaysClearedWithinTheSameStart() = assertEquals(0, start(0, boot = 7, counted = 7))

    @Test fun withoutABootNumberEveryBroadcastCounts() = assertEquals(2, start(1, boot = null, counted = null))
}
