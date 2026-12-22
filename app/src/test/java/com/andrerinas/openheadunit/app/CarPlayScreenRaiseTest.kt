// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.app

import com.andrerinas.openheadunit.device.ProjectionVideoSuppression
import com.andrerinas.openheadunit.device.ReverseCameraHold
import com.andrerinas.openheadunit.device.TengshiReverseCameraHack
import com.andrerinas.openheadunit.device.TengshiReverseSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R5-8: CarPlay's raise as the service wires it, behind the real reverse hold and the real reverse reader, fed with the
 * readings the unit would give. Whether the AVIN gives them is for the car; this shows what is done with them.
 */
class CarPlayScreenRaiseTest {
    private var t = 100_000L
    private var reading: ((Int?, Long) -> Unit)? = null
    private val hold = ReverseCameraHold()
    private val hack = TengshiReverseCameraHack(ProjectionVideoSuppression {}, object : TengshiReverseSource {
        override fun start(onReading: (Int?, Long) -> Unit) { reading = onReading }
        override fun stop() = Unit
        override fun askStockScreen() = Unit
    }, hold) { t }
    /** The live CarPlay session, as the service names it: a new value for each session. */
    private var session: Any? = null
    private var raised = 0
    private var otherReplays = 0
    private val raise = CarPlayScreenRaise(
        reverseHeld = { hold.holds(t) },
        markOwed = { hold.markOwed(opensProjection = true) },
        session = { session },
        raise = { raised++ },
    )

    /** What the hold reported, run later as the service posts it to the main thread. */
    private val posted = ArrayList<() -> Unit>()

    init {
        // As the service: the CarPlay raise first, else what the hold owes Android Auto.
        hold.onRaiseOwed = { _, _ -> posted += { if (!raise.reverseEnded()) otherReplays++ } }
        hack.start()
    }

    private fun runPosted() { val now = posted.toList(); posted.clear(); now.forEach { it() } }

    private fun read(value: Int) { reading!!(value, t) }
    private fun reverseOn() { read(1) }
    /** Reverse reads 0, and the hold lets go once it settled. */
    private fun reverseOff() { read(0); t += ReverseCameraHold.RELEASE_SETTLE_MS; read(0) }
    private fun reverseOffAndReplay() { reverseOff(); runPosted() }

    @Test
    fun `an automatic raise during reverse comes once reverse ended, for the session that asked`() {
        reverseOffAndReplay()
        session = "wireless" to 0
        reverseOn()
        assertFalse(raise.request(automatic = true))
        assertEquals(0, raised)
        reverseOffAndReplay()
        assertEquals(1, raised)
        // Nothing owed any more: another reverse brings nothing back.
        reverseOn(); reverseOffAndReplay()
        assertEquals(1, raised)
    }

    @Test
    fun `the owed raise is dropped when its session ended, also when a newer one is live by then`() {
        reverseOffAndReplay()
        session = "wireless" to 0
        reverseOn()
        raise.request(automatic = true)
        // That session ended during reverse; a newer one is live when reverse ends.
        session = "wireless" to 1
        reverseOffAndReplay()
        assertEquals("not raised for a session that did not ask", 0, raised)
        assertEquals("the hold's own replay goes on", 1, otherReplays)
        session = null
        reverseOn(); raise.request(automatic = true); reverseOffAndReplay()
        assertEquals("no live session: nothing owed", 0, raised)
    }

    @Test
    fun `the replay respects a reverse that applies again by the time it runs, and comes after that one`() {
        reverseOffAndReplay()
        session = "wired" to 3
        reverseOn()
        raise.request(automatic = true)
        reverseOff()
        // Reverse again before the posted replay runs.
        reverseOn()
        runPosted()
        assertEquals("not over the camera", 0, raised)
        reverseOffAndReplay()
        assertEquals(1, raised)
    }

    @Test
    fun `a raise the user asked for comes at once, also during reverse, and owes nothing`() {
        reverseOffAndReplay()
        session = "wireless" to 0
        reverseOn()
        assertTrue(raise.request(automatic = false))
        assertEquals(1, raised)
        reverseOffAndReplay()
        assertEquals(1, raised)
    }

    @Test
    fun `without readings from the unit the hold ends at the first-reading limit, and the raise comes`() {
        session = "wireless" to 0
        assertFalse("held while the first reading may still come", raise.request(automatic = true))
        t += ReverseCameraHold.FIRST_READING_LIMIT_MS
        assertTrue(raise.request(automatic = true))
        assertEquals(1, raised)
    }

    @Test
    fun `an owed raise that finds the settings open waits for them, and no other reverse end touches the settings hold`() {
        reverseOffAndReplay()
        session = "wireless" to 0
        reverseOn()
        raise.request(automatic = true)
        var asked = 0
        hold.onRaiseOwed = { _, _ -> posted += { raise.reverseEnded(heldBySettings = { asked++; true }) } }
        reverseOffAndReplay()
        assertEquals("left to the settings hold", 0, raised)
        assertEquals(1, asked)
        // A reverse end with nothing owed for CarPlay does not ask the settings hold at all.
        reverseOn()
        hold.markOwed(opensProjection = false)
        reverseOffAndReplay()
        assertEquals(1, asked)
    }

    @Test
    fun `R6-1 an automatic raise asked for by a session that ended before it ran is dropped and owes nothing, a manual one still comes`() {
        reverseOffAndReplay()
        session = "wireless" to 0
        val asking = session
        // The session ends (and another begins) before the posted raise runs.
        session = "wireless" to 1
        assertFalse(raise.request(automatic = true, asking = asking))
        assertEquals(0, raised)
        // Not owed either: reverse and its end bring nothing back for it.
        reverseOn()
        assertFalse(raise.request(automatic = true, asking = asking))
        reverseOffAndReplay()
        assertEquals(0, raised)
        // With no session left at all, the same.
        session = null
        assertFalse(raise.request(automatic = true, asking = asking))
        assertEquals(0, raised)
        // The user's own launch is not tied to a session.
        assertTrue(raise.request(automatic = false, asking = asking))
        assertEquals(1, raised)
        // The live session's own posted raise comes, and during reverse it is owed to that session.
        session = "wireless" to 2
        assertTrue(raise.request(automatic = true, asking = session))
        assertEquals(2, raised)
        reverseOn()
        assertFalse(raise.request(automatic = true, asking = session))
        reverseOffAndReplay()
        assertEquals(3, raised)
    }
}
