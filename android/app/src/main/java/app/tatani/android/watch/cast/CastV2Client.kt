package app.tatani.android.watch.cast

import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

enum class CastConnectionPhase {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
    ERROR,
}

data class CastSessionState(
    val phase: CastConnectionPhase = CastConnectionPhase.DISCONNECTED,
    val deviceName: String? = null,
    val host: String? = null,
    val port: Int = 8009,
    val appDisplayName: String? = null,
    val transportId: String? = null,
    val supportsMediaNamespace: Boolean = false,
    val mediaSessionId: Long? = null,
    val playerState: String = "IDLE",
    val currentTimeSec: Double = 0.0,
    val durationSec: Double? = null,
    val playbackRate: Double = 1.0,
    val mediaTitle: String? = null,
    val seriesTitle: String? = null,
    val episodeNumber: Int? = null,
    val updatedAtElapsedMs: Long = 0L,
    val drmTimeHidden: Boolean = false,
    val errorMessage: String? = null,
) {
    val isConnected: Boolean
        get() = phase == CastConnectionPhase.CONNECTED

    val canControlMedia: Boolean
        get() = isConnected && !transportId.isNullOrBlank() && mediaSessionId != null
}

/**
 * Native LAN Cast v2 TLS client (`:8009`) capable of attaching passively to any active Chromecast
 * receiver session (Crunchyroll, Netflix, Plex, Jellyfin, YouTube), reading live `MEDIA_STATUS`
 * updates, and sending `PAUSE`, `PLAY`, and `SEEK` commands without external servers.
 */
