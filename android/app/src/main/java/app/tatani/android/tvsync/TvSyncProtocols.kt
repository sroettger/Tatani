package app.tatani.android.tvsync

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import kotlin.math.cos
import kotlin.math.roundToInt

data class TvauPacket(
    val sequence: Long,
    val sampleRate: Int,
    val sampleCount: Int,
    val samples: ShortArray,
)

data class TvDaemonProbeResult(
    val overlayReachable: Boolean,
    val audioReachable: Boolean,
    val audioStatusLine: String?,
    val summary: String,
)

/**
 * Binary `"TVAU"` PCM packet parser/encoder, 16-bit mono RIFF/WAVE encoder, and `:8892` / `:8895`
 * Samsung TV LAN UDP protocol clients.
 */
object TvSyncProtocols {
    const val AUDIO_PORT = 8892
    const val OVERLAY_PORT = 8895
    const val MAX_OVERLAY_DATAGRAM_BYTES = 3750

    fun parseTvauPacket(buf: ByteArray, length: Int): TvauPacket? {
        if (length < 12 || buf.size < length) return null
        if (buf[0] != 'T'.code.toByte() ||
            buf[1] != 'V'.code.toByte() ||
            buf[2] != 'A'.code.toByte() ||
            buf[3] != 'U'.code.toByte()
        ) {
            return null
        }

        val seq = ((buf[4].toLong() and 0xFFL)) or
            ((buf[5].toLong() and 0xFFL) shl 8) or
            ((buf[6].toLong() and 0xFFL) shl 16) or
            ((buf[7].toLong() and 0xFFL) shl 24)

        val sr = ((buf[8].toInt() and 0xFF)) or ((buf[9].toInt() and 0xFF) shl 8)
        val count = ((buf[10].toInt() and 0xFF)) or ((buf[11].toInt() and 0xFF) shl 8)

        if (sr !in 8_000..48_000 || count <= 0 || 12 + count * 2 > length) {
            return null
        }

        val pcm = ShortArray(count)
        var byteIdx = 12
        for (i in 0 until count) {
            val lo = buf[byteIdx].toInt() and 0xFF
            val hi = buf[byteIdx + 1].toInt()
            pcm[i] = ((hi shl 8) or lo).toShort()
            byteIdx += 2
        }
        return TvauPacket(
            sequence = seq,
            sampleRate = sr,
            sampleCount = count,
            samples = pcm,
        )
    }

