package io.audiosharers.client

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.DataInputStream
import java.io.DataOutputStream
import java.nio.ByteBuffer
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** UI-facing playback state. */
sealed interface PlayerState {
    data object Idle : PlayerState
    data object Connecting : PlayerState
    data class Playing(
        val server: String,
        val format: String,
        val bufferedMs: Int,
        val bytesReceived: Long,
        val lostPackets: Long,
        val rttMs: Long?,
        val transport: String,
    ) : PlayerState

    data class Retrying(val reason: String, val attempt: Int) : PlayerState
    data class Failed(val reason: String) : PlayerState
}

/**
 * TCP control + UDP data client for the `ASR2` protocol, with an AudioTrack
 * sink, jitter buffering, loss accounting and RTT probing.
 */
class NetClient(
    private val host: String,
    private val port: Int,
    private val tcpData: Boolean,
    private val bufferMs: Int,
    private val volume: Float,
    private val loudnessGainMb: Int,
    private val onState: (PlayerState) -> Unit,
) {
    private val tag = "NetClient"
    // Updated at runtime by PlaybackService without restarting the session.
    @Volatile private var currentBoostMb = loudnessGainMb.coerceIn(0, 3000)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null

    private val bytesReceived = AtomicLong(0)
    /** Bytes written to AudioTrack, excluding network packets skipped to catch up. */
    private val writtenBytes = AtomicLong(0)
    private val lostPackets = AtomicLong(0)
    private val rttMs = AtomicLong(-1)
    private val lastSeq = AtomicInteger(-1)
    private val bufferedMs = AtomicInteger(0)

    @Volatile private var stopped = false
    @Volatile private var forceTcp = false
    private val lastAudioAtMs = AtomicLong(0)
    @Volatile private var activeSocket: Socket? = null
    @Volatile private var activeDatagram: DatagramSocket? = null
    private val writeLock = Any()

    private fun sendFrame(output: DataOutputStream, type: Int, flags: Int, payload: ByteArray) {
        // TCP control and periodic stats share one output stream. Without a
        // lock, concurrent frame writes corrupt the protocol framing.
        synchronized(writeLock) { Protocol.writeFrame(output, type, flags, payload) }
    }

    fun start() {
        if (job?.isActive == true) return
        stopped = false
        forceTcp = false
        onState(PlayerState.Connecting)
        job = scope.launch {
            var attempt = 0
            var backoff = 1500L
            while (!stopped && isActive) {
                try {
                    runOnce()
                    break // graceful end
                } catch (e: Exception) {
                    if (stopped) break
                    attempt += 1
                    onState(PlayerState.Retrying(e.message ?: e.javaClass.simpleName, attempt))
                    Log.w(tag, "disconnected: ${e.message}", e)
                    delay(backoff)
                    backoff = (backoff * 2).coerceAtMost(8000)
                }
            }
        }
    }

    fun stop() {
        stopped = true
        // Cancelling a coroutine does not interrupt Java blocking socket IO.
        // Close sockets so readFrame/receive terminate immediately.
        runCatching { activeSocket?.close() }
        runCatching { activeDatagram?.close() }
        // Don't call AudioTrack methods from the service/UI thread.
        // Its owner will stop the writer before releasing the track.
        job?.cancel()
        scope.cancel() // Also cancel UDP/stats child jobs on disconnect.
        job = null
        onState(PlayerState.Idle)
    }

    /** Live software boost; never creates or configures an AudioEffect. */
    fun updateBoost(gainMb: Int) {
        currentBoostMb = gainMb.coerceIn(0, 3000)
    }

    private fun emitPlaying(hello: Protocol.Hello) {
        if (stopped) return
        val formatName = when (hello.format.encoding) {
            Protocol.Encoding.S16LE -> "PCM 16-bit"
            Protocol.Encoding.F32LE -> "PCM float"
            else -> "PCM"
        }
        onState(
            PlayerState.Playing(
                server = hello.name,
                format = "${hello.format.sampleRate} Hz · ${hello.format.channels} ch · $formatName",
                bufferedMs = bufferedMs.get(),
                bytesReceived = bytesReceived.get(),
                lostPackets = lostPackets.get(),
                rttMs = rttMs.get().takeIf { it >= 0 },
                transport = if (tcpData || forceTcp) "TCP" else "UDP",
            )
        )
    }

    private fun runOnce() {
        val useTcpData = tcpData || forceTcp
        bytesReceived.set(0)
        writtenBytes.set(0)
        lostPackets.set(0)
        lastSeq.set(-1)
        rttMs.set(-1)
        Socket().use { socket ->
            activeSocket = socket
            socket.tcpNoDelay = true
            socket.connect(InetSocketAddress(host, port), 5000)
            socket.soTimeout = 15000

            val input = DataInputStream(socket.getInputStream().buffered())
            val output = DataOutputStream(socket.getOutputStream().buffered())

            // 1) Hello
            val (helloType, _, helloPayload) = Protocol.readFrame(input)
            if (helloType != Protocol.TYPE_HELLO) {
                throw Protocol.ProtocolException("expected Hello, got type $helloType")
            }
            val hello = Protocol.parseHello(helloPayload)
            Log.i(tag, "server '${hello.name}': ${hello.format.sampleRate} Hz, ${hello.format.channels} ch (block ${hello.blockMs} ms)")

            // 2) Start
            val (startFlags, startPayload) = Protocol.startFrame(useTcpData)
            sendFrame(output, Protocol.TYPE_START, startFlags, startPayload)

            // 3) Started (a Ping may race ahead of it — tolerate either order)
            var session = -1
            var registrationCookie = ByteArray(0)
            while (true) {
                val (t, _, p) = Protocol.readFrame(input)
                when (t) {
                    Protocol.TYPE_STARTED -> {
                        session = Protocol.startedSession(p)
                        registrationCookie = Protocol.startedCookie(p)
                        break
                    }
                    Protocol.TYPE_PING -> {
                        if (p.size == 8) sendFrame(output, Protocol.TYPE_PONG, 0, p)
                    }
                    else -> Log.d(tag, "ignoring frame type $t during handshake")
                }
            }
            Log.i(tag, "playing — session $session, ${if (useTcpData) "TCP" else "UDP"} mode")

            // 4) Audio sink
            lastAudioAtMs.set(SystemClock.elapsedRealtime())
            val track = buildTrack(hello.format) ?: throw Protocol.ProtocolException("unsupported audio format")
            try {
                // SoftwareBoost processes PCM on the playback thread.
                // Optional Android effect engines must not block connection.
                track.play()

                // Separate network reception from blocking Android audio output.
                // Keep a short freshness-first buffer to prevent delayed playback
                // after a slow AudioTrack write or scheduling hiccup.
                val queueMs = (bufferMs / 2).coerceIn(30, 80)
                val queuePackets = (hello.format.bytesPerSecond.toLong() * queueMs /
                    (1000L * Protocol.MTU_DATA_MAX)).toInt().coerceIn(4, 16)
                val audioQueue = LatestAudioQueue(queuePackets)
                val writer = startPlaybackWriter(track, hello.format, audioQueue)

                // Data path: UDP receiver or TCP audio reader.
                val udpTask = if (!useTcpData) {
                    launchUdp(session, audioQueue, hello, registrationCookie)
                } else null

                val statsTask = launchStats(output, hello)
                try {
                    // TCP loop: control frames (+ audio when tcpData).
                    while (!stopped) {
                        val (t, _, p) = Protocol.readFrame(input)
                        when (t) {
                            Protocol.TYPE_AUDIO -> {
                                if (useTcpData) {
                                    val seq = Protocol.tcpAudioSeq(p)
                                    val pcm = Protocol.tcpAudioPcm(p)
                                    if (pcm.isNotEmpty() && pcm.size % hello.format.bytesPerFrame == 0) {
                                        bytesReceived.addAndGet(pcm.size.toLong())
                                        lastAudioAtMs.set(SystemClock.elapsedRealtime())
                                        audioQueue.offer(seq, pcm)
                                    }
                                }
                            }
                            Protocol.TYPE_PING -> {
                                if (p.size == 8) sendFrame(output, Protocol.TYPE_PONG, 0, p)
                            }
                            Protocol.TYPE_STATS -> {
                                // No UDP audio for several seconds usually means a
                                // filtered datagram path. Reconnect in TCP mode.
                                if (!useTcpData && SystemClock.elapsedRealtime() - lastAudioAtMs.get() > 7_000) {
                                    forceTcp = true
                                    throw Protocol.ProtocolException("UDP unavailable — switching to TCP")
                                }
                                if (p.size == 8) {
                                    val sent = ByteBufferCompat.getLong(p)
                                    rttMs.set(SystemClock.elapsedRealtime() - sent)
                                }
                                emitPlaying(hello)
                            }
                            Protocol.TYPE_STOP -> return
                        }
                    }
                } finally {
                    udpTask?.cancel()
                    statsTask.cancel()
                    // A timed join is unsafe: AudioTrack.release() must never
                    // race with an outstanding write on another thread.
                    PlaybackWriterShutdown.stopAndJoin(writer) { audioQueue.clear() }
                    if (audioQueue.droppedPackets() > 0) {
                        Log.w(tag, "Dropped ${audioQueue.droppedPackets()} stale playback packets")
                    }
                }
            } finally {
                // Only the session-owner thread releases AudioTrack, AFTER
                // PlaybackWriterShutdown has joined its writer thread.
                runCatching { track.pause() }
                runCatching { track.flush() }
                runCatching { enhancer?.release() }
                runCatching { track.release() }
            }
        }
        activeSocket = null
    }

    private fun launchStats(output: DataOutputStream, hello: Protocol.Hello): Job =
        scope.launch {
            var nextProbe = 0L
            while (!stopped && isActive) {
                val now = SystemClock.elapsedRealtime()
                if (now >= nextProbe) {
                    try {
                        val probe = ByteBuffer.allocate(8).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                            .putLong(now).array()
                        sendFrame(output, Protocol.TYPE_STATS, 0, probe)
                    } catch (e: Exception) {
                        Log.d(tag, "stats probe failed: ${e.message}")
                    }
                    nextProbe = now + 3000L
                }
                emitPlaying(hello)
                delay(500L) // update UI twice per second, not for each packet
            }
        }

    private fun launchUdp(session: Int, queue: LatestAudioQueue, hello: Protocol.Hello, cookie: ByteArray): Job =
        scope.launch {
            var thisSocket: DatagramSocket? = null
            try {
                DatagramSocket().use { sock ->
                    thisSocket = sock
                activeDatagram = sock
                sock.reuseAddress = true
                val addr = InetAddress.getByName(host)
                val token = Protocol.udpRegistration(session, cookie)

                // keepalive + receive loop
                var lastKeepalive = 0L
                val buf = ByteArray(2048)
                val packet = DatagramPacket(buf, buf.size)
                sock.soTimeout = 20
                val reorder = PacketReorder(window = 8, waitMs = 20L)
                while (!stopped && isActive) {
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastKeepalive >= 1000) {
                        sock.send(DatagramPacket(token, token.size, addr, port))
                        lastKeepalive = now
                    }
                    try {
                        // DatagramPacket.length is overwritten with the size
                        // received, so reset capacity before the next receive.
                        packet.length = buf.size
                        sock.receive(packet)
                    } catch (_: SocketTimeoutException) {
                        for ((seq, bytes) in reorder.tick(SystemClock.elapsedRealtime())) {
                            queue.offer(seq, bytes)
                        }
                        lostPackets.set(reorder.lost)
                        continue
                    }
                    val parsed = Protocol.udpAudio(buf.copyOf(packet.length)) ?: continue
                    val (s, seq, pcm) = parsed
                    if (s != session) continue
                    // loss accounting
                    if (pcm.isEmpty() || pcm.size % hello.format.bytesPerFrame != 0) continue
                    bytesReceived.addAndGet(pcm.size.toLong())
                    lastAudioAtMs.set(SystemClock.elapsedRealtime())
                    for ((packetSeq, bytes) in reorder.offer(seq, pcm, SystemClock.elapsedRealtime())) {
                        queue.offer(packetSeq, bytes)
                    }
                    lostPackets.set(reorder.lost)
                }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                // Closing a UDP socket on Disconnect raises SocketException.
                // An uncaught child exception in a SupervisorJob can crash
                // Android via its default coroutine exception handler.
                if (!stopped && isActive) {
                    Log.w(tag, "UDP receiver failed; reconnecting", e)
                    runCatching { activeSocket?.close() }
                }
            } finally {
                if (activeDatagram === thisSocket) activeDatagram = null
            }
        }

    /** Keep AudioTrack writes off the UDP receive coroutine. */
    private fun startPlaybackWriter(
        track: AudioTrack,
        format: Protocol.AudioFormat,
        queue: LatestAudioQueue,
    ): Thread = Thread({
        while (!stopped && !Thread.currentThread().isInterrupted) {
            try {
                val packet = queue.poll(50L) ?: continue
                writePcm(track, packet.first, packet.second, format)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            } catch (e: Exception) {
                if (!stopped) {
                    Log.e(tag, "Android audio output failed", e)
                    runCatching { activeSocket?.close() }
                }
                break
            }
        }
    }, "ash-audio-output").apply {
        isDaemon = true
        start()
    }

    /** Write complete PCM frames on the dedicated audio thread. */
    private fun writePcm(track: AudioTrack, seq: Int, pcm: ByteArray, format: Protocol.AudioFormat) {
        // Float AudioTrack requires a direct ByteBuffer (byte[] writes can
        // return ERROR_BAD_VALUE). Handle short writes in either format.
        // Compute gain for each packet so slider changes take effect live.
        val playbackPcm = SoftwareBoost.apply(
            pcm, format.encoding == Protocol.Encoding.F32LE, currentBoostMb
        )
        var offset = 0
        val direct = if (format.encoding == Protocol.Encoding.F32LE) {
            ByteBuffer.allocateDirect(playbackPcm.size).order(java.nio.ByteOrder.LITTLE_ENDIAN).apply {
                put(playbackPcm)
                flip()
            }
        } else null
        while (offset < playbackPcm.size && !stopped && !Thread.currentThread().isInterrupted) {
            val count = if (direct != null) {
                track.write(direct, playbackPcm.size - offset, AudioTrack.WRITE_NON_BLOCKING)
            } else {
                track.write(playbackPcm, offset, playbackPcm.size - offset, AudioTrack.WRITE_NON_BLOCKING)
            }
            // Nonblocking writes return 0 when the speaker buffer is full.
            // Yield instead of treating this normal condition as a fatal error.
            if (count < 0) throw Protocol.ProtocolException("AudioTrack write failed: $count")
            if (count == 0) {
                Thread.sleep(2L) // interruptible: Disconnect can stop promptly
                continue
            }
            offset += count
            writtenBytes.addAndGet(count.toLong())
        }
        if (stopped || Thread.currentThread().isInterrupted) return
        // Report actual queued duration rather than fixed buffer capacity.
        val writtenFrames = writtenBytes.get() / format.bytesPerFrame
        val playedFrames = track.playbackHeadPosition.toLong() and 0xFFFF_FFFFL
        val queued = (writtenFrames - playedFrames).coerceIn(0L, track.bufferSizeInFrames.toLong())
        bufferedMs.set((queued * 1000 / format.sampleRate).toInt())
    }

    private fun buildTrack(format: Protocol.AudioFormat): AudioTrack? {
        val encoding = when (format.encoding) {
            Protocol.Encoding.S16LE -> AudioFormat.ENCODING_PCM_16BIT
            Protocol.Encoding.F32LE -> AudioFormat.ENCODING_PCM_FLOAT
            else -> return null
        }
        val channelMask = when (format.channels) {
            1 -> AudioFormat.CHANNEL_OUT_MONO
            2 -> AudioFormat.CHANNEL_OUT_STEREO
            3 -> AudioFormat.CHANNEL_OUT_STEREO or AudioFormat.CHANNEL_OUT_FRONT_CENTER
            4 -> AudioFormat.CHANNEL_OUT_QUAD
            5 -> AudioFormat.CHANNEL_OUT_QUAD or AudioFormat.CHANNEL_OUT_FRONT_CENTER
            6 -> AudioFormat.CHANNEL_OUT_5POINT1
            7 -> AudioFormat.CHANNEL_OUT_5POINT1 or AudioFormat.CHANNEL_OUT_BACK_CENTER
            8 -> AudioFormat.CHANNEL_OUT_7POINT1_SURROUND
            else -> return null
        }
        val minBuffer = AudioTrack.getMinBufferSize(format.sampleRate, channelMask, encoding)
        if (minBuffer <= 0) return null
        // Scale the buffer toward the requested latency target.
        val targetBytes = format.bytesPerSecond * bufferMs / 1000
        val size = (targetBytes.coerceAtLeast(minBuffer)).coerceAtMost(minBuffer * 8)
        return AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(encoding)
                    .setChannelMask(channelMask)
                    .setSampleRate(format.sampleRate)
                    .build()
            )
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(size)
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            .build()
            .also { it.setVolume(volume.coerceIn(0f, 1f)) }
    }

    private object ByteBufferCompat {
        fun getLong(bytes: ByteArray): Long =
            java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN).long
    }
}
