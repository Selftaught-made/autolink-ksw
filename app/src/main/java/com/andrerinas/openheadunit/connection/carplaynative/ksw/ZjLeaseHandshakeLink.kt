// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.connection.carplaynative.ksw

import com.andrerinas.openheadunit.connection.wifi.modes.nativeaa.HandshakeLink
import java.io.InputStream
import java.io.OutputStream

/** The Android Auto handshake over the module's shared socket; the counterpart of `ZjSocketHandshakeLink`. */
class ZjLeaseHandshakeLink(
    private val lease: ZjSharedStream.Lease,
    /** Exact Android MAC observed on `/dev/zj_bt_serial` for this offer, if any (R4-01). */
    val observedModuleMac: String? = null,
    /** Monotonic router lease generation for this offer (R4-01). */
    val offerGeneration: Long = 0L,
) : HandshakeLink {
    override val input: InputStream = object : InputStream() {
        override fun read(): Int = ByteArray(1).let { if (read(it, 0, 1) < 0) -1 else it[0].toInt() and 0xff }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            while (true) {
                val got = lease.recv(len, RECV_MS) ?: continue
                if (got.isEmpty()) return -1
                got.copyInto(b, off)
                return got.size
            }
        }
    }

    override val output: OutputStream = object : OutputStream() {
        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
        override fun write(b: ByteArray, off: Int, len: Int) = lease.send(b.copyOfRange(off, off + len))
    }

    override val peerName: String? = null
    override val peerAddress: String? = null
    override val radioLabel: String = "KSW Bluetooth module, shared with CarPlay"
    override val persistPeerForAutoStart: Boolean = false
    /** Android Auto also gets the socket when no phone was announced. */
    override val peerReportedPresent: Boolean = false
    override val retransmitsWhileSilent: Boolean = true

    override fun close() = lease.close()

    private companion object { const val RECV_MS = 1_000L }
}
