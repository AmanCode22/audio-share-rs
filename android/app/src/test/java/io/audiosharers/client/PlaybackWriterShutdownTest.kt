package io.audiosharers.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class PlaybackWriterShutdownTest {
    @Test(timeout = 3000)
    fun disconnectWaitsForWriterBeforeReturning() {
        val entered = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val writer = Thread {
            entered.countDown()
            try {
                while (true) Thread.sleep(10000L)
            } catch (_: InterruptedException) {
                Thread.sleep(25L) // simulate native AudioTrack cleanup
            } finally {
                closed.countDown()
            }
        }
        writer.start()
        assertTrue(entered.await(1, TimeUnit.SECONDS))
        val cleared = AtomicInteger()
        PlaybackWriterShutdown.stopAndJoin(writer) { cleared.incrementAndGet() }
        assertEquals(1, cleared.get())
        assertEquals(0L, closed.count)
        assertFalse(writer.isAlive)
    }

    @Test(timeout = 3000)
    fun repeatedStopOnExitedWriterIsHarmless() {
        val writer = Thread {}
        writer.start()
        writer.join()
        val cleared = AtomicInteger()
        repeat(2) { PlaybackWriterShutdown.stopAndJoin(writer) { cleared.incrementAndGet() } }
        assertEquals(2, cleared.get())
        assertFalse(writer.isAlive)
    }
}
