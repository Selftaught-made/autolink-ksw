// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.connection.carplaynative.ksw

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OtherPhoneTest {
    private val mine = "AAAAAAAAAAA1"
    private val iphone = "BBBBBBBBBBB2"
    private var now = 0L

    private val policy = OtherPhonePolicy()

    /** Asks every second, and returns the seconds it said yes at. */
    private fun run(seconds: Int, stopped: Boolean = true, may: Boolean = true, last: String? = iphone, address: String? = mine, onPhone: Boolean = true): List<Int> =
        (0 until seconds).filter { policy.due(now, stopped, may, last, { address }, onPhone).also { now += 1_000 } }

    /** 16 December, 17:41: CarPlay was stopped, the Android phone connected 9 s later and nobody answered it for 38 s. */
    @Test fun anotherPhoneAfterAStopIsAnsweredAndOnceMoreIfItStillWaits() {
        assertTrue(run(9, address = iphone, onPhone = false).isEmpty())
        assertEquals(listOf(4, 34), run(600))
    }

    @Test fun theStoppedPhoneStaysStopped() {
        assertTrue(run(60, address = iphone).isEmpty())
        assertTrue(run(60, address = iphone, onPhone = false).isEmpty())
        assertTrue(run(60, address = iphone).isEmpty())
    }

    /** A search that was stopped with the X must not start again for the phone that is here already. */
    @Test fun aPhoneThatWasHereAtTheStopIsNotNew() = assertTrue(run(600).isEmpty())

    @Test fun aPhoneThatOnlyPassesIsNotAnswered() {
        run(3, address = iphone)
        assertTrue(run(3).isEmpty())
        assertTrue(run(5, onPhone = false).isEmpty())
        assertTrue(run(3).isEmpty())
    }

    @Test fun nothingStartsWhileItMayNot() {
        run(3, address = iphone)
        assertTrue(run(60, may = false).isEmpty())
        assertEquals(listOf(4, 34), run(60))
    }

    @Test fun nothingHappensWithoutAStop() = assertTrue(run(600, stopped = false).isEmpty())

    @Test fun eachStopBeginsAnew() {
        run(3, address = iphone)
        assertEquals("and once more 30 s later", 2, run(60).size)
        run(10, stopped = false)
        run(3, last = mine, address = mine)
        assertTrue(run(60, last = mine, address = mine).isEmpty())
    }

    @Test fun androidAutoComesBackOnceWhenNobodyStoppedIt() {
        val down = AndroidAutoDownPolicy()
        fun ask(seconds: Int, up: Boolean, waiting: Boolean) = (0 until seconds).filter { down.due(now, up, waiting).also { now += 1_000 } }
        assertTrue("the app's own start comes first", ask(60, up = false, waiting = true).isEmpty())
        assertTrue(ask(60, up = true, waiting = true).isEmpty())
        assertTrue("stopped, or the settings are open", ask(60, up = false, waiting = false).isEmpty())
        assertEquals("a start that did not take is asked for again, three times in all", listOf(5, 65, 125), ask(600, up = false, waiting = true))
        assertFalse(ask(1, up = true, waiting = true).any())
        assertEquals(listOf(5, 65, 125), ask(600, up = false, waiting = true))
    }
}
