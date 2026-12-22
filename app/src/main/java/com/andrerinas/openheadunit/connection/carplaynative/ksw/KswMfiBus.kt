// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.connection.carplaynative.ksw

import com.andrerinas.openheadunit.connection.carplaynative.ChipSigner
import com.andrerinas.openheadunit.connection.carplaynative.I2cTransport
import com.andrerinas.openheadunit.connection.carplaynative.MfiChipClient
import com.andrerinas.openheadunit.connection.carplaynative.MfiLimits
import java.io.Closeable

/** What may be sent to the Apple chip of a KSW unit: its one address and its documented authentication registers. */
object KswMfiAccess {
    /** Observed on a KSW M501A; 0x10 never answers there. The bus is fixed in the native code. */
    const val ADDRESS = 0x11

    /** 0x00 to 0x05 are the versions and the error code. */
    private val READABLE = (0x00..0x05).toSet() + setOf(
        MfiChipClient.REG_AUTH_CONTROL_STATUS, MfiChipClient.REG_SIGNATURE_LENGTH, MfiChipClient.REG_SIGNATURE_DATA,
        MfiChipClient.REG_CERT_LENGTH, MfiChipClient.REG_CERT_DATA,
    )

    /** [frame] is a register number, alone to select it for a read, or followed by the bytes to write there. */
    fun mayWrite(address: Int, frame: ByteArray): Boolean {
        if (address != ADDRESS || frame.isEmpty()) return false
        val register = frame[0].toInt() and 0xff
        val data = frame.size - 1
        return when {
            data == 0 -> register in READABLE
            register == MfiChipClient.REG_AUTH_CONTROL_STATUS -> data == 1 && frame[1] == MfiChipClient.AUTH_START
            register == MfiChipClient.REG_CHALLENGE_LENGTH -> data == 2
            register == MfiChipClient.REG_CHALLENGE_DATA -> data in MfiLimits.CHALLENGE_MIN..MfiLimits.CHALLENGE_MAX
            else -> false
        }
    }
}

/** An opened bus already bound to [KswMfiAccess.ADDRESS]. */
interface KswI2cPort : Closeable {
    fun write(bytes: ByteArray): Boolean
    fun read(count: Int): ByteArray?
}

/** [I2cTransport] over the one permitted chip. Anything else is answered as "no chip" without touching the bus. */
class KswMfiBus(private val port: KswI2cPort) : I2cTransport, Closeable {
    @Volatile private var closed = false

    @Synchronized
    override fun write(address: Int, bytes: ByteArray): Boolean =
        !closed && KswMfiAccess.mayWrite(address, bytes) && port.write(bytes)

    @Synchronized
    override fun read(address: Int, count: Int): ByteArray? =
        if (closed || address != KswMfiAccess.ADDRESS) null else port.read(count)

    // Not under the lock: an exchange that the driver holds up must not hold up the one who closes. The port closes its
    // descriptor only once that exchange is through, and nothing new starts on it.
    override fun close() {
        if (closed) return
        closed = true
        port.close()
    }

    /** A signer over this bus, or null when no chip answers. The bus stays open either way. */
    fun signer(
        nanoClock: () -> Long = System::nanoTime,
        sleepNanos: (Long) -> Unit = { Thread.sleep(it / 1_000_000, (it % 1_000_000).toInt()) },
    ): ChipSigner? = MfiChipClient(this, nanoClock, sleepNanos).let { if (it.probe()) ChipSigner(it) else null }
}