class CastV2Client(
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val elapsedClockMs: () -> Long = { SystemClock.elapsedRealtime() },
) {
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    private val requestSeq = AtomicInteger(1)
    private val _state = MutableStateFlow(CastSessionState())
    val state: StateFlow<CastSessionState> = _state.asStateFlow()

    @Volatile
    private var activeSocket: SSLSocket? = null

    @Volatile
    private var activeOutput: OutputStream? = null

    private var connectionJob: Job? = null
    private var connectedTransportId: String? = null
    private var zeroTimePlayingStreak = 0

    fun connect(host: String, port: Int = 8009, deviceName: String = host) {
        val cleanHost = host.trim()
        if (cleanHost.isEmpty()) return
        disconnect()

        _state.value = CastSessionState(
            phase = CastConnectionPhase.CONNECTING,
            deviceName = deviceName,
            host = cleanHost,
            port = port,
        )

        connectionJob = scope.launch {
            var socket: SSLSocket? = null
            try {
                val inet = InetAddress.getByName(cleanHost)
                if (!isPrivateLanAddress(inet)) {
                    throw IOException("Refusing Cast TLS connection to non-LAN IP ($cleanHost)")
                }

                val sslSocket = createLanCastSslSocket(inet, port)
                socket = sslSocket
                activeSocket = sslSocket
                val out = sslSocket.outputStream
                val inp = sslSocket.inputStream
                activeOutput = out
                connectedTransportId = null
                zeroTimePlayingStreak = 0

                // 1. Virtual connection to receiver-0 + initial receiver status probe
                sendFrameInternal(
                    out = out,
                    destinationId = CastWireMessage.RECEIVER_DEST_ID,
                    namespace = CastWireMessage.NS_CONNECTION,
                    payload = """{"type":"CONNECT","origin":{},"userAgent":"TataniWatch/2.0"}""",
                )
                sendFrameInternal(
                    out = out,
                    destinationId = CastWireMessage.RECEIVER_DEST_ID,
                    namespace = CastWireMessage.NS_RECEIVER,
                    payload = buildJsonObject {
                        put("type", "GET_STATUS")
                        put("requestId", requestSeq.getAndIncrement())
                    }.toString(),
                )

                _state.update {
                    it.copy(
                        phase = CastConnectionPhase.CONNECTED,
                        errorMessage = null,
                        updatedAtElapsedMs = elapsedClockMs(),
                    )
                }

                // 2. Heartbeat (5s) + gentle drift-guard media status poll (3s)
                val tickerJob = launch {
                    var tick = 0
                    while (isActive) {
                        delay(1_000L)
                        tick++
                        if (tick % 5 == 0) {
                            runCatching {
                                sendFrameInternal(
                                    out = out,
                                    destinationId = CastWireMessage.RECEIVER_DEST_ID,
                                    namespace = CastWireMessage.NS_HEARTBEAT,
                                    payload = """{"type":"PING"}""",
                                )
                            }
                        }
                        if (tick % 3 == 0) {
                            val tId = _state.value.transportId
                            if (!tId.isNullOrBlank() && _state.value.supportsMediaNamespace) {
                                runCatching {
                                    sendFrameInternal(
                                        out = out,
                                        destinationId = tId,
                                        namespace = CastWireMessage.NS_MEDIA,
                                        payload = buildJsonObject {
                                            put("type", "GET_STATUS")
                                            put("requestId", requestSeq.getAndIncrement())
                                        }.toString(),
                                    )
                                }
                            } else if (tick % 6 == 0) {
                                runCatching {
                                    sendFrameInternal(
                                        out = out,
                                        destinationId = CastWireMessage.RECEIVER_DEST_ID,
                                        namespace = CastWireMessage.NS_RECEIVER,
                                        payload = buildJsonObject {
                                            put("type", "GET_STATUS")
                                            put("requestId", requestSeq.getAndIncrement())
                                        }.toString(),
                                    )
                                }
                            }
                        }
                    }
                }

                // 3. Read loop
                try {
                    while (isActive) {
                        val frame = CastProtoFrame.readFramedMessage(inp) ?: break
                        handleIncomingFrame(out, frame)
                    }
                } finally {
                    tickerJob.cancel()
                }

                if (isActive) {
                    _state.update {
                        it.copy(
                            phase = CastConnectionPhase.DISCONNECTED,
                            mediaSessionId = null,
                            transportId = null,
                        )
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Throwable) {
                _state.update {
                    it.copy(
                        phase = CastConnectionPhase.ERROR,
                        errorMessage = e.message ?: "Chromecast connection lost",
                        mediaSessionId = null,
                        transportId = null,
                    )
                }
            } finally {
                activeOutput = null
                activeSocket = null
                connectedTransportId = null
                runCatching { socket?.close() }
            }
        }
    }

    fun disconnect() {
        connectionJob?.cancel()
        connectionJob = null
        val sock = activeSocket
        activeOutput = null
        activeSocket = null
        connectedTransportId = null
        runCatching { sock?.close() }
        _state.value = CastSessionState(phase = CastConnectionPhase.DISCONNECTED)
    }

    suspend fun pause(): Boolean = sendMediaCommand { sessionId ->
        buildJsonObject {
            put("type", "PAUSE")
            put("mediaSessionId", sessionId)
            put("requestId", requestSeq.getAndIncrement())
        }.toString()
    }

    suspend fun play(): Boolean = sendMediaCommand { sessionId ->
        buildJsonObject {
            put("type", "PLAY")
            put("mediaSessionId", sessionId)
            put("requestId", requestSeq.getAndIncrement())
        }.toString()
    }

    suspend fun togglePlayPause(): Boolean {
        return if (_state.value.playerState == "PLAYING" || _state.value.playerState == "BUFFERING") {
            pause()
        } else {
            play()
        }
    }

    suspend fun seek(positionSeconds: Double, resumePlay: Boolean = true): Boolean =
        sendMediaCommand { sessionId ->
            buildJsonObject {
                put("type", "SEEK")
                put("mediaSessionId", sessionId)
                put("currentTime", positionSeconds.coerceAtLeast(0.0))
                if (resumePlay) {
                    put("resumeState", "PLAYBACK_START")
                }
                put("requestId", requestSeq.getAndIncrement())
            }.toString()
        }

    private suspend fun sendMediaCommand(buildJson: (mediaSessionId: Long) -> String): Boolean =
        withContext(Dispatchers.IO) {
            val st = _state.value
            val out = activeOutput ?: return@withContext false
            val tId = st.transportId ?: return@withContext false
            val sessionId = st.mediaSessionId ?: return@withContext false
            runCatching {
                sendFrameInternal(
                    out = out,
                    destinationId = tId,
                    namespace = CastWireMessage.NS_MEDIA,
                    payload = buildJson(sessionId),
                )
                true
            }.getOrDefault(false)
        }

    private fun handleIncomingFrame(out: OutputStream, frame: CastWireMessage) {
        if (frame.payloadType != CastWireMessage.PAYLOAD_STRING || frame.payloadUtf8.isBlank()) return

        when (frame.namespace) {
            CastWireMessage.NS_HEARTBEAT -> {
                val msgType = runCatching {
                    json.parseToJsonElement(frame.payloadUtf8).jsonObject["type"]?.jsonPrimitive?.contentOrNull
                }.getOrNull()
                if (msgType == "PING") {
                    runCatching {
                        sendFrameInternal(
                            out = out,
                            destinationId = frame.sourceId.ifBlank { CastWireMessage.RECEIVER_DEST_ID },
                            namespace = CastWireMessage.NS_HEARTBEAT,
                            payload = """{"type":"PONG"}""",
                        )
                    }
                }
            }

            CastWireMessage.NS_CONNECTION -> {
                val msgType = runCatching {
                    json.parseToJsonElement(frame.payloadUtf8).jsonObject["type"]?.jsonPrimitive?.contentOrNull
                }.getOrNull()
                if (msgType == "CLOSE" && frame.sourceId == connectedTransportId) {
                    connectedTransportId = null
                    _state.update {
                        it.copy(
                            transportId = null,
                            mediaSessionId = null,
                            playerState = "IDLE",
                            drmTimeHidden = false,
                        )
                    }
                }
            }

            CastWireMessage.NS_RECEIVER -> {
                val rec = CastProtoFrame.parseReceiverStatus(json, frame.payloadUtf8) ?: return
                val newTransport = rec.transportId?.takeIf { !rec.isIdleScreen }
                val drmNoMediaNs = newTransport != null && !rec.supportsMediaNamespace
                _state.update {
                    it.copy(
                        appDisplayName = rec.displayName,
                        transportId = newTransport,
                        supportsMediaNamespace = rec.supportsMediaNamespace,
                        drmTimeHidden = drmNoMediaNs,
                        mediaSessionId = if (newTransport != it.transportId) null else it.mediaSessionId,
                        updatedAtElapsedMs = elapsedClockMs(),
                    )
                }

                if (newTransport != null && newTransport != connectedTransportId) {
                    connectedTransportId = newTransport
                    zeroTimePlayingStreak = 0
                    runCatching {
                        sendFrameInternal(
                            out = out,
                            destinationId = newTransport,
                            namespace = CastWireMessage.NS_CONNECTION,
                            payload = """{"type":"CONNECT","origin":{}}""",
                        )
                        if (rec.supportsMediaNamespace) {
                            sendFrameInternal(
                                out = out,
                                destinationId = newTransport,
                                namespace = CastWireMessage.NS_MEDIA,
                                payload = buildJsonObject {
                                    put("type", "GET_STATUS")
                                    put("requestId", requestSeq.getAndIncrement())
                                }.toString(),
                            )
                        }
                    }
                }
            }

            CastWireMessage.NS_MEDIA -> {
                val media = CastProtoFrame.parseMediaStatus(json, frame.payloadUtf8)
                if (media == null) {
                    // Empty `status: []` while an app is active can happen before playback starts or under DRM
                    return
                }
                if (media.playerState == "PLAYING" && media.currentTimeSec <= 0.001) {
                    zeroTimePlayingStreak++
                } else if (media.currentTimeSec > 0.05) {
                    zeroTimePlayingStreak = 0
                }
                val isHiddenByDrm = zeroTimePlayingStreak >= 3
                _state.update {
                    it.copy(
                        mediaSessionId = media.mediaSessionId,
                        playerState = media.playerState,
                        currentTimeSec = media.currentTimeSec,
                        durationSec = media.durationSec ?: it.durationSec,
                        playbackRate = media.playbackRate,
                        mediaTitle = media.title ?: it.mediaTitle,
                        seriesTitle = media.seriesTitle ?: it.seriesTitle,
                        episodeNumber = media.episodeNumber ?: it.episodeNumber,
                        updatedAtElapsedMs = elapsedClockMs(),
                        drmTimeHidden = isHiddenByDrm,
                    )
                }
            }
        }
    }

    private fun sendFrameInternal(
        out: OutputStream,
        destinationId: String,
        namespace: String,
        payload: String,
    ) {
        CastProtoFrame.writeFramedMessage(
            out,
            CastWireMessage(
                sourceId = CastWireMessage.DEFAULT_SOURCE_ID,
                destinationId = destinationId,
                namespace = namespace,
                payloadUtf8 = payload,
            )
        )
    }

    companion object {
        internal fun isPrivateLanAddress(addr: InetAddress): Boolean =
            addr.isSiteLocalAddress || addr.isLinkLocalAddress || addr.isLoopbackAddress

        private fun createLanCastSslSocket(addr: InetAddress, port: Int): SSLSocket {
            // Chromecasts use self-signed device ICA certificates on LAN port 8009.
            // Caller strictly verifies `isPrivateLanAddress(addr)` before invoking this factory.
            val lanTrustAll = arrayOf<TrustManager>(
                object : X509TrustManager {
                    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
                    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
                    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
                }
            )
            val ctx = SSLContext.getInstance("TLS")
            ctx.init(null, lanTrustAll, SecureRandom())
            val rawSocket = ctx.socketFactory.createSocket() as SSLSocket
            rawSocket.tcpNoDelay = true
            rawSocket.soTimeout = 20_000
            rawSocket.connect(InetSocketAddress(addr, port), 5_000)
            rawSocket.startHandshake()
            return rawSocket
        }
    }
}
