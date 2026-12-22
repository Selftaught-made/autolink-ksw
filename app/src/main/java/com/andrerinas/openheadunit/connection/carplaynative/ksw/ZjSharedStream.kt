// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.connection.carplaynative.ksw

import com.andrerinas.openheadunit.connection.carplaynative.usb.BlockingDuplexByteStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.io.OutputStream
import java.util.ArrayDeque
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

/**
 * The module's one data socket, lent to one protocol at a time. It has to be open before a phone connects, when nobody
 * knows yet which protocol that phone speaks. A new [lease] ends the previous one; closing a lease leaves the socket open.
 * [shut] must also wake a blocked read.
 *
 * [drains]: [send] also waits until the other side has read what was written. False for the module's LocalSocket (0.26):
 * there `flush()` only polls the socket's queue every 10 ms until the unit's Bluetooth takes the bytes, and with no
 * phone on the module it never does. In the car test of 0.25, idle, Android Auto's version request waited so for 8 to
 * 16 s each time, until the module's next DT closed the socket and the poll ended in EBADF ("Handshake error"). A
 * LocalSocket's write() has handed the bytes to the kernel already, in order; what the module gets is the same.
 */
class ZjSharedStream(
    private val input: InputStream,
    private val output: OutputStream,
    private val drains: Boolean = true,
    private val shut: () -> Unit,
) : Closeable {
    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
    private val lock = Object()
    private val sendLock = ReentrantLock()
    private val chunks = ArrayDeque<ByteArray>()
    private var buffered = 0
    private var current: Lease? = null

    @Volatile var ended = false
        private set
    private var shutCalled = false

    /** Grows with everything that comes from the phone. */
    @Volatile var received = 0L
        private set

    init {
        Thread(::pump, "carplay-zj-rx").apply { isDaemon = true; start() }
    }

    private fun pump() {
        val buf = ByteArray(4096)
        try {
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                received += n
                synchronized(lock) {
                    // A slow claimed reader holds the phone back; while unclaimed or with nobody reading,
                    // the oldest bytes go so an offered/unclaimed lease can never deadlock the pump (R4-01/R4-08).
                    while (buffered > MAX_BUFFERED && current?.claimed == true && !ended) lock.wait()
                    while (buffered > MAX_BUFFERED) buffered -= chunks.removeFirst().size
                    chunks.add(buf.copyOf(n))
                    buffered += n
                    lock.notifyAll()
                }
            }
        } catch (_: IOException) {
            // The socket was closed on either side.
        } finally {
            synchronized(lock) { ended = true; lock.notifyAll() }
        }
    }

    /** [fresh] leaves out what the phone said until now, which was for the one before. Waits as long as a write takes. */
    fun lease(fresh: Boolean = false): Lease = tryLease(fresh, Long.MAX_VALUE)!!

    /**
     * As [lease], but null when a write of the lease before is still under way after [waitMs]: the lease before then
     * stays the current one, and nothing changed. Closing the stream ends such a write.
     */
    // Under [sendLock] too, so that a write of the lease before is through before this one may write.
    fun tryLease(fresh: Boolean = false, waitMs: Long): Lease? {
        if (!sendLock.tryLock(waitMs, TimeUnit.MILLISECONDS)) return null
        try {
            synchronized(lock) {
                if (ended) return null
                if (fresh) {
                    chunks.clear()
                    buffered = 0
                }
                return Lease().also { current = it; lock.notifyAll() }
            }
        } finally {
            sendLock.unlock()
        }
    }

    /** Drops unread buffered bytes without closing the open data socket (e.g. across a routing fence). */
    fun clearBuffered() {
        synchronized(lock) {
            chunks.clear()
            buffered = 0
            lock.notifyAll()
        }
    }

    override fun close() {
        val doShut = synchronized(lock) {
            ended = true
            current = null
            lock.notifyAll()
            (!shutCalled).also { if (it) shutCalled = true }
        }
        if (doShut) shut()
    }

    inner class Lease internal constructor() : BlockingDuplexByteStream {
        internal var claimed: Boolean = false
        val active: Boolean get() = synchronized(lock) { current === this && !ended }

        /** Marks this lease as claimed by an active protocol reader (enables RX flow-control backpressure). */
        fun markClaimed() {
            synchronized(lock) {
                if (current === this && !ended) claimed = true
            }
        }

        override fun send(data: ByteArray) {
            sendLock.lock()
            try {
                if (!active) throw IOException("the module's data socket is no longer ours")
                output.write(data)
                if (drains) output.flush()
            } finally {
                sendLock.unlock()
            }
        }

        override fun recv(maxBytes: Int, timeoutMillis: Long): ByteArray? = synchronized(lock) {
            if (current === this && !ended) claimed = true
            val deadline = System.nanoTime() + timeoutMillis * 1_000_000
            while (current === this && chunks.isEmpty() && !ended) {
                val left = (deadline - System.nanoTime()) / 1_000_000
                if (left <= 0) return null
                // Stopping the iAP2 session interrupts its reader, which handles only IOException.
                try { lock.wait(left) } catch (_: InterruptedException) { throw InterruptedIOException("stopped while reading") }
            }
            if (current !== this || chunks.isEmpty()) return ByteArray(0)
            val first = chunks.removeFirst()
            val out = if (first.size <= maxBytes) first else {
                chunks.addFirst(first.copyOfRange(maxBytes, first.size))
                first.copyOf(maxBytes)
            }
            buffered -= out.size
            lock.notifyAll()
            out
        }

        override fun close() {
            synchronized(lock) {
                if (current === this) {
                    current = null
                    lock.notifyAll()
                }
            }
        }
    }

    private companion object { const val MAX_BUFFERED = 64 * 1024 }
}
