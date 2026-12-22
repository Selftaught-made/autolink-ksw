// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.connection.carplaynative.ksw

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** A command that did not go out is tried again, a few times only; what is known about a phone is only what is sure. */
class KswRetryRulesTest {
    @Test
    fun `a contact stop that did not go out is due again, three times at most`() {
        val policy = ContactStopPolicy()
        // Every one fails: each comes again a second later, not at each tick, and three times at most.
        val times = ArrayList<Long>()
        var now = 0L
        while (now < 10_000) {
            if (policy.due(now, iphone = true)) { times += now; policy.notSent(now) }
            now += 100
        }
        assertEquals("the four of its schedule and three again, a second apart at least", listOf(0L, 1_000L, 2_000L, 3_000L, 4_000L, 5_000L, 9_000L), times)
    }

    @Test
    fun `a call release that did not go out comes again a moment later, three times at most`() {
        val policy = CallReleasePolicy()
        assertTrue(policy.begin(0))
        assertTrue(policy.release(5_000, held = false))
        policy.notSent(5_000)
        assertFalse(policy.release(5_500, held = false))
        assertTrue(policy.release(6_000, held = false))
        policy.notSent(6_000)
        assertTrue(policy.release(7_000, held = false))
        policy.notSent(7_000)
        assertTrue(policy.release(8_000, held = false))
        policy.notSent(8_000)
        assertFalse("three times only", policy.release(9_000, held = false))
        policy.end()
        policy.notSent(9_000)
        assertFalse("not after the end", policy.pending)
    }

    @Test
    fun `a call back that could not be sent comes again, twice at most after a drop`() {
        val policy = CallBackPolicy()
        var now = 0L
        fun ask(seconds: Int) = (0 until seconds).mapNotNull { policy.due(now, busy = false, stopped = false, calling = false, onPhone = false).also { now += 1_000 } }
        policy.due(now, busy = true, stopped = false, calling = false, onPhone = false)
        val first = ask(60)
        assertEquals(CallBackPolicy.Call.LAST, first.first())
        policy.notMade()
        assertEquals(CallBackPolicy.Call.LAST, ask(1).single())
        policy.notMade()
        assertEquals(CallBackPolicy.Call.LAST, ask(1).single())
        policy.notMade()
        assertTrue("twice only", ask(1).isEmpty())
    }

    @Test
    fun `the session's phone is the one the module announced for it`() {
        val iphone = "BBBBBBBBBBB2"
        val a = "AAAAAAAAAAA1"
        val b = "CCCCCCCCCCC3"
        assertEquals(b, RecentPhones.inSession(KswSession.ANDROID_AUTO, a, leased = b, iphones = setOf(iphone)))
        assertNull("a stale status: unknown", RecentPhones.inSession(KswSession.ANDROID_AUTO, iphone, null, setOf(iphone)))
        assertNull(RecentPhones.inSession(KswSession.CARPLAY, a, null, setOf(iphone)))
    }

    @Test
    fun `the iPhones kept are bounded`() {
        val known = (1..RecentPhones.MAX_IPHONES).map { "00000000000$it".takeLast(12) }.toSet()
        val last = known.first()
        val kept = RecentPhones.keptIphones(known, "FFFFFFFFFFFF", listOf("AAAAAAAAAAAA", last))
        assertEquals(setOf(last, "FFFFFFFFFFFF"), kept)
        assertEquals(known + "FFFFFFFFFFFF", RecentPhones.keptIphones(known - last, "FFFFFFFFFFFF", emptyList()) + last)
    }
    @Test(timeout = 5_000)
    fun `a stop waits for a command under way, and after it nothing goes out`() {
        val gate = KswGate()
        val inside = java.util.concurrent.CountDownLatch(1)
        val letGo = java.util.concurrent.CountDownLatch(1)
        val sender = Thread { gate.pass { inside.countDown(); letGo.await(); true } }.apply { start() }
        inside.await()
        val stopper = Thread { gate.close() }.apply { start() }
        stopper.join(100)
        assertTrue("the stop waits for the write under way", stopper.isAlive)
        letGo.countDown()
        sender.join(1_000)
        stopper.join(1_000)
        var sent = 0
        assertNull(gate.pass { sent++ })
        assertNull("nor what was still needed", KswGate().also { it.close() }.pass({ true }) { sent++ })
        assertEquals(0, sent)
        assertNull("a call that began just now stops it", KswGate().pass({ false }) { sent++ })
    }

    @Test
    fun `a start the service did not take does not count, a few times, and is not asked for each second`() {
        val down = AndroidAutoDownPolicy()
        assertFalse(down.due(0, up = true, waiting = true))
        assertTrue(down.due(10_000, up = false, waiting = true).let { down.due(20_000, up = false, waiting = true) || it })
        down.notAccepted(20_000)
        assertFalse("not at once", down.due(21_000, up = false, waiting = true))
        assertTrue("after the wait", down.due(20_000 + AndroidAutoDownPolicy.WAIT_MS, up = false, waiting = true))
        val other = OtherPhonePolicy()
        val phone = "AAAAAAAAAAA1"
        var asked = 0
        var now = 0L
        repeat(60) {
            val here = now >= 5_000
            if (other.due(now, stopped = true, may = true, last = "BBBBBBBBBBB2", address = { if (here) phone else null }, onPhone = here)) { asked++; other.notAccepted(now) }
            now += 1_000
        }
        assertEquals("the two tries, and two that were not taken", OtherPhonePolicy.MAX_TRIES + OtherPhonePolicy.MAX_TRIES, asked)
    }
}

class OpenedByUserTest {
    @Test
    fun `a tap on the icon before the service is taken once, and only within a minute`() {
        OpenedByUser.note(1_000)
        assertTrue(OpenedByUser.take(30_000))
        assertFalse("once only", OpenedByUser.take(30_001))
        OpenedByUser.note(1_000)
        assertFalse("too old", OpenedByUser.take(61_001))
    }
}

class ZjSplitTest {
    @Test
    fun `an announcement cut by a quiet read is still understood`() {
        val parser = ZjIndicationParser()
        assertTrue(parser.feed("IS100123".toByteArray()).isEmpty())
        assertTrue("its rest may still come", parser.quiet().isEmpty())
        parser.feed("456789AB".toByteArray())
        val got = parser.quiet().single() as ZjIndication.Connected
        assertTrue(got.carPlay)
        assertEquals("01:23:45:67:89:AB", got.address)
    }

}
