// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.connection.carplaynative.ksw

import com.andrerinas.openheadunit.utils.adb.AdbCrypto
import com.andrerinas.openheadunit.utils.adb.AdbProtocol
import com.andrerinas.openheadunit.utils.useSocket
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket

/** What [KswRootStep] needs from adbd. */
interface KswAdbPort {
    /** Runs [command] as the shell user. Throws [IOException] when adbd is away. */
    fun shell(command: String): String
}

/**
 * One connection and one stream per call, on one thread. Upstream's AdbConnection/AdbStream pair waits a fixed
 * 5 s when the reply beats the wait, and drops output still queued when the stream closes; both would
 * falsify gate F4's timings, so only its protocol and key classes are reused.
 */
class KswAdbClient(
    private val crypto: AdbCrypto,
    private val port: Int = 5555,
    private val replyTimeoutMs: Int = 5_000,
    /** How long to wait for someone to accept the "Allow debugging" prompt. */
    private val approvalTimeoutMs: Int = 60_000,
    private val commandDeadlineMs: Long = 15_000L,
) : KswAdbPort {
    override fun shell(command: String): String = Socket().useSocket { s ->
        val startedNs = System.nanoTime()
        val baseDeadline = startedNs + commandDeadlineMs.coerceAtLeast(1L) * 1_000_000L
        val connectTimeoutMs = commandDeadlineMs.coerceIn(1L, 1_000L).toInt()
        s.connect(InetSocketAddress("127.0.0.1", port), connectTimeoutMs)
        s.soTimeout = replyTimeoutMs
        s.tcpNoDelay = true
        val waitedForApproval = handshake(s, baseDeadline)
        val deadline = if (waitedForApproval) {
            System.nanoTime() + commandDeadlineMs.coerceAtLeast(1L) * 1_000_000L
        } else {
            baseDeadline
        }
        val out = s.getOutputStream()
        out.write(AdbProtocol.generateOpen(LOCAL_ID, "exec:$command"))
        val text = ByteArrayOutputStream()
        var opened = false
        var remoteId = 0
        while (true) {
            val m = next(s, deadline, replyTimeoutMs)
            if (m.arg1 != LOCAL_ID) continue
            when (m.command) {
                AdbProtocol.CMD_OKAY -> {
                    if (!opened) {
                        if (m.arg0 == 0) throw IOException("adbd returned invalid remote stream id 0")
                        remoteId = m.arg0
                        opened = true
                    } else if (m.arg0 != remoteId) {
                        throw IOException("adbd remote stream id mismatch")
                    }
                }
                AdbProtocol.CMD_WRTE -> {
                    if (!opened || m.arg0 != remoteId) throw IOException("adbd sent WRTE before OKAY or with wrong stream id")
                    m.payload?.let { payload ->
                        if (text.size() + payload.size > MAX_OUTPUT_BYTES) {
                            throw IOException("adbd output exceeded $MAX_OUTPUT_BYTES bytes")
                        }
                        text.write(payload)
                    }
                    out.write(AdbProtocol.generateReady(LOCAL_ID, remoteId))
                }
                AdbProtocol.CMD_CLSE -> {
                    if (!opened) throw IOException("adbd refused '$command'")
                    if (m.arg0 != 0 && m.arg0 != remoteId) continue
                    return@useSocket text.toString("UTF-8")
                }
            }
        }
        @Suppress("UNREACHABLE_CODE") ""
    }

    private fun handshake(s: Socket, baseDeadlineNs: Long): Boolean {
        val out = s.getOutputStream()
        out.write(AdbProtocol.generateConnect())
        var signed = false
        var sentPubKey = false
        var stepTimeoutMs = replyTimeoutMs
        var activeDeadlineNs = baseDeadlineNs
        var messages = 0
        while (true) {
            if (++messages > MAX_HANDSHAKE_MESSAGES) throw IOException("adbd handshake exceeded message limit")
            val m = next(s, activeDeadlineNs, stepTimeoutMs)
            when (m.command) {
                AdbProtocol.CMD_CNXN -> { s.soTimeout = replyTimeoutMs; return sentPubKey }
                AdbProtocol.CMD_AUTH -> if (m.arg0 == AdbProtocol.AUTH_TYPE_TOKEN) {
                    if (!signed) {
                        signed = true
                        out.write(AdbProtocol.generateAuth(AdbProtocol.AUTH_TYPE_SIGNATURE, crypto.signAdbTokenPayload(m.payload)))
                    } else if (!sentPubKey) {
                        sentPubKey = true
                        stepTimeoutMs = approvalTimeoutMs
                        activeDeadlineNs = System.nanoTime() + approvalTimeoutMs.coerceAtLeast(1).toLong() * 1_000_000L
                        out.write(AdbProtocol.generateAuth(AdbProtocol.AUTH_TYPE_RSA_PUBLIC, crypto.adbPublicKeyPayload))
                    } else {
                        throw IOException("adbd repeated AUTH after public key")
                    }
                }
            }
        }
    }

    private fun next(s: Socket, deadlineNs: Long, capMs: Int): AdbProtocol.AdbMessage {
        val m = AdbProtocol.AdbMessage.parseAdbMessage(s, deadlineNs, capMs)
        if (!AdbProtocol.validateMessage(m)) throw IOException("malformed ADB message")
        return m
    }

    private companion object {
        const val LOCAL_ID = 1
        const val MAX_OUTPUT_BYTES = 64 * 1024
        const val MAX_HANDSHAKE_MESSAGES = 16
    }
}