    fun encodeTvauPacket(
        sequence: Long,
        sampleRate: Int,
        samples: ShortArray,
    ): ByteArray {
        val out = ByteBuffer.allocate(12 + samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        out.put('T'.code.toByte())
        out.put('V'.code.toByte())
        out.put('A'.code.toByte())
        out.put('U'.code.toByte())
        out.putInt((sequence and 0xFFFFFFFFL).toInt())
        out.putShort((sampleRate and 0xFFFF).toShort())
        out.putShort((samples.size and 0xFFFF).toShort())
        for (s in samples) {
            out.putShort(s)
        }
        return out.array()
    }

    /**
     * Encodes signed 16-bit mono PCM [samples] into a standard 44-byte header RIFF/WAVE payload.
     * Applies an optional [fadeEdgeMs] half-cosine fade-in/fade-out so clipped flashcard audio
     * begins and ends cleanly without DC click artifacts.
     */
    fun encodeMono16BitWav(
        samples: ShortArray,
        sampleRate: Int,
        fadeEdgeMs: Int = 15,
    ): ByteArray {
        val sr = sampleRate.coerceIn(8_000, 48_000)
        val processed = if (fadeEdgeMs > 0 && samples.size > 64) {
            val copy = samples.copyOf()
            val fadeSamples = ((sr * fadeEdgeMs) / 1000).coerceIn(1, copy.size / 4)
            for (i in 0 until fadeSamples) {
                val gain = (0.5 * (1.0 - cos(Math.PI * i / fadeSamples))).toFloat()
                copy[i] = (copy[i] * gain).roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
                val tailIdx = copy.lastIndex - i
                copy[tailIdx] = (copy[tailIdx] * gain).roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
            }
            copy
        } else {
            samples
        }

        val dataBytes = processed.size * 2
        val byteRate = sr * 2
        val buf = ByteBuffer.allocate(44 + dataBytes).order(ByteOrder.LITTLE_ENDIAN)
        buf.put("RIFF".toByteArray(StandardCharsets.US_ASCII))
        buf.putInt(36 + dataBytes)
        buf.put("WAVE".toByteArray(StandardCharsets.US_ASCII))
        buf.put("fmt ".toByteArray(StandardCharsets.US_ASCII))
        buf.putInt(16) // PCM fmt chunk size
        buf.putShort(1) // AudioFormat = 1 (Linear PCM)
        buf.putShort(1) // NumChannels = 1 (Mono)
        buf.putInt(sr)
        buf.putInt(byteRate)
        buf.putShort(2) // BlockAlign = 2 bytes
        buf.putShort(16) // BitsPerSample = 16
        buf.put("data".toByteArray(StandardCharsets.US_ASCII))
        buf.putInt(dataBytes)
        for (s in processed) {
            buf.putShort(s)
        }
        return buf.array()
    }

    /**
     * Formats `SHOW <size_px> <y_offset> <bg_alpha>\n<UTF-8 text>` while respecting parameter bounds
     * and truncating cleanly on whole UTF-8 code-point boundaries below the 3800-byte X11 limit.
     */
    fun formatOverlayShowCommand(
        sizePx: Int,
        yOffset: Int,
        bgAlpha: Int,
        text: String,
        maxTotalBytes: Int = MAX_OVERLAY_DATAGRAM_BYTES,
    ): ByteArray {
        val clampedSize = sizePx.coerceIn(24, 96)
        val clampedY = yOffset.coerceIn(0, 180)
        val clampedAlpha = bgAlpha.coerceIn(0, 235)
        val header = "SHOW $clampedSize $clampedY $clampedAlpha\n"
        val headerBytes = header.toByteArray(StandardCharsets.UTF_8)

        val normalizedLines = text
            .replace("\r\n", "\n")
            .replace('\r', '\n')
            .lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .take(4)
        val cleanText = normalizedLines.joinToString("\n")
        val maxTextBytes = (maxTotalBytes - headerBytes.size).coerceAtLeast(32)
        val truncatedTextBytes = truncateUtf8Safe(cleanText, maxTextBytes)

        val out = ByteArrayOutputStream(headerBytes.size + truncatedTextBytes.size)
        out.write(headerBytes)
        out.write(truncatedTextBytes)
        return out.toByteArray()
    }

    private fun truncateUtf8Safe(s: String, maxBytes: Int): ByteArray {
        val full = s.toByteArray(StandardCharsets.UTF_8)
        if (full.size <= maxBytes) return full
        var end = maxBytes
        // Back up over UTF-8 continuation bytes (10xxxxxx) so we never split a multi-byte Kanji/kana char
        while (end > 0 && (full[end].toInt() and 0xC0) == 0x80) {
            end--
        }
        return full.copyOf(end)
    }

    /**
     * Tests connectivity to both Samsung TV daemons (`:8895` X11 overlay `PING` + brief preview banner,
     * and `:8892` live audio streamer `STATUS`).
     */
    suspend fun probeTvDaemons(
        tvIp: String,
        fontSizePx: Int = 52,
        yOffsetPx: Int = 24,
        bgAlpha: Int = 145,
        showPreviewOnTv: Boolean = true,
    ): TvDaemonProbeResult = withContext(Dispatchers.IO) {
        val cleanIp = tvIp.trim()
        if (cleanIp.isEmpty()) {
            return@withContext TvDaemonProbeResult(
                overlayReachable = false,
                audioReachable = false,
                audioStatusLine = null,
                summary = "Please enter your Samsung TV's LAN IP address.",
            )
        }

        val addr = runCatching { InetAddress.getByName(cleanIp) }.getOrNull()
            ?: return@withContext TvDaemonProbeResult(
                overlayReachable = false,
                audioReachable = false,
                audioStatusLine = null,
                summary = "Couldn't resolve TV IP \"$cleanIp\".",
            )

        var overlayOk = false
        var audioOk = false
        var statusLine: String? = null

        // 1. Probe X11 Overlay (:8895)
        runCatching {
            DatagramSocket().use { sock ->
                sock.soTimeout = 900
                val ping = "PING".toByteArray(StandardCharsets.US_ASCII)
                sock.send(DatagramPacket(ping, ping.size, addr, OVERLAY_PORT))
                val rx = ByteArray(256)
                val pkt = DatagramPacket(rx, rx.size)
                sock.receive(pkt)
                val reply = String(rx, 0, pkt.length, StandardCharsets.UTF_8).trim()
                overlayOk = reply.startsWith("PONG", ignoreCase = true) || reply.startsWith("OK", ignoreCase = true)

                if (overlayOk && showPreviewOnTv) {
                    val showBytes = formatOverlayShowCommand(
                        sizePx = fontSizePx,
                        yOffset = yOffsetPx,
                        bgAlpha = bgAlpha,
                        text = "Tatani TV Live Sync Connected ✓",
                    )
                    sock.send(DatagramPacket(showBytes, showBytes.size, addr, OVERLAY_PORT))
                }
            }
        }

        // 2. Probe Audio Streamer (:8892)
        runCatching {
            DatagramSocket().use { sock ->
                sock.soTimeout = 900
                val cmd = "STATUS".toByteArray(StandardCharsets.US_ASCII)
                sock.send(DatagramPacket(cmd, cmd.size, addr, AUDIO_PORT))
                val rx = ByteArray(512)
                val pkt = DatagramPacket(rx, rx.size)
                sock.receive(pkt)
                val reply = String(rx, 0, pkt.length, StandardCharsets.UTF_8).trim()
                if (reply.isNotEmpty()) {
                    audioOk = true
                    statusLine = reply
                }
            }
        }

        // Clear the brief preview banner after 1.6s so we never leave text stuck on the TV
        if (overlayOk && showPreviewOnTv) {
            delay(1_600L)
            runCatching {
                DatagramSocket().use { sock ->
                    val clr = "CLEAR".toByteArray(StandardCharsets.US_ASCII)
                    sock.send(DatagramPacket(clr, clr.size, addr, OVERLAY_PORT))
                }
            }
        }

        val summary = when {
            overlayOk && audioOk -> "Connected to Samsung TV ($cleanIp) — Audio & X11 Overlay ready!"
            overlayOk -> "X11 Overlay (:8895) responded, but Audio Streamer (:8892) timed out."
            audioOk -> "Audio Streamer (:8892) responded, but X11 Overlay (:8895) timed out."
            else -> "No reply from $cleanIp (:8892 / :8895). Check that your phone and TV are on the same Wi-Fi."
        }

        TvDaemonProbeResult(
            overlayReachable = overlayOk,
            audioReachable = audioOk,
            audioStatusLine = statusLine,
            summary = summary,
        )
    }
}

/**
 * Diff-only UDP X11 Subtitle Overlay client (`<tv_ip>:8895`).
 * Only transmits `SHOW` or `CLEAR` when the displayed text or style parameters actually change,
 * and guarantees `CLEAR` transmission on teardown.
 */
class TvOverlayUdpClient {
    private data class OverlayKey(
        val tvIp: String,
        val sizePx: Int,
        val yOffset: Int,
        val bgAlpha: Int,
        val text: String,
    )

