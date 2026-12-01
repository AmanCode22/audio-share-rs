package io.audiosharers.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LatestAudioQueueTest {
    @Test
    fun `oldest packet is dropped when the consumer is slow`() {
        val queue = LatestAudioQueue(4)
        for (seq in 1..7) queue.offer(seq, byteArrayOf(seq.toByte()))
        assertEquals(3L, queue.droppedPackets())
        assertEquals(listOf(4, 5, 6, 7), (1..4).mapNotNull { queue.poll(1)?.first })
        assertNull(queue.poll(1))
    }

    @Test
    fun `no packet is dropped under light load`() {
        val queue = LatestAudioQueue(8)
        queue.offer(11, byteArrayOf(9))
        queue.offer(12, byteArrayOf(10))
        assertEquals(11, queue.poll(1)?.first)
        assertEquals(12, queue.poll(1)?.first)
        assertEquals(0L, queue.droppedPackets())
    }

    @Test
    fun `clear removes buffered stale audio`() {
        val queue = LatestAudioQueue(8)
        queue.offer(1, byteArrayOf(1))
        queue.clear()
        assertEquals(0, queue.pendingPackets())
    }
}
