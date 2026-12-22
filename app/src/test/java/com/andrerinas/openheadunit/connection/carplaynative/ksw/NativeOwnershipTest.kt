// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.connection.carplaynative.ksw

import com.andrerinas.openheadunit.connection.carplaynative.CarPlaySigner
import com.andrerinas.openheadunit.connection.carplaynative.SignerException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class NativeOwnershipTest {
    @Test
    fun `a descriptor is closed once, and never used after its close`() {
        val closed = mutableListOf<Int>()
        val fd = NativeFd(7) { closed += it }
        assertEquals(7, fd.use { it })
        fd.close()
        fd.close()
        assertEquals(listOf(7), closed)
        assertNull(fd.use { error("used after close") })
    }

    @Test
    fun `a close during a call waits for that call before the descriptor goes`() {
        val closed = CountDownLatch(1)
        val fd = NativeFd(3) { closed.countDown() }
        val inside = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val reader = Thread { fd.use { inside.countDown(); finish.await() } }.apply { start() }
        assertTrue(inside.await(2, TimeUnit.SECONDS))
        fd.close()
        assertEquals("not while the read runs", 1L, closed.count)
        finish.countDown()
        reader.join(2_000)
        assertTrue(closed.await(2, TimeUnit.SECONDS))
    }

    private class SlowChip(private val fail: Boolean = false) : CarPlaySigner {
        val inside = AtomicInteger()
        var most = 0
        override fun protocolMajor() = 3
        override fun certificate() = step(byteArrayOf(1))
        override fun sign(challenge: ByteArray) = step(challenge)
        private fun step(out: ByteArray): ByteArray {
            most = maxOf(most, inside.incrementAndGet())
            Thread.sleep(20)
            inside.decrementAndGet()
            if (fail) throw SignerException("no answer")
            return out
        }
    }

    @Test
    fun `two callers never mix their exchanges with the chip`() {
        val chip = SlowChip()
        val signer = SerialSigner(chip) {}
        val threads = (1..4).map { Thread { repeat(5) { signer.sign(byteArrayOf(it.toByte())) } }.apply { start() } }
        threads.forEach { it.join(5_000) }
        assertTrue("every worker ended", threads.none { it.isAlive })
        assertEquals(1, chip.most)
    }

    @Test
    fun `a chip that fails twice in a row is given up`() {
        var broken = 0
        val signer = SerialSigner(SlowChip(fail = true)) { broken++ }
        repeat(2) { runCatching { signer.certificate() } }
        assertEquals(1, broken)
    }

    @Test
    fun `a signer made after the one before was let go still waits for that one's exchange`() {
        val chip = SlowChip()
        val old = SerialSigner(chip) {}
        val new = SerialSigner(chip) {}
        val threads = (1..3).flatMap { listOf(old, new) }.map { s -> Thread { repeat(5) { s.sign(byteArrayOf(1)) } }.apply { start() } }
        threads.forEach { it.join(5_000) }
        assertTrue("every worker ended", threads.none { it.isAlive })
        assertEquals(1, chip.most)
    }

    @Test
    fun `a signer that was let go of answers nothing more, and the next one works`() {
        val chip = SlowChip()
        val old = SerialSigner(chip) {}
        old.retire()
        org.junit.Assert.assertThrows(SignerException::class.java) { old.sign(byteArrayOf(1)) }
        SerialSigner(chip) {}.sign(byteArrayOf(1))
        assertEquals(1, chip.most)
    }

    @Test(timeout = 10_000)
    fun `a new chip's setup waits for the exchange of the signer before, and a broken chip is told outside the chip lock`() {
        // Keep the old exchange open until setup contends for CHIP. A busy test worker can
        // miss the entire 20 ms SlowChip window when polling for a nonzero counter.
        val entered = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val old = SerialSigner(object : CarPlaySigner by SlowChip() {
            override fun sign(challenge: ByteArray): ByteArray {
                entered.countDown()
                finish.await()
                return challenge
            }
        }) {}
        val exchanging = Thread { old.sign(byteArrayOf(1)) }.apply { start() }
        var setupSawOverlap: Boolean? = null
        val setup = Thread { SerialSigner.alone { setupSawOverlap = finish.count != 0L } }
        try {
            assertTrue("old exchange entered", entered.await(3, TimeUnit.SECONDS))
            old.retire()
            setup.start()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (setup.isAlive && setup.state != Thread.State.BLOCKED && System.nanoTime() < deadline) Thread.sleep(1)
            assertEquals("setup waits on the old exchange", Thread.State.BLOCKED, setup.state)
        } finally {
            finish.countDown()
            exchanging.join(1_000)
            setup.join(1_000)
        }
        assertFalse("old exchange finished", exchanging.isAlive)
        assertFalse("new setup finished", setup.isAlive)
        assertEquals("the setup came after the exchange under way", false, setupSawOverlap)
        // The owner takes its own lock when told, and its setup holds that lock while it waits for the chip.
        var freeWhenTold: Boolean? = null
        val broken = SerialSigner(SlowChip(fail = true)) {
            val other = Thread { SerialSigner.alone {} }.apply { start() }
            other.join(1_000)
            freeWhenTold = !other.isAlive
        }
        repeat(SerialSigner.MAX_FAULTS) { runCatching { broken.sign(byteArrayOf(1)) } }
        assertEquals("the chip lock is free when the owner is told", true, freeWhenTold)
    }

    @Test
    fun `R4-10 a release takes only a signer of a setup that had begun when it was asked for`() {
        val e = SetupEpochs()
        val a = e.begin()
        e.own(a)
        val askedAtA = e.ceiling()
        // A setup that begins after the release was asked for takes the cached signer over: the late release leaves it.
        val b = e.begin()
        e.own(b)
        assertFalse(e.releases(askedAtA))
        assertTrue(e.releases(e.ceiling()))
        // A release asked for while a setup is under way (begun, not published yet) includes that setup.
        val c = e.begin()
        val askedDuringC = e.ceiling()
        e.own(c)
        assertTrue(e.releases(askedDuringC))
        // A failed setup takes a number and owns nothing: the signer stays the one before's.
        val owner = c
        e.begin()
        assertTrue(e.releases(owner))
    }

}
