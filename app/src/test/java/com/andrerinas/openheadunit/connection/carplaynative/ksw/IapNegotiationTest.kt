// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.connection.carplaynative.ksw

import com.andrerinas.openheadunit.connection.carplaynative.codec.PlistValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class IapNegotiationTest {
    @Test fun eligibilityAndOfferMatrix() {
        for (eligible in listOf(false, true)) for (compat in listOf(false, true)) {
            for (explicit in listOf(false, true)) {
                val offered = if (explicit) listOf("iAPChannel") else emptyList()
                val plan = IapNegotiation(offered, eligible, compat)
                assertEquals(eligible && (compat || explicit), plan.accepted)
                assertEquals(eligible && compat && !explicit, plan.optional)
                assertEquals(!plan.accepted, plan.permits(false, 99999) { error("no frame yet") })
                assertTrue(plan.permits(true, 1) { error("ready") })
                plan.frame(1)
                if (eligible && explicit) assertFalse(plan.permits(false, 99999) { error("explicit") })
            }
        }
    }

    @Test fun waitStartsAtFirstFrameAndExpiresOnlyOnce() {
        val plan = IapNegotiation(emptyList(), true, true)
        var expired = 0
        plan.frame(20_000)
        plan.frame(21_000)
        assertFalse(plan.permits(false, 20_000 + IapNegotiation.WAIT_MS - 1) { expired++ })
        assertTrue(plan.permits(false, 20_000 + IapNegotiation.WAIT_MS) { expired++ })
        assertTrue(plan.permits(false, 99_000) { expired++ })
        assertEquals(1, expired)
    }

    @Test fun diagnosticsDescribeShapeWithoutRevealingNames() {
        assertEquals("absent", IapNegotiation.describe(null))
        assertEquals("non-list", IapNegotiation.describe(PlistValue.Text("private")))
        assertEquals("empty", IapNegotiation.describe(PlistValue.Items(emptyList())))
        val sample = PlistValue.Items(listOf(PlistValue.Text("private"), PlistValue.Integer(7),
            PlistValue.Text("iapchannel"), PlistValue.Text("viewAreas")))
        assertEquals("mixed count=4 text=3 viewAreas=true caseVariant=true", IapNegotiation.describe(sample))
    }
}