    private val lock = Any()
    private var socket: DatagramSocket? = null
    private var cachedAddr: Pair<String, InetAddress>? = null
    private var lastSent: OverlayKey? = null
    private var lastSentAtMs: Long = 0L

    private fun ensureSocketLocked(): DatagramSocket {
        val existing = socket
        if (existing != null && !existing.isClosed) return existing
        return DatagramSocket().apply { soTimeout = 400 }.also { socket = it }
    }

    private fun resolveAddrLocked(ip: String): InetAddress {
        val cached = cachedAddr
        if (cached != null && cached.first == ip) return cached.second
        val resolved = InetAddress.getByName(ip)
        cachedAddr = ip to resolved
        return resolved
    }

    fun updateIfChanged(
        tvIp: String,
        sizePx: Int,
        yOffset: Int,
        bgAlpha: Int,
        text: String?,
    ): Boolean {
        val cleanIp = tvIp.trim()
        if (cleanIp.isEmpty()) return false
        val cleanText = text?.trim().orEmpty()
        val nowMs = System.currentTimeMillis()

        synchronized(lock) {
            val nextKey = OverlayKey(
                tvIp = cleanIp,
                sizePx = sizePx.coerceIn(24, 96),
                yOffset = yOffset.coerceIn(0, 180),
                bgAlpha = bgAlpha.coerceIn(0, 235),
                text = cleanText,
            )
            val shouldReassertActiveText = cleanText.isNotEmpty() && (nowMs - lastSentAtMs) >= 2_500L
            if (lastSent == nextKey && !shouldReassertActiveText) return false

            return runCatching {
                val sock = ensureSocketLocked()
                val addr = resolveAddrLocked(cleanIp)
                val payload = if (cleanText.isEmpty()) {
                    "CLEAR".toByteArray(StandardCharsets.US_ASCII)
                } else {
                    TvSyncProtocols.formatOverlayShowCommand(
                        sizePx = nextKey.sizePx,
                        yOffset = nextKey.yOffset,
                        bgAlpha = nextKey.bgAlpha,
                        text = cleanText,
                    )
                }
                sock.send(DatagramPacket(payload, payload.size, addr, TvSyncProtocols.OVERLAY_PORT))
                lastSent = nextKey
                lastSentAtMs = nowMs
                true
            }.getOrDefault(false)
        }
    }

