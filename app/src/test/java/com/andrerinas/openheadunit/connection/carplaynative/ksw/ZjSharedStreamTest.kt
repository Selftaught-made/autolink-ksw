// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.connection.carplaynative.ksw

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.PipedInputStream
import java.io.PipedOutputStream

class ZjSharedStreamTest {
    /** Seen on the AVIN: an InterruptedException from here ended the whole app. */
    @Test(timeout = 5_000) fun aReaderThatIsInterruptedGetsAnIOException() {
        val feed = PipedOutputStream()
        val stream = ZjSharedStream(PipedInputStream(feed), ByteArrayOutputStream()) { feed.close() }
        val lease = stream.lease()
        Thread.currentThread().interrupt()
        val thrown = try { lease.recv(16, 60_000); null } catch (e: Exception) { e }
        assertTrue("got $thrown", thrown is IOException)
        stream.close()
    }

    @Test(timeout = 5_000) fun aNewLeaseWaitsOnlyAsLongAsAskedForAStuckWriteAndTheOneBeforeStays() {
        val feed = PipedOutputStream()
        val writing = java.util.concurrent.CountDownLatch(1)
        val letGo = java.util.concurrent.CountDownLatch(1)
        val out = object : java.io.OutputStream() {
            override fun write(b: Int) = Unit
            override fun write(b: ByteArray, off: Int, len: Int) { writing.countDown(); letGo.await() }
        }
        val stream = ZjSharedStream(PipedInputStream(feed), out) { feed.close() }
        val first = stream.lease()
        val writer = Thread { first.send(byteArrayOf(1)) }.apply { start() }
        writing.await()
        org.junit.Assert.assertNull(stream.tryLease(waitMs = 100))
        assertTrue("the one before is still the current one", first.active)
        letGo.countDown()
        writer.join(1_000)
        val next = stream.tryLease(waitMs = 100)
        assertTrue(next != null && next.active && !first.active)
        stream.close()
    }

    /**
     * 0.26: the module's socket is not drained by a phone that is not there. Its flush waits for that (as a LocalSocket's
     * does), so a send on it must not flush: the bytes are written, in order, and the send returns.
     */
    @Test(timeout = 5_000) fun aSendOnTheModuleSocketDoesNotWaitForThePhoneToReadIt() {
        val written = ByteArrayOutputStream()
        val neverDrained = object : java.io.OutputStream() {
            override fun write(b: Int) = written.write(b)
            override fun write(b: ByteArray, off: Int, len: Int) = written.write(b, off, len)
            override fun flush() = Thread.sleep(60_000)
        }
        val feed = PipedOutputStream()
        val stream = ZjSharedStream(PipedInputStream(feed), neverDrained, drains = false) { feed.close() }
        val lease = stream.lease()
        lease.send(byteArrayOf(1, 2))
        lease.send(byteArrayOf(3))
        assertTrue(written.toByteArray().contentEquals(byteArrayOf(1, 2, 3)))
        stream.close()
    }

    @Test(timeout = 5_000) fun anyOtherStreamIsStillFlushedOnEachSend() {
        var flushes = 0
        val out = object : java.io.OutputStream() {
            override fun write(b: Int) = Unit
            override fun flush() { flushes++ }
        }
        val feed = PipedOutputStream()
        val stream = ZjSharedStream(PipedInputStream(feed), out) { feed.close() }
        stream.lease().send(byteArrayOf(1))
        assertTrue(flushes == 1)
        stream.close()
    }
}
