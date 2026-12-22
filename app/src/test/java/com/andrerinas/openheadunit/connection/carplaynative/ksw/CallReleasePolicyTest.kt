// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.connection.carplaynative.ksw

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CallReleasePolicyTest {
    private val policy = CallReleasePolicy()

    @Test
    fun `a real return advances only the repeat without adding another release`() {
        policy.begin(0)
        assertTrue(policy.release(5_000, false))
        policy.handsFreeBack(9_650)
        policy.handsFreeBack(9_950)
        assertFalse(policy.release(12_649, false))
        assertTrue(policy.release(12_650, false))
        assertFalse(policy.pending)
        assertEquals(emptyList<Long>(), sent(13_000, 30_000))
    }

    @Test
    fun `a late notification never postpones the repeat and a held call takes precedence`() {
        policy.begin(0)
        assertTrue(policy.release(5_000, false))
        policy.handsFreeBack(19_500)
        assertTrue(policy.release(20_000, false))
        policy.handsFreeBack(21_000)
        assertFalse(policy.release(24_000, true))
        assertTrue(policy.release(25_000, false))
    }

    @Test
    fun `ten thousand synthetic startup and reconnect sequences preserve deadlines and limits`() {
        val random = kotlin.random.Random(31031)
        repeat(10_000) { index ->
            val p = CallReleasePolicy()
            val first = random.nextLong(5_000, 10_000)
            p.begin(0)
            p.handsFreeBack(random.nextLong(0, 5_000))
            assertFalse(p.release(4_999, false))
            assertTrue(p.release(first, false))
            val back = first + random.nextLong(1, 15_000)
            val due = minOf(back + 3_000, first + 15_000)
            p.handsFreeBack(back)
            p.handsFreeBack(back + random.nextLong(0, due - back))
            assertFalse(p.release(due - 1, false))
            assertFalse(p.release(due, true))
            assertTrue("sequence $index", p.release(due + 1, false))
            assertFalse(p.pending)
            repeat(5) { n ->
                val at = due + 5_000L * (n + 1)
                p.handsFreeBack(at)
                assertEquals(n < 3, p.release(at + 3_000, false))
            }
            p.end()
            p.handsFreeBack(400_000)
            assertFalse(p.release(500_000, false))
        }
    }

    private fun sent(from: Long, to: Long, held: (Long) -> Boolean = { false }) =
        (from..to step CallReleasePolicy.TICK_MS).filter { policy.release(it, held(it)) }

    @Test
    fun `the calls go after the session started and once more, never before`() {
        assertEquals(emptyList<Long>(), sent(0, 20_000))
        assertTrue(policy.begin(0))
        assertFalse(policy.begin(3_000))
        assertEquals(listOf(5_000L, 20_000L), sent(0, 300_000))
        assertFalse(policy.pending)
    }

    @Test
    fun `a call on this unit or an iPhone on the module is waited out`() {
        policy.begin(0)
        assertEquals(listOf(40_000L, 55_000L), sent(0, 300_000) { it < 40_000 })
    }

    @Test
    fun `a phone that connects its calls again loses them again, within a limit`() {
        policy.begin(0)
        sent(0, 30_000)
        for (n in 1..3) {
            policy.phoneBack(n * 100_000L)
            assertEquals(listOf(n * 100_000L + 3_000), sent(n * 100_000L, n * 100_000L + 50_000))
        }
        policy.phoneBack(400_000)
        assertEquals(emptyList<Long>(), sent(400_000, 450_000))
    }

    @Test
    fun `nothing is sent after the session, and the next session starts anew`() {
        policy.begin(0)
        policy.end()
        policy.phoneBack(1_000)
        assertEquals(emptyList<Long>(), sent(0, 60_000))
        policy.begin(100_000)
        assertEquals(listOf(105_000L, 120_000L), sent(100_000, 160_000))
    }

    @Test
    fun `0_26 a phone whose calls the unit connects again loses them again, as in the car test of 0_25`() {
        policy.begin(0)
        assertEquals(listOf(5_000L, 20_000L), sent(0, 60_000))
        // The OnePlus came back 134 s after it was let go, with no announcement on the module.
        policy.handsFreeBack(154_000)
        assertEquals(listOf(157_000L), sent(150_000, 200_000))
        // And again two minutes later: let go again.
        policy.handsFreeBack(280_000)
        assertEquals(listOf(283_000L), sent(200_000, 330_000))
    }

    @Test
    fun `0_26 a phone that keeps connecting its calls is let go three times in five minutes, never in a loop`() {
        policy.begin(0)
        sent(0, 30_000)
        val went = mutableListOf<Long>()
        for (at in 40_000L..330_000L step 10_000L) {
            policy.handsFreeBack(at)
            went += sent(at, at + 9_000)
        }
        assertEquals(listOf(43_000L, 53_000L, 63_000L), went.filter { it < 340_000 })
        policy.handsFreeBack(340_000)
        assertEquals("a new five minutes", listOf(343_000L), sent(340_000, 350_000))
    }

    @Test
    fun `0_26 a hands-free return outside a session, or while a let-go is due, adds nothing`() {
        policy.handsFreeBack(1_000)
        assertEquals(emptyList<Long>(), sent(0, 30_000))
        policy.begin(100_000)
        policy.handsFreeBack(101_000)
        assertEquals(listOf(105_000L, 120_000L), sent(100_000, 160_000))
        policy.end()
        policy.handsFreeBack(200_000)
        assertEquals(emptyList<Long>(), sent(200_000, 260_000))
    }

    @Test
    fun `0_26 hands-free returns do not use up the module's own limit, nor it theirs`() {
        policy.begin(0)
        sent(0, 30_000)
        for (n in 1..3) {
            policy.phoneBack(n * 100_000L)
            sent(n * 100_000L, n * 100_000L + 50_000)
        }
        policy.handsFreeBack(400_000)
        assertEquals(listOf(403_000L), sent(400_000, 450_000))
    }

    @Test
    fun `only the session's exact phone is confirmed even for a matching phone type`() {
        assertEquals(CallReleasePolicy.Link.SESSION_PHONE, CallReleasePolicy.link("021122334455", "021122334455"))
        assertEquals(CallReleasePolicy.Link.OTHER_PHONE, CallReleasePolicy.link("021122334466", "021122334455"))
        // A known own phone decides, whatever the kinds.
        assertEquals(CallReleasePolicy.Link.OTHER_PHONE, CallReleasePolicy.link("021122334466", "021122334455", linkedIsIphone = true, carPlay = true))
        assertEquals(CallReleasePolicy.Link.UNKNOWN, CallReleasePolicy.link(null, "021122334455"))
        assertEquals(CallReleasePolicy.Link.UNKNOWN, CallReleasePolicy.link(null, null))
        // 0.29: no own phone known.
        assertEquals(CallReleasePolicy.Link.UNKNOWN, CallReleasePolicy.link("021122334455", null, linkedIsIphone = false, carPlay = false))
        assertEquals(CallReleasePolicy.Link.UNKNOWN, CallReleasePolicy.link("021122334455", null, linkedIsIphone = true, carPlay = true))
        assertEquals(CallReleasePolicy.Link.OTHER_PHONE, CallReleasePolicy.link("021122334455", null, linkedIsIphone = true, carPlay = false))
        assertEquals(CallReleasePolicy.Link.OTHER_PHONE, CallReleasePolicy.link("021122334455", null, linkedIsIphone = false, carPlay = true))
    }
}
