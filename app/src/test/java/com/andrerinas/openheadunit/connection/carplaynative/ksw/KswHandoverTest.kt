// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.connection.carplaynative.ksw

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 0.27: the WiFi button's handover as the service runs it: the real [KswHandover] (which the service's button and its
 * session check call) with the real [ButtonCalls] queue that [KswCallBack] serves, the service's side effects recorded.
 * The call-back's thread is played by [callBackLooks]: it takes the request and finishes it as `callForButton` does.
 * Whether the phones then connect is for the car.
 */
class KswHandoverTest {
    private var t = 1_000_000L
    private val queue = ButtonCalls()
    private var closed = false
    private var androidKnown = true
    private var iphoneKnown = true
    private var keptOutFor: Long? = null
    private var forOther = false
    private var androidAutoStarts = 0
    private var carPlayStarts = 0
    private var closedCarPlayStarts = 0
    private var cancels = 0

    private val handover = KswHandover({ t }, object : KswHandover.Port {
        override fun call(iphone: Boolean, done: (Boolean) -> Unit) =
            (if (iphone) iphoneKnown else androidKnown) && queue.offer(ButtonCalls.Request(if (iphone) "IPHONE" else "ANDROID", iphone, done = done))
        override fun cancelCall() { cancels++; queue.cancel() }
        override fun knows(iphone: Boolean) = if (iphone) iphoneKnown else androidKnown
        override fun keepStoppedIphoneOut(ms: Long) { keptOutFor = ms.takeIf { it > 0 } }
        override fun forOtherPhone(on: Boolean) { forOther = on }
        override fun startAndroidAuto() { androidAutoStarts++ }
        override fun startCarPlayOnModule(): Boolean { carPlayStarts++; return true }
        override fun startClosedCarPlay() { closedCarPlayStarts++ }
    })

    /** The call-back's look: what it does with a queued request, with [went] as the unit's Bluetooth answered. */
    private fun callBackLooks(went: Boolean): ButtonCalls.Request? = queue.take()?.also { it.finish(went) }

    private fun press(
        stoppedCarPlay: Boolean = true,
        iphoneOnModule: Boolean = true,
        carPlayServing: Boolean = false,
        androidAutoLive: Boolean = false,
    ) = handover.press(KswHandover.Seen(carPlayServing, iphoneOnModule, androidAutoLive, stoppedByUser = true, lastWasCarPlay = stoppedCarPlay))

    @Test
    fun `a queued call is provisional, and one that went out stands`() {
        assertTrue(press())
        assertEquals(KswHandover.State.QUEUED, handover.state)
        assertEquals(KswButtonPolicy.HANDOVER_MS, keptOutFor)
        assertTrue(forOther)
        assertEquals(1, androidAutoStarts)
        t += 800
        assertEquals("ANDROID", callBackLooks(went = true)?.address)
        assertEquals(KswHandover.State.SENT, handover.state)
        assertEquals(KswButtonPolicy.HANDOVER_MS, keptOutFor)
        assertTrue(forOther)
    }

    @Test
    fun `a call that did not go out undoes the keep-out and the wait, and the next press asks again`() {
        press()
        callBackLooks(went = false)
        assertEquals(KswHandover.State.NONE, handover.state)
        assertNull("the stopped iPhone is not kept out for nothing", keptOutFor)
        assertFalse(forOther)
        assertNull(handover.policy.pending())
        assertTrue(press())
        assertEquals("from scratch: the Android phone again, not back to CarPlay", 0, carPlayStarts)
        assertEquals(KswHandover.State.QUEUED, handover.state)
    }

    @Test
    fun `the second press after a call that went out brings the stopped iPhone back`() {
        press()
        callBackLooks(went = true)
        t += 20_000
        assertTrue(press())
        assertEquals(1, carPlayStarts)
        assertNull("CarPlay may take the iPhone again", keptOutFor)
        assertFalse(forOther)
        assertEquals(KswHandover.State.NONE, handover.state)
        // A third press starts from scratch.
        t += 1_000
        press()
        assertEquals(KswHandover.State.QUEUED, handover.state)
    }

    @Test
    fun `the second press while the call is still queued gives it up, so it is never sent`() {
        press()
        t += 300
        assertTrue(press())
        assertEquals(1, carPlayStarts)
        assertNull("the given-up call is not left for the call-back", queue.take())
        assertNull(keptOutFor)
        assertFalse(forOther)
    }

