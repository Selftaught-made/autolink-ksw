// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.connection.carplaynative.ksw

import com.andrerinas.openheadunit.connection.carplaynative.airplay.ControlCipher
import java.nio.ByteBuffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TunnelControlTest {
    private val key = ByteArray(32) { it.toByte() }
    private val writer = ControlCipher(ByteArray(32), key)

    private fun packet(data: ByteArray, kind: Int = 0x636f6d6d): ByteArray =
        ByteBuffer.allocate(32).putInt(0, data.size + 32).putInt(16, kind).array() + data

    @Test fun independentRecordAndPackageBoundaries() {
        val reader = TunnelReader(key)
        val payload = ByteArray(18000) { it.toByte() }
        val plain = packet(byteArrayOf(1), 0) + packet(byteArrayOf()) + packet(payload) + packet(byteArrayOf(7))
        val bytes = writer.encrypt(plain.copyOfRange(0, 13)) + writer.encrypt(plain.copyOfRange(13, plain.size))
        val received = mutableListOf<ByteArray>()
        for (at in bytes.indices step 199) {
            reader.feed(bytes.copyOfRange(at, minOf(at + 199, bytes.size))) { received.add(it) }
        }
        assertEquals(2, received.size)
        assertArrayEquals(payload, received[0])
        assertArrayEquals(byteArrayOf(7), received[1])
    }

    @Test fun invalidLengthsAndDamagedTagsNeverReachTheLink() {
        for (size in listOf(-1, 0, 31, 4194305, Int.MAX_VALUE, 33)) {
            val bytes = ControlCipher(ByteArray(32), key).encrypt(ByteBuffer.allocate(32).putInt(size).array())
            if (size == 33) bytes[bytes.lastIndex]++
            var delivered = false
            assertTrue(runCatching { TunnelReader(key).feed(bytes) { delivered = true } }.isFailure)
            assertTrue(!delivered)
        }
    }
}
