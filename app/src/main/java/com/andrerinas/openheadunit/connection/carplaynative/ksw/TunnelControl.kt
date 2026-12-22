// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.connection.carplaynative.ksw

import com.andrerinas.openheadunit.connection.carplaynative.CarPlaySigner
import com.andrerinas.openheadunit.connection.carplaynative.airplay.ControlCipher
import com.andrerinas.openheadunit.connection.carplaynative.iap2.Iap2Csm
import com.andrerinas.openheadunit.connection.carplaynative.iap2.Iap2Frame
import com.andrerinas.openheadunit.connection.carplaynative.iap2.Iap2Link
import com.andrerinas.openheadunit.connection.carplaynative.iap2.Iap2Messages as M
import java.nio.ByteBuffer

/** One TCP reader. AirPlay records and comm packages have independent boundaries.
 * Wire references: LIVI livi-cp/iap_tunnel.rs and xcertplay airplay/IapTunnel.kt.
 */
internal class TunnelReader(key: ByteArray) {
    private val cipher = ControlCipher(key, ByteArray(32))
    private var rest = ByteArray(0)
    private val header = ByteBuffer.allocate(32)
    private var body: ByteBuffer? = null

    fun feed(chunk: ByteArray, deliver: (ByteArray) -> Unit) {
        val decoded = checkNotNull(cipher.decrypt(rest + chunk))
        rest = decoded.rest
        val bytes = decoded.data
        var at = 0
        while (at < bytes.size) {
            val target = body ?: header
            val count = minOf(target.remaining(), bytes.size - at)
            target.put(bytes, at, count)
            at += count
            if (target.hasRemaining()) continue
            if (target === header) {
                val total = header.getInt(0)
                require(total in 32..(4 * 1024 * 1024))
                if (total > 32) body = ByteBuffer.allocate(total - 32) else header.clear()
            } else {
                if (header.getInt(16) == 0x636f6d6d) deliver(target.array())
                header.clear()
                body = null
            }
        }
    }
}

/** Runs on the tunnel reader only. Never requests Wi-Fi setup or another projection session. */
internal class TunnelControl(
    private val signer: CarPlaySigner,
    private val identity: Iap2Frame,
    private val emit: (ByteArray) -> Boolean,
    private val ready: () -> Unit,
    private val progress: (String) -> Unit = {},
    private val subscribe: Boolean = false,
) {
    private val link = Iap2Link()
    private val frames = Iap2Csm.Framer()
    private var sentIdentity = false
    private var signed = false
    private var identified = false
    private var authenticated = false
    private var started = false
    private var reported = false
    private var observed = false

    fun start(now: Long) {
        link.start(true, now)
        flush()
    }

    fun step(now: Long, data: ByteArray? = null) {
        if (data != null) link.feed(data, now)
        link.advanceTime(now)
        while (true) {
            when (val event = link.pollEvent() ?: break) {
                is Iap2Link.Event.Dead -> error("link ended")
                is Iap2Link.Event.FileTransfer -> Unit
                is Iap2Link.Event.Control -> frames.offer(event.bytes).forEach { handle(it, now) }
            }
        }
        if (authenticated && identified && !started) {
            progress("authenticated and identified")
            send(M.startMediaRemote(), now)
            started = true
        }
        flush()
        if (started && !reported && link.outputSettled) {
            reported = true
            ready()
            // Optional metadata must never gate the existing bootstrap handoff.
            if (subscribe) {
                send(M.subscriptions().single { it.messageId == M.START_NOW_PLAYING }, now)
                flush()
                progress("now playing requested")
            }
        }
    }

    private fun handle(frame: Iap2Frame, now: Long) {
        when (frame.messageId) {
            M.NOW_PLAYING_UPDATE -> {
                if (reported && subscribe && !observed) {
                    observed = true
                    progress("now playing received")
                }
            }
            M.START_IDENTIFICATION -> {
                check(!started)
                progress("identification requested")
                send(identity, now)
                sentIdentity = true
            }
            M.IDENTIFICATION_ACCEPTED -> identified = sentIdentity
            M.REQUEST_CERTIFICATE -> send(M.certificate(signer.certificate()), now)
            M.REQUEST_CHALLENGE -> {
                progress("authentication requested")
                val challenge = requireNotNull(M.challenge(frame))
                require(challenge.size in 1..128)
                send(M.response(signer.sign(challenge)), now)
                signed = true
            }
            M.AUTHENTICATION_SUCCEEDED -> authenticated = signed
            M.IDENTIFICATION_REJECTED -> {
                progress("identification rejected")
                error("control refused")
            }
            M.AUTHENTICATION_FAILED -> {
                progress("authentication failed")
                error("control refused")
            }
        }
    }

    private fun send(frame: Iap2Frame, now: Long) =
        link.send(Iap2Link.CONTROL_SESSION_ID, frame.encode(), now)

    private fun flush() {
        val out = link.takeOutput()
        if (out.isNotEmpty()) check(emit(out))
    }
}
