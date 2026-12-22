// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.connection.carplaynative.ksw

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KswRetryTest {
    private var slept = 0L
    private var tries = 0

    private fun first(answersAt: Int, wanted: () -> Boolean = { true }, again: Boolean = true): String? =
        KswRetry.first(wanted, { again }, { slept += it }) { if (++tries == answersAt) "chip" else null }

    @Test
    fun `an answer at once costs no wait`() {
        assertEquals("chip", first(1))
        assertEquals(0L, slept)
    }

    @Test
    fun `a unit that is still starting is asked again`() {
        assertEquals("chip", first(3))
        assertEquals(KswRetry.WAITS_MS[0] + KswRetry.WAITS_MS[1], slept)
    }

    @Test
    fun `it gives up after the last wait`() {
        assertNull(first(99))
        assertEquals(KswRetry.WAITS_MS.size + 1, tries)
        assertEquals(KswRetry.WAITS_MS.sum(), slept)
    }

    @Test
    fun `a failure that only a restart ends is not repeated`() {
        assertNull(first(2, again = false))
        assertEquals(1, tries)
        for (r in KswRootResult.values()) {
            val passes = r in setOf(KswRootResult.ADB_UNAVAILABLE, KswRootResult.SU_UNAVAILABLE, KswRootResult.FIREWALL_FAILED, KswRootResult.CHOWN_FAILED)
            if (passes) assertTrue(r.name, r.mayPass) else assertFalse(r.name, r.mayPass)
        }
    }

    @Test
    fun `stopping CarPlay ends the wait at once`() {
        assertNull(first(2, wanted = { slept < 1_000 }))
        assertEquals(1, tries)
        assertEquals(1_000L, slept)
    }

    @Test
    fun `nothing is tried once nobody wants it any more`() {
        assertNull(first(1, wanted = { false }))
        assertEquals(0, tries)
    }
}
