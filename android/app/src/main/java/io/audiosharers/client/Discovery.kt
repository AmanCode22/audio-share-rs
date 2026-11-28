package io.audiosharers.client

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.SystemClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean

/** Discover ASR2 hosts on LAN via Android NSD/mDNS. */
object Discovery {
    private const val SERVICE_TYPE = "_audiosharers._tcp."
    data class Server(val name: String, val host: String, val port: Int)

    suspend fun browse(context: Context, timeoutMs: Long): List<Server> =
        withContext(Dispatchers.IO) {
            val appContext = context.applicationContext
            val nsd = appContext.getSystemService(Context.NSD_SERVICE) as NsdManager
            val wifi = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            val lock = wifi?.createMulticastLock("audio-share-nsd")
            lock?.setReferenceCounted(false)
            runCatching { lock?.acquire() }

            val found = LinkedHashMap<String, Server>()
            val pending = ConcurrentLinkedQueue<NsdServiceInfo>()
            val resolving = AtomicBoolean(false)
            val finished = AtomicBoolean(false)

            // Older Android NSD implementations reject concurrent resolveService
            // requests. Resolve discoveries serially, never block a binder thread.
            fun resolveNext() {
                if (!resolving.compareAndSet(false, true)) return
                val next = pending.poll()
                if (next == null) {
                    resolving.set(false)
                    if (pending.isNotEmpty()) resolveNext()
                    return
                }
                try {
                    nsd.resolveService(next, object : NsdManager.ResolveListener {
                        override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {
                            resolving.set(false)
                            resolveNext()
                        }
                        override fun onServiceResolved(info: NsdServiceInfo) {
                            val address = info.host?.hostAddress
                            if (address != null && info.port in 1..65535) {
                                synchronized(found) {
                                    found["$address:${info.port}"] = Server(
                                        info.serviceName ?: "Audio Share",
                                        address, info.port,
                                    )
                                }
                            }
                            resolving.set(false)
                            resolveNext()
                        }
                    })
                } catch (_: Exception) {
                    resolving.set(false)
                    resolveNext()
                }
            }

            val listener = object : NsdManager.DiscoveryListener {
                override fun onDiscoveryStarted(serviceType: String) {}
                override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                    finished.set(true)
                }
                override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
                override fun onDiscoveryStopped(serviceType: String) {}
                override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                    if (!finished.get()) {
                        pending.offer(serviceInfo)
                        resolveNext()
                    }
                }
                override fun onServiceLost(serviceInfo: NsdServiceInfo) {}
            }

            try {
                nsd.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
                val deadline = SystemClock.elapsedRealtime() + timeoutMs.coerceAtLeast(0)
                while (SystemClock.elapsedRealtime() < deadline && !finished.get()) {
                    delay(100) // cancellable, unlike Thread.sleep
                }
                synchronized(found) { found.values.toList() }
            } finally {
                finished.set(true)
                runCatching { nsd.stopServiceDiscovery(listener) }
                runCatching { if (lock?.isHeld == true) lock.release() }
            }
        }
}
