// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.connection.wifi.modes.nativeaa.zjsocket

import com.andrerinas.openheadunit.connection.carplaynative.ksw.ZjSocketOwner
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** The probe's dial as the data socket's owner, beside a second probe, a module and the carrier (R3-C). */
class ZjSocketProbeOwnerTest {
    private val other = Any()

    @After fun free() = ZjSocketOwner.give(other)

    @Test(timeout = 10_000)
    fun `two probes at once never both dial, and the first one's end does not free the socket under a third`() {
        val inside = CountDownLatch(1)
        val letGo = CountDownLatch(1)
        var dialling = 0
        var most = 0
        fun dial(): String { dialling++; most = maxOf(most, dialling); return "dialled" }
        val first = Thread {
            ZjSocketProbe.ownedDial({ "held" }) { dial().also { inside.countDown(); letGo.await(5, TimeUnit.SECONDS); dialling-- } }
        }.apply { start() }
        assertTrue(inside.await(5, TimeUnit.SECONDS))
        assertEquals("a second probe meanwhile", "held", ZjSocketProbe.ownedDial({ "held" }) { dial() })
        assertFalse("nor a module or the carrier", ZjSocketOwner.take(other))
        letGo.countDown()
        first.join(5_000)
        assertFalse(ZjSocketOwner.held)
        assertEquals(1, most)
    }

    @Test
    fun `a dial that throws gives the socket back, and one held by a module is not dialled`() {
        runCatching { ZjSocketProbe.ownedDial({ "held" }) { error("connect failed") } }
        assertFalse("given back on the throw", ZjSocketOwner.held)
        assertTrue(ZjSocketOwner.take(other))
        var dialled = false
        assertEquals("held", ZjSocketProbe.ownedDial({ "held" }) { dialled = true; "dialled" })
        assertFalse(dialled)
        assertTrue("the module still holds it", ZjSocketOwner.heldBy(other))
    }
}