    fun forceClear(tvIp: String) {
        val cleanIp = tvIp.trim()
        synchronized(lock) {
            lastSent = null
            if (cleanIp.isEmpty()) return
            runCatching {
                val sock = ensureSocketLocked()
                val addr = resolveAddrLocked(cleanIp)
                val clearBytes = "CLEAR".toByteArray(StandardCharsets.US_ASCII)
                val pkt = DatagramPacket(clearBytes, clearBytes.size, addr, TvSyncProtocols.OVERLAY_PORT)
                sock.send(pkt)
                Thread.sleep(15)
                sock.send(pkt)
            }
        }
    }

    fun close(tvIp: String? = null) {
        if (!tvIp.isNullOrBlank()) {
            forceClear(tvIp)
        }
        synchronized(lock) {
            lastSent = null
            cachedAddr = null
            runCatching { socket?.close() }
            socket = null
        }
    }
}

/**
 * Streaming UDP client for `<tv_ip>:8892`:
 * - Binds `<local_udp_port>` and sends `START <local_udp_port>`.
 * - Sends `PING <local_udp_port>` every 3.8 seconds (well within the TV's 12 s auto-stop window)
 *   and re-issues `START` if packets stall for > 4.5 s.
 * - Pads small Wi-Fi sequence gaps (`1..4` dropped packets) so the 10 Hz VAD timeline never drifts.
 * - Sends `STOP` unconditionally on stop/close so TV CPU drops to 0%.
 */
class TvAudioUdpClient(
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) {
    @Volatile
    private var activeSocket: DatagramSocket? = null

    @Volatile
    private var activeTvIp: String? = null

    private var streamJob: Job? = null

    fun start(
        tvIp: String,
        onPacket: (samples: ShortArray, sampleRate: Int, packetsTotal: Long) -> Unit,
        onError: (String) -> Unit,
    ) {
        stop()
        val cleanIp = tvIp.trim()
        if (cleanIp.isEmpty()) {
            onError("TV IP address is empty.")
            return
        }
        activeTvIp = cleanIp

        streamJob = scope.launch {
            var sock: DatagramSocket? = null
            var tvAddr: InetAddress? = null
            try {
                val resolved = InetAddress.getByName(cleanIp)
                tvAddr = resolved
                val bound = DatagramSocket(0).apply {
                    receiveBufferSize = 262_144
                    soTimeout = 500
                }
                sock = bound
                activeSocket = bound
                val localPort = bound.localPort

                fun sendAscii(cmd: String) {
                    val bytes = cmd.toByteArray(StandardCharsets.US_ASCII)
                    bound.send(DatagramPacket(bytes, bytes.size, resolved, TvSyncProtocols.AUDIO_PORT))
                }

                sendAscii("START $localPort")

                var lastPacketAtMs = System.currentTimeMillis()
                val keepaliveJob = launch {
                    while (isActive) {
                        delay(3_800L)
                        runCatching {
                            val idleMs = System.currentTimeMillis() - lastPacketAtMs
                            if (idleMs >= 4_500L) {
                                sendAscii("START $localPort")
                            } else {
                                sendAscii("PING $localPort")
                            }
                        }
                    }
                }

                val rxBuf = ByteArray(4096)
                val rxPkt = DatagramPacket(rxBuf, rxBuf.size)
                var lastSeq: Long = -1L
                var packetsReceived = 0L

                try {
                    while (isActive) {
                        try {
                            bound.receive(rxPkt)
                        } catch (_: SocketTimeoutException) {
                            continue
                        }

                        val parsed = TvSyncProtocols.parseTvauPacket(rxBuf, rxPkt.length)
                        if (parsed != null) {
                            lastPacketAtMs = System.currentTimeMillis()
                            packetsReceived++

                            if (lastSeq >= 0L && parsed.sequence > lastSeq + 1L) {
                                val gap = (parsed.sequence - lastSeq - 1L).toInt()
                                if (gap in 1..4) {
                                    val pad = ShortArray(parsed.sampleCount)
                                    repeat(gap) {
                                        onPacket(pad, parsed.sampleRate, packetsReceived)
                                    }
                                }
                            }
                            lastSeq = parsed.sequence
                            onPacket(parsed.samples, parsed.sampleRate, packetsReceived)
                        }
                    }
                } finally {
                    keepaliveJob.cancel()
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Throwable) {
                onError(e.message ?: "TV audio UDP connection failed ($cleanIp:8892)")
            } finally {
                val s = sock
                val addr = tvAddr
                if (s != null && !s.isClosed && addr != null) {
                    runCatching {
                        val stopBytes = "STOP".toByteArray(StandardCharsets.US_ASCII)
                        val pkt = DatagramPacket(stopBytes, stopBytes.size, addr, TvSyncProtocols.AUDIO_PORT)
                        s.send(pkt)
                        Thread.sleep(10)
                        s.send(pkt)
                    }
                }
                activeSocket = null
                runCatching { s?.close() }
            }
        }
    }

    fun stop() {
        val ip = activeTvIp
        val sock = activeSocket
        activeTvIp = null
        activeSocket = null
        if (!ip.isNullOrBlank()) {
            runCatching {
                val addr = InetAddress.getByName(ip)
                val stopBytes = "STOP".toByteArray(StandardCharsets.US_ASCII)
                val pkt = DatagramPacket(stopBytes, stopBytes.size, addr, TvSyncProtocols.AUDIO_PORT)
                if (sock != null && !sock.isClosed) {
                    sock.send(pkt)
                } else {
                    DatagramSocket().use { tmp -> tmp.send(pkt) }
                }
            }
        }
        streamJob?.cancel()
        streamJob = null
        runCatching { sock?.close() }
    }
}
