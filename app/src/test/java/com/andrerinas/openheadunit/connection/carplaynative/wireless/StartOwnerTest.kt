package com.andrerinas.openheadunit.connection.carplaynative.wireless

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class StartOwnerTest {
    @Test
    fun `a start that a stop overtook publishes nothing`() {
        val owner = StartOwner()
        val started = owner.generation.get()
        owner.stop()
        var published: String? = null
        assertFalse(owner.commit(started, "listener") { published = it })
        assertNull(published)
    }

    @Test
    fun `an old start cannot publish over a newer one`() {
        val owner = StartOwner()
        val old = owner.generation.get()
        owner.stop()
        val new = owner.generation.get()
        var published: String? = null
        assertTrue(owner.commit(new, "new") { published = it })
        assertFalse(owner.commit(old, "old") { published = it })
        assertEquals("new", published)
    }

    @Test
    fun `a stop waits until a publish under way is through, so it sees what was published`() {
        val owner = StartOwner()
        val started = owner.generation.get()
        val inside = CountDownLatch(1)
        val go = CountDownLatch(1)
        var published: String? = null
        val starter = Thread {
            owner.commit(started, "server") { inside.countDown(); go.await(); published = it }
        }.apply { start() }
        assertTrue(inside.await(2, TimeUnit.SECONDS))
        var seen: String? = "not yet"
        val stopper = Thread { owner.stop(); seen = published }.apply { start() }
        Thread.sleep(50)
        assertTrue(stopper.isAlive)
        go.countDown()
        starter.join(2_000)
        stopper.join(2_000)
        assertEquals("server", seen)
    }

    @Test
    fun `a missing group is tried every few seconds for two minutes, then once a minute`() {
        assertEquals(5_000L, CarPlayWirelessManager.groupRetryPause(0))
        assertEquals(5_000L, CarPlayWirelessManager.groupRetryPause(119_999))
        assertEquals(60_000L, CarPlayWirelessManager.groupRetryPause(120_000))
    }
}
