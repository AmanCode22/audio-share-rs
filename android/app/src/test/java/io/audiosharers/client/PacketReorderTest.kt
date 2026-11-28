package io.audiosharers.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PacketReorderTest {
    @Test fun outOfOrderDelivery() {
        val queue = PacketReorder()
        assertEquals(listOf(10), queue.offer(10, byteArrayOf(1), 0).map { it.first })
        assertTrue(queue.offer(12, byteArrayOf(3), 1).isEmpty())
        assertEquals(listOf(11, 12), queue.offer(11, byteArrayOf(2), 2).map { it.first })
        assertEquals(0L, queue.lost)
    }

    @Test fun recoversFromGap() {
        val queue = PacketReorder()
        queue.offer(4, byteArrayOf(0), 0)
        queue.offer(6, byteArrayOf(1), 1)
        assertEquals(listOf(6), queue.tick(22).map { it.first })
        assertEquals(1L, queue.lost)
        assertTrue(queue.offer(5, byteArrayOf(1), 30).isEmpty())
        assertEquals(1L, queue.duplicates)
    }

    @Test fun sequenceWraps() {
        val queue = PacketReorder()
        queue.offer(-1, byteArrayOf(0), 0)
        queue.offer(1, byteArrayOf(1), 1)
        assertEquals(listOf(0, 1), queue.offer(0, byteArrayOf(0), 2).map { it.first })
    }
}
