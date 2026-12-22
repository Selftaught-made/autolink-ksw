// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.connection.carplaynative.ksw

import com.andrerinas.openheadunit.connection.carplaynative.CarPlaySigner

/**
 * The one chip for every caller: each answer of [inner] is one exchange with the chip from start to end, so two
 * callers never mix their steps. After [MAX_FAULTS] failures in a row [onBroken] is told, so a chip that stopped
 * answering is opened anew by the next start rather than kept.
 */
internal class SerialSigner(private val inner: CarPlaySigner, private val onBroken: (SerialSigner) -> Unit) : CarPlaySigner {
    private var faults = 0
    @Volatile private var gone = false

    /** The chip was let go of: this signer answers nothing more, also to a listener that still holds it. */
    fun retire() { gone = true }

    override fun protocolMajor(): Int = exchange { inner.protocolMajor() }

    override fun certificate(): ByteArray = exchange { inner.certificate() }

    override fun sign(challenge: ByteArray): ByteArray = exchange { inner.sign(challenge) }

    // One lock for every signer: a signer made after the one before was let go still waits for that one's exchange.
    // [onBroken] is told after the chip lock is let go: the chip's owner takes its own lock there, and a new chip's setup
    // holds that one while it waits for this.
    private inline fun <T> exchange(step: () -> T): T {
        var failure: Exception? = null
        var broken = false
        val result = synchronized(CHIP) {
            if (gone) throw com.andrerinas.openheadunit.connection.carplaynative.SignerException("the Apple chip was let go of; CarPlay opens it anew at its next start")
            try {
                step().also { faults = 0 }
            } catch (e: Exception) {
                broken = ++faults >= MAX_FAULTS
                failure = e
                null
            }
        }
        failure?.let { e ->
            if (broken) onBroken(this)
            throw e
        }
        @Suppress("UNCHECKED_CAST")
        return result as T
    }

    companion object {
        const val MAX_FAULTS = 2
        private val CHIP = Any()

        /** [step] with the chip alone: also the setup of a new bus, which waits for an exchange of a signer let go of. */
        internal fun <T> alone(step: () -> T): T = synchronized(CHIP) { step() }
    }
}
