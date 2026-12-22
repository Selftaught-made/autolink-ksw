// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.connection.carplaynative.ksw

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KswMfiBusTest {
    /** Like the car's chip: refuses the first accesses, then answers separate writes and reads. */
    private class FakeChip(var refusals: Int = 11, val answers: Boolean = true) : KswI2cPort {
        val registers = hashMapOf(
            0x02 to byteArrayOf(2), 0x30 to byteArrayOf(0x03, 0x8c.toByte()), 0x31 to ByteArray(908) { it.toByte() },
            0x10 to byteArrayOf(0x10), 0x11 to byteArrayOf(0, 128.toByte()), 0x12 to ByteArray(128) { 7 },
        )
        val written = ArrayList<ByteArray>()
        var accesses = 0
        var closed = 0
        private var selected = 0

        private fun awake(): Boolean {
            accesses++
            return answers && refusals-- <= 0
        }

        override fun write(bytes: ByteArray): Boolean {
            if (!awake()) return false
            written += bytes
            selected = bytes[0].toInt() and 0xff
            return true
        }

        override fun read(count: Int) = if (awake()) (registers[selected] ?: ByteArray(count)).copyOf(count) else null
        override fun close() { closed++ }
    }

    private var now = 0L
    private fun signer(bus: KswMfiBus) = bus.signer({ now }, { now += it })

    @Test
    fun `upstream's client reads the certificate and signs through the bus`() {
        val chip = FakeChip()
        val signer = signer(KswMfiBus(chip))!!
        assertEquals(2, signer.protocolMajor())
        assertArrayEquals(chip.registers[0x31], signer.certificate())
        assertArrayEquals(ByteArray(128) { 7 }, signer.sign(ByteArray(20) { 1 }))
        assertTrue(chip.written.any { it.contentEquals(byteArrayOf(0x20, 0, 20)) })
        assertTrue(chip.written.any { it.size == 21 && it[0] == 0x21.toByte() })
        assertTrue(chip.written.any { it.contentEquals(byteArrayOf(0x10, 1)) })
    }

    @Test
    fun `the other address is never put on the bus`() {
        val chip = FakeChip(refusals = 0)
        val bus = KswMfiBus(chip)
        assertNull(bus.read(0x10, 1))
        assertFalse(bus.write(0x10, byteArrayOf(0)))
        assertEquals(0, chip.accesses)
    }

    @Test
    fun `only authentication registers can be written`() {
        val chip = FakeChip(refusals = 0)
        val bus = KswMfiBus(chip)
        val refused = listOf(
            byteArrayOf(), byteArrayOf(0x40), byteArrayOf(0x50), byteArrayOf(0x31, 0), byteArrayOf(0x00, 1),
            byteArrayOf(0x10, 0), byteArrayOf(0x10, 1, 1), byteArrayOf(0x20, 1), byteArrayOf(0x21) + ByteArray(129),
        )
        for (frame in refused) assertFalse(frame.joinToString(), bus.write(0x11, frame))
        assertEquals(0, chip.accesses)
        assertTrue(bus.write(0x11, byteArrayOf(0x21) + ByteArray(128)))
    }

    @Test
    fun `no chip gives no signer, and a closed bus is silent`() {
        val chip = FakeChip(answers = false)
        val bus = KswMfiBus(chip)
        assertNull(signer(bus))
        bus.close()
        bus.close()
        assertEquals(1, chip.closed)
        val before = chip.accesses
        assertNull(bus.read(0x11, 1))
        assertEquals(before, chip.accesses)
    }
}
