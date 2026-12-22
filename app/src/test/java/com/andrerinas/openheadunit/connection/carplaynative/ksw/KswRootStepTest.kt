// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.connection.carplaynative.ksw

import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class KswRootStepTest {
    private val rule = "/system/xbin/su 0 sh -c '${KswRootStep.BLOCK_HOTSPOT}'"
    private val chown = "/system/xbin/su 0 chown 10150:1013 /dev/i2c-5"
    private val ids = listOf("id -u", "/system/xbin/su 0 id -u")

    private inner class FakeAdbd : KswAdbPort {
        var t = 0L
        var away = false
        var user = "2000"
        var suAnswer = "0"
        var node: KswNodeState? = KswNodeState(true, 1013, 1013, 0b110110000)
        var chownWorks = true
        var dieOnChown = false
        var firewallAnswer = KswRootStep.BLOCKED
        val commands = mutableListOf<String>()
        val mark = object : KswRootMark { override var hotspotBlocked = false }

        override fun shell(command: String): String {
            t += 5
            if (away) throw IOException("refused")
            commands += command
            return when (command) {
                "id -u" -> "$user\n"
                ids[1] -> "$suAnswer\n"
                rule -> firewallAnswer
                chown -> {
                    if (dieOnChown) throw IOException("died")
                    if (chownWorks) node = node!!.copy(uid = 10150)
                    ""
                }
                else -> throw AssertionError("unexpected command: $command")
            }
        }
        fun run() = KswRootStep(this, { node }, 10150, mark, { t }).run()
    }

    @Test fun setsTheRuleThenTakesTheChipAndRunsNothingElse() {
        val a = FakeAdbd()
        val o = a.run()
        assertEquals(KswRootResult.GRANTED, o.result)
        assertTrue(o.ok)
        assertTrue(a.mark.hotspotBlocked)
        assertEquals(ids + rule + chown, a.commands)
    }

    @Test fun theChipIsLeftAloneWithoutTheHotspotRule() {
        for (answer in listOf("", "blocked4", "ip6tables: No chain/target/match by that name.")) {
            val a = FakeAdbd().apply { firewallAnswer = answer }
            val o = a.run()
            assertEquals(KswRootResult.FIREWALL_FAILED, o.result)
            assertFalse(o.ok)
            assertFalse(a.mark.hotspotBlocked)
            assertEquals(ids + rule, a.commands)
        }
    }

    @Test fun ownedButNotBlockedSetsOnlyTheRule() {
        val a = FakeAdbd().apply { node = node!!.copy(uid = 10150) }
        assertEquals(KswRootResult.GRANTED, a.run().result)
        assertEquals(ids + rule, a.commands)
    }

    @Test fun theRuleTouchesOnlyTheHotspotPort() {
        val c = KswRootStep.BLOCK_HOTSPOT
        assertEquals(3, Regex("-i p2p\\+ -p tcp --dport 5555 -j DROP").findAll(c).count())
        assertFalse(c.contains("wlan")); assertFalse(c.contains("-F")); assertFalse(c.contains("-P "))
        assertFalse("it is passed between single quotes", c.contains("'"))
    }

    @Test fun noRootWhenAlreadyOwned() {
        val a = FakeAdbd().apply { node = node!!.copy(uid = 10150); mark.hotspotBlocked = true }
        assertEquals(KswRootResult.ALREADY_OWNED, a.run().result)
        assertTrue(a.commands.isEmpty())
    }

    @Test fun noRootForAnUnexpectedNode() {
        for (n in listOf(null, KswNodeState(false, 1013, 1013, 0b110110000), KswNodeState(true, 0, 0, 0b110000000), KswNodeState(true, 1013, 1013, 0b110110110))) {
            val a = FakeAdbd().apply { node = n }
            assertEquals(KswRootResult.UNEXPECTED_NODE, a.run().result)
            assertTrue(a.commands.isEmpty())
        }
    }

    @Test fun withoutSuNothingIsChanged() {
        for (answer in listOf("", "2000", "/system/bin/sh: /system/xbin/su: not found")) {
            val a = FakeAdbd().apply { suAnswer = answer }
            assertEquals(KswRootResult.SU_UNAVAILABLE, a.run().result)
            assertEquals(ids, a.commands)
        }
    }

    @Test fun anAdbdThatIsRootIsReportedAndNotTouched() {
        val a = FakeAdbd().apply { user = "0" }
        val o = a.run()
        assertEquals(KswRootResult.ADBD_IS_ROOT, o.result)
        assertFalse(o.ok)
        assertEquals(listOf("id -u"), a.commands)
    }

    @Test fun aFailedChownIsReported() {
        for (a in listOf(FakeAdbd().apply { chownWorks = false }, FakeAdbd().apply { dieOnChown = true })) {
            assertEquals(KswRootResult.CHOWN_FAILED, a.run().result)
        }
    }

    @Test fun adbOff() {
        assertEquals(KswRootResult.ADB_UNAVAILABLE, FakeAdbd().apply { away = true }.run().result)
    }
}
