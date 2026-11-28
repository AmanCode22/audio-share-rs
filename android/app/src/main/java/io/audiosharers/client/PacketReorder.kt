package io.audiosharers.client

/**
 * Small bounded UDP reorder queue. All calls originate on the single UDP
 * receiver coroutine, so no locks are needed. Sequence arithmetic is unsigned
 * and remains correct when the 32-bit counter wraps.
 */
internal class PacketReorder(
    private val window: Int = 8,
    private val waitMs: Long = 20L,
) {
    private var next: Int? = null
    private val pending = HashMap<Int, ByteArray>()
    private var gapSince: Long? = null
    var lost: Long = 0L
        private set
    var duplicates: Long = 0L
        private set

    private fun distance(a: Int, b: Int): Long = (a.toLong() - b.toLong()) and 0xFFFF_FFFFL

    fun offer(seq: Int, pcm: ByteArray, now: Long): List<Pair<Int, ByteArray>> {
        if (next == null) next = seq
        val diff = distance(seq, next!!)
        if (diff >= 0x8000_0000L) {
            duplicates++
            return emptyList()
        }
        if (diff > 2048L) {
            lost += pending.size
            pending.clear()
            next = seq
            gapSince = null
        }
        if (pending.putIfAbsent(seq, pcm) != null) duplicates++
        val ordered = drain(now).toMutableList()
        if (pending.size >= window.coerceIn(2, 64)) ordered.addAll(skipGap(now))
        return ordered
    }

    fun tick(now: Long): List<Pair<Int, ByteArray>> =
        if (gapSince != null && now - gapSince!! >= waitMs) skipGap(now) else emptyList()

    private fun drain(now: Long): List<Pair<Int, ByteArray>> {
        val out = ArrayList<Pair<Int, ByteArray>>()
        while (true) {
            val seq = next ?: break
            val sample = pending.remove(seq) ?: break
            out.add(seq to sample)
            next = seq + 1
        }
        if (pending.isEmpty()) gapSince = null
        else if (gapSince == null) gapSince = now
        return out
    }

    private fun skipGap(now: Long): List<Pair<Int, ByteArray>> {
        val expected = next ?: return emptyList()
        val closest = pending.keys.map { it to distance(it, expected) }
            .filter { it.second < 0x8000_0000L }
            .minByOrNull { it.second } ?: return emptyList()
        lost += closest.second
        next = closest.first
        gapSince = null
        return drain(now)
    }
}
