// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.app

/**
 * CarPlay's raise of its own screen, as the service does it. A raise the user asked for comes at once. An automatic one
 * (a phone connected, a session began) waits while the reverse camera is shown: it is owed to the CarPlay session that
 * asked, and comes once reverse ended only if that same session is still live, and then again only while no reverse
 * hold applies at that moment (else it is owed again).
 *
 * Software only: whether reverse is shown is known only where the unit reports it (on the AVIN, the reverse reading the
 * reverse-camera hack takes). Where nothing reports it, [reverseHeld] is false and an automatic raise comes at once.
 */
internal class CarPlayScreenRaise(
    private val reverseHeld: () -> Boolean,
    /** Tells the reverse hold that a projection is owed, so that its end is reported. */
    private val markOwed: () -> Unit,
    /** The live CarPlay session's identity, or null; a new value for every session. */
    private val session: () -> Any?,
    private val raise: () -> Unit,
) {
    private var owedTo: Any? = null

    /** True while [asking] (a session's identity, read when it asked) is still the live session, or no session asked. */
    fun stillAsks(asking: Any?): Boolean = asking == session()

    /**
     * False when the raise was held back for reverse, or dropped: an automatic raise asked for by [asking] comes only while
     * that session is live, and is owed to it.
     */
    fun request(automatic: Boolean, asking: Any? = session()): Boolean {
        if (automatic && !stillAsks(asking)) return false
        if (automatic && reverseHeld()) {
            synchronized(this) { owedTo = asking }
            // No live session: nothing is owed, as the session that would have shown is gone already.
            if (asking != null) markOwed()
            return false
        }
        raise()
        return true
    }

    /**
     * Reverse ended. True when the raise was owed to the session still live: it is raised, owed again, or left to
     * [heldBySettings] (asked only then, as it records the hold), which raises it when the settings close.
     */
    fun reverseEnded(heldBySettings: () -> Boolean = { false }): Boolean {
        val owed = synchronized(this) { owedTo.also { owedTo = null } } ?: return false
        // That session ended meanwhile: a newer one asks for its own raise.
        if (owed != session()) return false
        if (!heldBySettings()) request(automatic = true)
        return true
    }
}
