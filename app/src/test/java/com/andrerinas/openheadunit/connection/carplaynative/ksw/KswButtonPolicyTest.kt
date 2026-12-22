// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.connection.carplaynative.ksw

import com.andrerinas.openheadunit.connection.carplaynative.ksw.KswButtonPolicy.Choice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 0.26: the WiFi button after a Stop, with the car test of 0.25 (16:12 to 16:16) replayed. */
class KswButtonPolicyTest {
    private var t = 1_000_000L
    private val policy = KswButtonPolicy { t }

    private fun press(
        iphoneOnModule: Boolean = false,
        androidAutoLive: Boolean = false,
        stoppedByUser: Boolean = false,
        lastWasCarPlay: Boolean? = null,
        androidPhoneKnown: Boolean = true,
        iphoneKnown: Boolean = true,
        carPlayServing: Boolean = false,
    ) = policy.choose(carPlayServing, iphoneOnModule, androidAutoLive, stoppedByUser, lastWasCarPlay, androidPhoneKnown, iphoneKnown)

    @Test
    fun `the car test - after Stop on CarPlay the button asks for the Android phone, not the stopped iPhone`() {
        // 16:12:17 Stop on CarPlay; the module still announced the iPhone at 16:13:07 and 16:14:44.
        assertEquals(Choice.CALL_ANDROID_PHONE, press(iphoneOnModule = true, stoppedByUser = true, lastWasCarPlay = true))
        // Android Auto came: the next press is a fresh one.
        policy.sessionLive()
        t += 20_000
        assertEquals(Choice.ANDROID_AUTO, press(androidAutoLive = true))
    }

    @Test
    fun `a second press while the Android phone did not come brings the stopped iPhone back`() {
        assertEquals(Choice.CALL_ANDROID_PHONE, press(iphoneOnModule = true, stoppedByUser = true, lastWasCarPlay = true))
        t += 10_000
        assertEquals(Choice.CARPLAY_ON_MODULE, press(iphoneOnModule = true, stoppedByUser = true, lastWasCarPlay = true))
        // Settled: a third press starts from scratch.
        assertEquals(Choice.CALL_ANDROID_PHONE, press(iphoneOnModule = true, stoppedByUser = true, lastWasCarPlay = true))
        t += 10_000
        assertEquals("the unit hung up on the iPhone meanwhile: it is called back",
            Choice.CALL_IPHONE, press(iphoneOnModule = false, stoppedByUser = true, lastWasCarPlay = true))
    }

    @Test
    fun `after Stop on Android Auto the button asks for the last iPhone, and a second press for the Android phone`() {
        // 16:17:22 Stop on Android Auto; the OnePlus kept the module and the iPhone could not get in.
        assertEquals(Choice.CALL_IPHONE, press(stoppedByUser = true, lastWasCarPlay = false))
        t += 15_000
        assertEquals(Choice.CALL_ANDROID_PHONE, press(stoppedByUser = true, lastWasCarPlay = false))
    }

    @Test
    fun `a handover that was not answered within its time is forgotten`() {
        assertEquals(Choice.CALL_ANDROID_PHONE, press(iphoneOnModule = true, stoppedByUser = true, lastWasCarPlay = true))
        t += KswButtonPolicy.HANDOVER_MS
        assertEquals(Choice.CALL_ANDROID_PHONE, press(iphoneOnModule = true, stoppedByUser = true, lastWasCarPlay = true))
    }

    @Test
    fun `with only one kind of phone, or nothing stopped, the button does what it did in 0_25`() {
        assertEquals(Choice.CARPLAY_ON_MODULE, press(iphoneOnModule = true, stoppedByUser = true, lastWasCarPlay = true, androidPhoneKnown = false))
        assertEquals(Choice.ANDROID_AUTO, press(stoppedByUser = true, lastWasCarPlay = false, iphoneKnown = false))
        assertEquals(Choice.CARPLAY_ON_MODULE, press(iphoneOnModule = true))
        assertEquals(Choice.ANDROID_AUTO, press())
        assertEquals(Choice.CARPLAY_ON_MODULE, press(iphoneOnModule = true, stoppedByUser = false, lastWasCarPlay = true))
    }

    @Test
    fun `a live session is never disturbed`() {
        assertEquals(Choice.LEAVE, press(carPlayServing = true, stoppedByUser = true, lastWasCarPlay = true))
        assertEquals(Choice.ANDROID_AUTO, press(androidAutoLive = true, iphoneOnModule = true, stoppedByUser = true, lastWasCarPlay = true))
        // A press during a live Android Auto session drops a pending handover.
        press(iphoneOnModule = true, stoppedByUser = true, lastWasCarPlay = true)
        press(androidAutoLive = true)
        assertEquals(Choice.CALL_ANDROID_PHONE, press(iphoneOnModule = true, stoppedByUser = true, lastWasCarPlay = true))
    }

    @Test
    fun `the stopped iPhone is kept out only until its time`() {
        assertTrue(StoppedIphone.keptOut(10, 11))
        assertFalse(StoppedIphone.keptOut(11, 11))
        assertFalse(StoppedIphone.keptOut(0, Long.MIN_VALUE))
    }

    @Test
    fun `a call for the button keeps the automatic calls at their distance`() {
        val calls = CallBackPolicy()
        var now = 0L
        // The unit is up and a session ended that the user did not end: the first call would come soon.
        assertNull(calls.due(now, busy = true, stopped = false, calling = false, onPhone = false))
        now = CallBackPolicy.START_MS
        calls.due(now, busy = false, stopped = false, calling = false, onPhone = false)
        calls.called(now)
        now += CallBackPolicy.AT_MS[0]
        assertNull("not within the gap after the button's call", calls.due(now, busy = false, stopped = false, calling = false, onPhone = false))
        now += CallBackPolicy.GAP_MS
        assertEquals(CallBackPolicy.Call.LAST, calls.due(now, busy = false, stopped = false, calling = false, onPhone = false))
    }
}
