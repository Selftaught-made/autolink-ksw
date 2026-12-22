// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.connection.carplaynative.ksw

import com.andrerinas.openheadunit.connection.carplaynative.codec.PlistValue
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ModuleHandoffTest {
    private val handoff = ModuleHandoff {}
    private val screen = Any()
    private val call = PlistValue.dict("appStateID" to PlistValue.Integer(2), "entity" to PlistValue.Integer(0))
    private fun modes(vararg calls: PlistValue) = handoff.command("modesChanged", PlistValue.dict(
        "resources" to PlistValue.Items(listOf(
            PlistValue.dict("resourceID" to PlistValue.Integer(1), "entity" to PlistValue.Integer(1)),
        )),
        "appStates" to PlistValue.Items(calls.toList()),
    ))

    @Test fun eventChannelAndCurrentFrameAndExplicitRequestAreAllRequired() {
        modes(call)
        handoff.frame(screen)
        assertFalse(handoff.claim(true, screen))
        handoff.command("disable-bluetooth", null)
        assertFalse(handoff.claim(false, screen))
        assertFalse(handoff.claim(true, null))
        assertFalse(handoff.claim(true, Any()))
        assertTrue(handoff.claim(true, screen))
        assertFalse(handoff.claim(true, screen))
    }

    @Test fun missingOrConflictingCallEvidenceCancelsEarlierIdle() {
        modes(call)
        handoff.command("modesChanged", null)
        handoff.command("disableBluetooth", null)
        handoff.frame(screen)
        assertFalse(handoff.claim(true, screen))
        modes()
        assertFalse(handoff.claim(true, screen))
        modes(call, call)
        assertFalse(handoff.claim(true, screen))
        modes(PlistValue.Dict(call.entries + ("state" to PlistValue.Bool(true))))
        assertFalse(handoff.claim(true, screen))
        modes(call)
        assertTrue(handoff.claim(true, screen))
    }
}