    @Test
    fun `a late answer for a superseded request changes nothing that a newer press set up`() {
        lateinit var first: ButtonCalls.Request
        handover.press(KswHandover.Seen(false, true, false, true, true))
        first = queue.take()!!
        // The call-back took the first request; the user presses twice more before it answers.
        t += 300
        press()
        t += 300
        press()
        assertEquals(KswHandover.State.QUEUED, handover.state)
        first.finish(false)
        assertEquals(KswHandover.State.QUEUED, handover.state)
        assertEquals(KswButtonPolicy.HANDOVER_MS, keptOutFor)
        assertTrue(forOther)
    }

    @Test
    fun `an answer is given exactly once, also when a request is superseded in the queue`() {
        val answers = ArrayList<Boolean>()
        queue.offer(ButtonCalls.Request("A", false) { answers += it })
        queue.offer(ButtonCalls.Request("B", false) { answers += it })
        assertEquals(listOf(false), answers)
        queue.take()!!.finish(true)
        queue.cancel()
        assertEquals(listOf(false, true), answers)
    }

    @Test
    fun `a session that comes gives up a call still queued and settles the handover`() {
        press()
        handover.sessionLive()
        assertEquals(1, cancels)
        assertNull("nothing is sent over the session", queue.take())
        assertEquals(KswHandover.State.NONE, handover.state)
        assertFalse(forOther)
        assertNull(handover.policy.pending())
    }

    @Test
    fun `a session after a call that went out cancels nothing`() {
        press()
        callBackLooks(went = true)
        handover.sessionLive()
        assertEquals(0, cancels)
        assertEquals(KswHandover.State.NONE, handover.state)
        // The answer of a request settled by a session is dropped.
        handover.sessionLive()
        assertEquals(0, cancels)
    }

    @Test
    fun `the call-back stopping answers the queued call as not sent`() {
        press()
        queue.close()
        assertEquals(KswHandover.State.NONE, handover.state)
        assertNull(keptOutFor)
        assertFalse(press())
        assertEquals("closed calls are not queued: the button does what it did in 0.25", KswHandover.State.NONE, handover.state)
    }

    @Test
    fun `without a phone of the other kind the press is the earlier one and nothing is set up`() {
        androidKnown = false
        assertTrue("the iPhone on the module gets CarPlay", press())
        assertEquals(1, carPlayStarts)
        assertEquals(KswHandover.State.NONE, handover.state)
        assertNull(keptOutFor)
    }

    @Test
    fun `Android Auto stopped asks for the iPhone, without keeping anybody out`() {
        assertTrue(press(stoppedCarPlay = false, iphoneOnModule = false))
        assertEquals(KswHandover.State.QUEUED, handover.state)
        assertEquals(1, closedCarPlayStarts)
        assertEquals(0, androidAutoStarts)
        assertNull(keptOutFor)
        assertFalse(forOther)
        assertEquals("IPHONE", callBackLooks(went = true)?.address)
        // The second press goes back to the Android phone.
        t += 5_000
        press(stoppedCarPlay = false, iphoneOnModule = false)
        assertEquals("ANDROID", queue.take()?.address)
    }

    @Test
    fun `a session on its way is left alone, with what the earlier press set up`() {
        press()
        assertTrue(press(carPlayServing = true))
        assertEquals(0, cancels)
        assertEquals(KswHandover.State.QUEUED, handover.state)
        assertEquals(KswButtonPolicy.HANDOVER_MS, keptOutFor)
    }

    @Test
    fun `a live Android Auto session takes the press as the earlier one and gives the handover up`() {
        press()
        assertFalse(press(androidAutoLive = true))
        assertEquals(KswHandover.State.NONE, handover.state)
        assertNull(queue.take())
    }

    @Test
    fun `the handover's minute counts from the call that went out`() {
        press()
        t += 50_000
        callBackLooks(went = true)
        t += 30_000
        press()
        assertEquals("80 s after the press but 30 s after the call: still the second press", 1, carPlayStarts)
    }

    @Test
    fun `an answer from the call-back's thread is safe against a press on the main thread`() {
        repeat(200) {
            press()
            val request = queue.take()
            val answer = Thread { request?.finish(it % 2 == 0) }
            answer.start()
            press()
            answer.join()
            handover.sessionLive()
            assertEquals(KswHandover.State.NONE, handover.state)
            assertFalse(forOther)
            t += KswButtonPolicy.HANDOVER_MS
        }
    }

