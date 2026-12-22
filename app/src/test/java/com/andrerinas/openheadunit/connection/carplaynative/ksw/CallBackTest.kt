// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.connection.carplaynative.ksw

import com.andrerinas.openheadunit.connection.carplaynative.ksw.CallBackPolicy.Call
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CallBackTest {
    private class State(
        val busy: Boolean = false, val stopped: Boolean = false, val calling: Boolean = false, val onPhone: Boolean = false,
        val arriving: Boolean = false,
    )

    private val policy = CallBackPolicy()
    private var now = 0L

    /** Asks every second for [seconds], and returns the calls with the second they came at. */
    private fun run(seconds: Int, state: State): List<Pair<Int, Call>> = (0 until seconds).mapNotNull { s ->
        policy.due(now, state.busy, state.stopped, state.calling, state.onPhone, state.arriving).also { now += 1_000 }?.let { s to it }
    }

    @Test fun afterASessionOnlyTheLastPhoneIsCalledAndThenNobody() {
        run(60, State(busy = true))
        assertEquals(
            listOf(15, 40, 80).map { it to Call.LAST },
            run(1_000, State()),
        )
    }

    @Test fun asTheUnitStartsItsOwnCallComesFirst() = assertEquals(45 to Call.LAST, run(60, State()).first())

    /** The command crashes the unit's Bluetooth while that is still starting, whatever happened before. */
    @Test fun nobodyIsCalledWhileTheUnitStarts() {
        run(2, State(stopped = true))
        run(3, State(busy = true))
        assertTrue(run(35, State()).isEmpty())
        assertEquals(Call.LAST, run(30, State()).single().second)
    }

    @Test fun nobodyIsCalledInASession() = assertTrue(run(1_000, State(busy = true)).isEmpty())

    @Test fun nobodyIsCalledAfterTheUserStopped() {
        run(60, State(busy = true))
        assertTrue(run(1_000, State(stopped = true)).isEmpty())
    }

    @Test fun aPhoneCallIsNotDisturbed() {
        run(60, State(busy = true))
        assertTrue(run(1_000, State(calling = true, onPhone = true)).isEmpty())
    }

    @Test fun aConnectedPhoneIsLeftAloneWhileItStarts() {
        run(60, State(busy = true))
        assertTrue(run(40, State(onPhone = true)).isEmpty())
    }

    @Test fun aPhoneThatStaysWithoutASessionIsReconnectedOnce() =
        assertEquals(listOf(40 to Call.CONNECTED), run(1_000, State(onPhone = true)))

    @Test fun theNextSessionStartsTheCallsAnew() {
        run(60, State(busy = true))
        run(1_000, State())
        run(60, State(busy = true))
        assertEquals(15 to Call.LAST, run(20, State()).single())
    }

    @Test fun openingTheAppStartsTheCallsAnewAndSooner() {
        run(60, State(busy = true))
        run(1_000, State())
        policy.anew()
        assertEquals(listOf(5), run(1_000, State()).map { it.first })
    }

    @Test fun askingAgainAndAgainDoesNotPileUpCalls() {
        run(60, State(busy = true))
        val at = ArrayList<Long>()
        repeat(60) {
            policy.anew()
            repeat(7) { policy.due(now, false, false, false, false)?.let { at += now }; now += 1_000 }
        }
        assertTrue(at.size > 5)
        assertTrue(at.zipWithNext().all { (a, b) -> b - a >= CallBackPolicy.GAP_MS })
    }

    @Test fun nobodyIsCalledAroundARestartOfTheUnitsBluetooth() {
        run(60, State(busy = true))
        run(10, State())
        policy.restarted(now)
        assertEquals(35 to Call.LAST, run(40, State()).single())
    }

    /** 0.15 called once a second for every call it had missed. */
    @Test fun callsThatCouldNotBeMadeAreLeftOut() {
        run(60, State(busy = true))
        run(200, State(calling = true))
        assertEquals(listOf(0, 100), run(1_000, State()).map { it.first })
    }

    @Test fun aPhoneOnItsWayInIsNotDisturbed() {
        run(60, State(busy = true))
        run(10, State())
        assertTrue(run(29, State(arriving = true)).isEmpty())
        run(30, State(busy = true))
    }

    @Test fun aPhoneThatNeverArrivesDoesNotHoldTheCallsForGood() {
        run(60, State(busy = true))
        assertEquals(30 to Call.LAST, run(60, State(arriving = true)).first())
    }

    /** Both phones come and go for minutes; whatever happens, two calls are never close together. */
    @Test fun callsAreNeverCloseTogether() {
        val random = java.util.Random(16)
        val at = ArrayList<Long>()
        repeat(3_000) {
            val s = State(random.nextInt(6) == 0, random.nextInt(8) == 0, random.nextInt(8) == 0, random.nextInt(3) == 0, random.nextInt(5) == 0)
            if (random.nextInt(10) == 0) policy.anew()
            if (random.nextInt(20) == 0) policy.restarted(now)
            repeat(1 + random.nextInt(70)) {
                policy.due(now, s.busy, s.stopped, s.calling, s.onPhone, s.arriving)?.let {
                    assertTrue(!s.busy && !s.stopped && !s.calling)
                    at += now
                }
                now += 1_000
            }
        }
        assertTrue(at.size > 100)
        assertTrue(at.zipWithNext().all { (a, b) -> b - a >= CallBackPolicy.GAP_MS })
    }

    /** A phone that stayed without a session and then left is a new drop, but reconnecting it does not go round. */
    @Test fun aPhoneThatStayedAndLeftIsCalledAgain() {
        run(60, State(busy = true))
        assertEquals(1, run(400, State(onPhone = true)).size)
        assertEquals(15 to Call.LAST, run(20, State()).single())
        assertTrue(run(300, State(onPhone = true)).isEmpty())
    }

    @Test fun openingTheAppAfterAStopCallsTheLastPhone() {
        run(60, State(busy = true))
        run(120, State(stopped = true))
        policy.anew()
        assertEquals(5 to Call.LAST, run(10, State()).single())
    }

    /** 0.30 (I-2): the 2026-12-17 hang. The unit's chip kept a connect pending; this app hears nothing of it. */
    @Test fun aStuckUnitGetsThreeCallsAndThenRestUntilAPhoneConnects() {
        run(60, State(busy = true))
        assertEquals(3, run(1_000, State()).size)
        assertTrue(policy.holding)
        assertTrue(run(2_000, State()).isEmpty())
        // A phone comes in by itself: the calls are free again, and the next drop is called as before.
        run(60, State(onPhone = true))
        assertTrue(!policy.holding)
        run(60, State(busy = true))
        assertEquals(listOf(15, 40, 80), run(1_000, State()).map { it.first })
    }

    @Test fun aSessionEndsTheRest() {
        run(60, State(busy = true))
        run(1_000, State())
        run(5, State(busy = true))
        assertTrue(!policy.holding)
        assertEquals(15 to Call.LAST, run(20, State()).single())
    }

    /** Opening the app over and over into a stuck unit: one call each time, never a new row of three. */
    @Test fun eachAskGivesOneMoreCallWhileTheUnitIsStuck() {
        run(60, State(busy = true))
        run(1_000, State())
        repeat(4) {
            policy.anew()
            assertEquals(1, run(200, State()).size)
            assertTrue(policy.holding)
        }
    }

    /** A call that never went out (the line did not open) was not left unanswered. */
    @Test fun aCallNotMadeDoesNotCountTowardsTheRest() {
        run(60, State(busy = true))
        assertEquals(15 to Call.LAST, run(20, State()).single())
        policy.notMade()
        // It comes again, as before 0.30, and three calls that went out still fit before the rest.
        assertEquals(3, run(1_000, State()).size)
        assertTrue(policy.holding)
    }

    /** The rest does not hold back a phone that stays on Bluetooth without a session: it is there, so it answered. */
    @Test fun theRestNeverBlocksAConnectedPhone() {
        run(60, State(busy = true))
        run(1_000, State())
        assertEquals(listOf(40 to Call.CONNECTED), run(1_000, State(onPhone = true)))
    }

    @Test fun theTwoLatestPhonesAreKept() {
        val a = "AAAAAAAAAAA1"
        val b = "BBBBBBBBBBB2"
        val c = "CCCCCCCCCCC3"
        assertEquals(listOf(b, a), RecentPhones.used(listOf(a), b))
        assertEquals(listOf(a, b), RecentPhones.used(listOf(b, a), a))
        assertEquals(listOf(c, b), RecentPhones.used(listOf(b, a), c))
        assertEquals(listOf(b, a), RecentPhones.parse(RecentPhones.format(listOf(b, a))))
        assertTrue(RecentPhones.parse(null).isEmpty())
    }

    @Test fun theSessionsPhoneIsTheRightOneAfterAQuickSwap() {
        val mine = "AAAAAAAAAAA1"
        val iphone = "BBBBBBBBBBB2"
        val known = listOf(iphone, mine)
        fun phone(s: KswSession, status: String?, leased: String? = null) = RecentPhones.inSession(s, status, leased, setOf(iphone))
        assertEquals(mine, phone(KswSession.ANDROID_AUTO, mine))
        assertEquals("the lease names the phone, whatever the status says", mine, phone(KswSession.ANDROID_AUTO, iphone, leased = mine))
        assertNull("the status still names the iPhone: not known yet, never guessed", phone(KswSession.ANDROID_AUTO, iphone))
        assertEquals("the status still names the Android phone", iphone, phone(KswSession.CARPLAY, mine, leased = iphone))
        assertNull("no lease for an iPhone: the status is no proof", phone(KswSession.CARPLAY, iphone))
        assertNull(phone(KswSession.ANDROID_AUTO, null))
    }

    @Test fun onlyAnAddressIsTaken() {
        assertEquals("AABBCCDDEE01", RecentPhones.address("aa:bb:cc:dd:ee:01"))
        assertNull(RecentPhones.address("000000000000"))
        assertNull(RecentPhones.address(""))
        assertNull(RecentPhones.address(null))
        assertNull(RecentPhones.address("AABBCCDDEE01\r\nAT"))
    }

    @Test fun aStrangersPhoneIsNotReconnected() {
        val a = "AAAAAAAAAAA1"
        assertEquals(a, RecentPhones.target(Call.CONNECTED, listOf(a), a))
        assertNull(RecentPhones.target(Call.CONNECTED, listOf(a), "BBBBBBBBBBB2"))
        assertNull(RecentPhones.target(Call.LAST, emptyList(), null))
    }

    private fun stopped(
        searchCancelled: Boolean = false, forOtherPhone: Boolean = false, askedFor: Boolean = false, lastWasCarPlay: Boolean? = false,
        exited: Boolean = false, endedByHand: Boolean = false, phoneExited: Boolean = false, carPlayStopped: Boolean = false,
    ) = KswStop.byUser(searchCancelled, forOtherPhone, askedFor, lastWasCarPlay, exited, endedByHand, phoneExited, carPlayStopped)

    @Test fun eachWayToEndASessionIsAStop() {
        assertFalse("the connection dropped", stopped())
        assertTrue(stopped(exited = true))
        assertTrue("End session, stay ready", stopped(endedByHand = true))
        assertTrue(stopped(phoneExited = true))
        assertTrue(stopped(lastWasCarPlay = true, carPlayStopped = true))
        assertTrue(stopped(searchCancelled = true, askedFor = true))
        assertTrue(stopped(forOtherPhone = true))
    }

    @Test fun onlyTheStopOfWhatRanLastCounts() {
        assertFalse(stopped(lastWasCarPlay = true, exited = true, endedByHand = true, phoneExited = true))
        assertFalse(stopped(lastWasCarPlay = false, carPlayStopped = true))
        assertTrue(stopped(lastWasCarPlay = null, carPlayStopped = true))
        assertTrue(stopped(lastWasCarPlay = null, endedByHand = true))
        assertFalse("the user opened the app since", stopped(askedFor = true, exited = true, endedByHand = true, phoneExited = true))
    }

    @Test fun theOtherPhoneIsNeverCalled() {
        val last = "AAAAAAAAAAA1"
        val other = "BBBBBBBBBBB2"
        assertEquals(last, RecentPhones.target(Call.LAST, listOf(last, other), other))
    }

    @Test
    fun `R4-14 deferred work runs only for the helper that asked, and a swap between two phones of one kind is a new session`() {
        val helper = Any()
        assertTrue(KswDeferred.stillAsked(false, helper, helper))
        assertFalse("the setting was turned off and on: another helper", KswDeferred.stillAsked(false, helper, Any()))
        assertFalse("closed", KswDeferred.stillAsked(false, helper, null))
        assertFalse("the service ends", KswDeferred.stillAsked(true, helper, helper))
        assertFalse("asked by no helper", KswDeferred.stillAsked(false, null, null))
        assertFalse(KswDeferred.newSession("cp", "cp", "A", "A"))
        assertTrue("same kind, the lease went to another iPhone", KswDeferred.newSession("cp", "cp", "A", "B"))
        assertFalse("the lease not known yet is no swap", KswDeferred.newSession("cp", "cp", null, "B"))
        assertTrue("another kind", KswDeferred.newSession("cp", "aa", "A", "A"))
        assertTrue(KswDeferred.newSession(null, "aa", null, null))
        assertFalse(KswDeferred.newSession<String>(null, null, null, null))
    }

    @Test
    fun `warm launch after unit boot uptime exceeds START_MS calls in SOON_MS instead of waiting another 40s`() {
        val warm = CallBackPolicy()
        var t = 120_000L
        var firedAt: Long? = null
        for (i in 0 until 15) {
            val call = warm.due(t, busy = false, stopped = false, calling = false, onPhone = false)
            if (call != null) {
                firedAt = t
                assertEquals(Call.LAST, call)
                break
            }
            t += 1_000L
        }
        assertEquals("expected call after SOON_MS (5s), not START_MS+SOON_MS (45s)", 125_000L, firedAt)
    }
}
