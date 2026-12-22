// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.connection.carplaynative.ksw

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StartSessionRepeatTest {

    @Test
    fun `nothing is repeated before the iPhone was told once`() {
        assertFalse(StartSessionRepeat().due(1_000_000, connected = false))
    }

    @Test
    fun `it is told again every interval, a limited number of times`() {
        val r = StartSessionRepeat()
        r.told(1_000)
        assertFalse(r.due(1_000 + StartSessionRepeat.INTERVAL_MS - 1, connected = false))
        val times = (1_000L..200_000L step 250).filter { r.due(it, connected = false) }
        assertEquals(StartSessionRepeat.MAX_REPEATS, times.size)
        assertEquals(1_000 + StartSessionRepeat.INTERVAL_MS, times.first())
        assertTrue(times.zipWithNext().all { (a, b) -> b - a == StartSessionRepeat.INTERVAL_MS })
    }

    @Test
    fun `a connected iPhone is left alone, also after that connection`() {
        val r = StartSessionRepeat()
        r.told(0)
        assertFalse(r.due(5_000, connected = true))
        assertFalse(r.due(10_000, connected = false))
    }
}