    /** The call-back as `callForButton` serves a request it took: it writes only after the claim. */
    private fun callBackSends(request: ButtonCalls.Request, went: Boolean): Boolean {
        val claimed = request.claim()
        queue.answer(request, claimed && went)
        return claimed
    }

    @Test
    fun `a request the call-back already took is retired by another press and never sent`() {
        press()
        val taken = queue.take()!!
        t += 300
        press()
        assertTrue(taken.retired)
        assertFalse("no write for the superseded request", callBackSends(taken, went = true))
        assertEquals(1, carPlayStarts)
        assertEquals(KswHandover.State.NONE, handover.state)
        assertNull(keptOutFor)
    }

    @Test
    fun `a request the call-back already took is retired by a session that came`() {
        press()
        val taken = queue.take()!!
        handover.sessionLive()
        assertFalse(callBackSends(taken, went = true))
        assertFalse(forOther)
    }

    @Test
    fun `a request already in the write goes out, and its answer changes nothing the newer press set up`() {
        press()
        val taken = queue.take()!!
        assertTrue(taken.claim())
        t += 300
        press()
        assertFalse("retiring cannot stop a write under way", taken.retired)
        queue.answer(taken, true)
        assertEquals(KswHandover.State.NONE, handover.state)
        assertEquals(1, carPlayStarts)
        assertNull(keptOutFor)
    }

    @Test
    fun `a taken request is retired by the call-back stopping`() {
        press()
        val taken = queue.take()!!
        queue.close()
        assertFalse(callBackSends(taken, went = true))
        assertEquals(KswHandover.State.NONE, handover.state)
    }

    @Test
    fun `a request the call-back answered is not retired by a later press`() {
        press()
        val taken = queue.take()!!
        assertTrue(callBackSends(taken, went = true))
        t += 300
        press()
        assertFalse(taken.retired)
    }

    @Test
    fun `R4-07 offering a request with an already retired token fails without superseding waiting request`() {
        val activeToken = KswCallRetirementToken(attemptId = 1L)
        val staleToken = KswCallRetirementToken(attemptId = 2L).apply { retire() }
        val activeAnswers = ArrayList<Boolean>()
        val staleAnswers = ArrayList<Boolean>()

        assertTrue(queue.offer(ButtonCalls.Request("021122334455", false, retirement = activeToken) { activeAnswers += it }))
        assertFalse(queue.offer(ButtonCalls.Request("02AABBCCDDEE", true, retirement = staleToken) { staleAnswers += it }))

        assertTrue("active waiting request must not have been superseded", activeAnswers.isEmpty())
        assertTrue("rejected retired request does not fire done", staleAnswers.isEmpty())
        val taken = queue.take()
        assertEquals("021122334455", taken?.address)
    }

    @Test
    fun `R4-07 retiring token after offer drops request at take and invokes done false once`() {
        val token = KswCallRetirementToken(attemptId = 10L)
        val answers = ArrayList<Boolean>()
        assertTrue(queue.offer(ButtonCalls.Request("02AABBCCDDEE", true, retirement = token) { answers += it }))

        token.retire()
        assertNull("take must drop a waiting request whose token retired", queue.take())
        assertEquals(listOf(false), answers)
    }

    @Test
    fun `R4-07 retiring token after take prevents claim and retireToken leaves other tokens intact`() {
        val token1 = KswCallRetirementToken(attemptId = 11L)
        val token2 = KswCallRetirementToken(attemptId = 12L)
        val answers1 = ArrayList<Boolean>()
        val answers2 = ArrayList<Boolean>()

        assertTrue(queue.offer(ButtonCalls.Request("021122334455", false, retirement = token1) { answers1 += it }))
        val taken1 = queue.take()!!
        assertTrue(queue.offer(ButtonCalls.Request("02AABBCCDDEE", true, retirement = token2) { answers2 += it }))

        queue.retireToken(token1)
        assertTrue(taken1.retired)
        assertFalse("claim must fail once retirement token is retired", taken1.claim())
        queue.answer(taken1, false)
        assertEquals(listOf(false), answers1)

        // Request 2 bound to token2 remains queued and claimable.
        assertTrue(answers2.isEmpty())
        val taken2 = queue.take()!!
        assertEquals("02AABBCCDDEE", taken2.address)
        assertTrue(taken2.claim())
        queue.answer(taken2, true)
        assertEquals(listOf(true), answers2)
    }
}
