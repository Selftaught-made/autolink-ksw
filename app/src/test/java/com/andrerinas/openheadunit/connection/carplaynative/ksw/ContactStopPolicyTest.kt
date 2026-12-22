// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.connection.carplaynative.ksw

import org.junit.Assert.assertEquals
import org.junit.Test

class ContactStopPolicyTest {
    private val policy = ContactStopPolicy()
    private fun sent(from: Long, to: Long, iphone: Boolean) = (from..to step 50L).filter { policy.due(it, iphone) }

    @Test
    fun `the copy is stopped at once and a few times more, well before its end`() {
        assertEquals(listOf(1_000L, 3_000L, 6_000L, 10_000L), sent(1_000, 200_000, iphone = true))
    }

    @Test
    fun `nothing is sent without an iPhone`() {
        assertEquals(emptyList<Long>(), sent(0, 60_000, iphone = false))
    }

    @Test
    fun `an iPhone that connects again is treated anew`() {
        sent(0, 3_000, iphone = true)
        assertEquals(emptyList<Long>(), sent(3_050, 10_000, iphone = false))
        assertEquals(listOf(20_000L, 22_000L, 25_000L, 29_000L), sent(20_000, 60_000, iphone = true))
    }
}
