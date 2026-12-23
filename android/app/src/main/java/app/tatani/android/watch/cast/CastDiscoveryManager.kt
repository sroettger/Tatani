package app.tatani.android.watch.cast

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.nio.charset.StandardCharsets
import kotlin.coroutines.resume

data class CastLanDevice(
    val id: String,
    val friendlyName: String,
    val modelName: String,
    val receiverApp: String?,
    val host: String,
    val port: Int = 8009,
)

/**
 * Discovers Chromecast devices on the local Wi-Fi network via Android `NsdManager` (`_googlecast._tcp.`).
 * Serializes `resolveService` calls through a coroutine queue so older Android versions never fail
 * with `FAILURE_ALREADY_ACTIVE`, and acquires a scoped `MulticastLock` only while scanning.
 */
class CastDiscoveryManager(
    context: Context,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) {
    private val appContext = context.applicationContext
    private val nsdManager = appContext.getSystemService(Context.NSD_SERVICE) as? NsdManager
    private val wifiManager = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager

    private val _devices = MutableStateFlow<List<CastLanDevice>>(emptyList())
    val devices: StateFlow<List<CastLanDevice>> = _devices.asStateFlow()

    private val _scanning = MutableStateFlow(false)
    val scanning: StateFlow<Boolean> = _scanning.asStateFlow()

    private var multicastLock: WifiManager.MulticastLock? = null
    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private var resolveQueue: Channel<NsdServiceInfo>? = null
    private var resolveJob: Job? = null

    @Synchronized
    fun startDiscovery() {
        if (_scanning.value) return
        val manager = nsdManager ?: return

        runCatching {
            val lock = wifiManager?.createMulticastLock("tatani_cast_mdns")?.apply {
                setReferenceCounted(false)
                acquire()
            }
            multicastLock = lock
        }

        val queue = Channel<NsdServiceInfo>(Channel.BUFFERED)
        resolveQueue = queue
        resolveJob = scope.launch {
            for (serviceInfo in queue) {
                val resolved = withTimeoutOrNull(2_500L) {
                    resolveSingleService(manager, serviceInfo)
                }
                if (resolved != null) {
                    val parsed = toCastLanDevice(resolved)
                    if (parsed != null) {
                        _devices.update { list ->
                            val filtered = list.filterNot { it.id == parsed.id || it.host == parsed.host }
                            (filtered + parsed).sortedBy { it.friendlyName.lowercase() }
                        }
                    }
                }
            }
        }

        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {
                _scanning.value = true
            }

            override fun onServiceFound(service: NsdServiceInfo) {
                if (service.serviceType.contains("_googlecast._tcp", ignoreCase = true)) {
                    queue.trySend(service)
                }
            }

            override fun onServiceLost(service: NsdServiceInfo) {
                val lostName = service.serviceName
                _devices.update { list ->
                    list.filterNot { it.id == lostName }
                }
            }

            override fun onDiscoveryStopped(serviceType: String) {
                _scanning.value = false
            }

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                _scanning.value = false
                stopDiscovery()
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                _scanning.value = false
            }
        }

        discoveryListener = listener
        runCatching {
            manager.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
            _scanning.value = true
        }.onFailure {
            stopDiscovery()
        }
    }

    @Synchronized
    fun stopDiscovery() {
        val manager = nsdManager
        val listener = discoveryListener
        discoveryListener = null
        if (manager != null && listener != null) {
            runCatching { manager.stopServiceDiscovery(listener) }
        }
        resolveQueue?.close()
        resolveQueue = null
        resolveJob?.cancel()
        resolveJob = null
        runCatching {
            if (multicastLock?.isHeld == true) {
                multicastLock?.release()
            }
        }
        multicastLock = null
        _scanning.value = false
    }

    private suspend fun resolveSingleService(
        manager: NsdManager,
        info: NsdServiceInfo,
    ): NsdServiceInfo? = suspendCancellableCoroutine { cont ->
        @Suppress("DEPRECATION")
        runCatching {
            manager.resolveService(
                info,
                object : NsdManager.ResolveListener {
                    override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                        if (cont.isActive) cont.resume(null)
                    }

                    override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                        if (cont.isActive) cont.resume(serviceInfo)
                    }
                }
            )
        }.onFailure {
            if (cont.isActive) cont.resume(null)
        }
    }

    private fun toCastLanDevice(info: NsdServiceInfo): CastLanDevice? {
        @Suppress("DEPRECATION")
        val hostAddr = info.host ?: return null
        val hostIp = hostAddr.hostAddress?.takeIf { it.isNotBlank() } ?: return null
        if (!hostAddr.isSiteLocalAddress && !hostAddr.isLinkLocalAddress && !hostAddr.isLoopbackAddress) {
            return null
        }

        val attrs = runCatching { info.attributes }.getOrNull().orEmpty()
        fun txt(key: String): String? =
            attrs[key]?.let { String(it, StandardCharsets.UTF_8).trim() }?.takeIf { it.isNotEmpty() }

        val friendly = txt("fn") ?: info.serviceName.substringBefore("._googlecast").ifBlank { hostIp }
        val model = txt("md") ?: "Chromecast"
        val deviceId = txt("id") ?: info.serviceName.ifBlank { hostIp }
        val appStatus = txt("rs")

        return CastLanDevice(
            id = deviceId,
            friendlyName = friendly,
            modelName = model,
            receiverApp = appStatus,
            host = hostIp,
            port = if (info.port > 0) info.port else 8009,
        )
    }

    companion object {
        const val SERVICE_TYPE = "_googlecast._tcp."
    }
}
