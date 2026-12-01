package io.audiosharers.client

import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Small, thread-safe, freshness-first queue between the network receiver and
 * AudioTrack. A slow speaker must never block UDP reception or make old audio
 * accumulate indefinitely.
 *
 * The producer always returns immediately. When full, the oldest PCM packet is
 * discarded so a short scheduling hiccup does not turn into seconds of delay.
 */
internal class LatestAudioQueue(capacityPackets: Int) {
    private val packets = ArrayBlockingQueue<Pair<Int, ByteArray>>(capacityPackets.coerceIn(4, 32))
    private val dropped = AtomicLong(0)

    fun offer(seq: Int, pcm: ByteArray) {
        if (pcm.isEmpty()) return
        val packet = seq to pcm
        if (!packets.offer(packet)) {
            if (packets.poll() != null) dropped.incrementAndGet()
            // Only one data-path producer should be running per session.
            if (!packets.offer(packet)) dropped.incrementAndGet()
        }
    }

    @Throws(InterruptedException::class)
    fun poll(timeoutMs: Long): Pair<Int, ByteArray>? =
        packets.poll(timeoutMs, TimeUnit.MILLISECONDS)

    fun clear() = packets.clear()
    fun pendingPackets(): Int = packets.size
    fun droppedPackets(): Long = dropped.get()
}
