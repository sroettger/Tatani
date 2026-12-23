package app.tatani.android.watch.cast

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets

data class CastWireMessage(
    val sourceId: String,
    val destinationId: String,
    val namespace: String,
    val payloadUtf8: String = "",
    val payloadType: Int = PAYLOAD_STRING,
) {
    companion object {
        const val PROTOCOL_CASTV2_1_0 = 0
        const val PAYLOAD_STRING = 0
        const val PAYLOAD_BINARY = 1

        const val NS_CONNECTION = "urn:x-cast:com.google.cast.tp.connection"
        const val NS_HEARTBEAT = "urn:x-cast:com.google.cast.tp.heartbeat"
        const val NS_RECEIVER = "urn:x-cast:com.google.cast.receiver"
        const val NS_MEDIA = "urn:x-cast:com.google.cast.media"

        const val DEFAULT_SOURCE_ID = "sender-tatani"
        const val RECEIVER_DEST_ID = "receiver-0"
    }
}

data class ParsedReceiverStatus(
    val appId: String?,
    val displayName: String?,
    val transportId: String?,
    val supportsMediaNamespace: Boolean,
    val isIdleScreen: Boolean,
)

data class ParsedMediaStatus(
    val mediaSessionId: Long,
    val playerState: String,
    val currentTimeSec: Double,
    val playbackRate: Double,
    val durationSec: Double?,
    val title: String?,
    val seriesTitle: String?,
    val seasonNumber: Int?,
    val episodeNumber: Int?,
)

/**
 * Zero-dependency Cast v2 length-prefixed Protobuf wire encoder/decoder (`cast_channel.proto`)
 * and `RECEIVER_STATUS` / `MEDIA_STATUS` JSON parsers.
 */
object CastProtoFrame {
    private const val MAX_FRAME_BYTES = 1 * 1024 * 1024 // 1 MB safety cap

    fun encodePayload(msg: CastWireMessage): ByteArray {
        val out = ByteArrayOutputStream(128 + msg.payloadUtf8.length)
        // 1: protocol_version (varint 0)
        writeTag(out, fieldNumber = 1, wireType = 0)
        writeVarint(out, CastWireMessage.PROTOCOL_CASTV2_1_0)
        // 2: source_id (string)
        writeStringField(out, fieldNumber = 2, value = msg.sourceId)
        // 3: destination_id (string)
        writeStringField(out, fieldNumber = 3, value = msg.destinationId)
        // 4: namespace (string)
        writeStringField(out, fieldNumber = 4, value = msg.namespace)
        // 5: payload_type (varint)
        writeTag(out, fieldNumber = 5, wireType = 0)
        writeVarint(out, msg.payloadType)
        // 6: payload_utf8 (string)
        if (msg.payloadType == CastWireMessage.PAYLOAD_STRING) {
            writeStringField(out, fieldNumber = 6, value = msg.payloadUtf8)
        }
        return out.toByteArray()
    }

    fun decodePayload(bytes: ByteArray): CastWireMessage {
        var idx = 0
        var sourceId = ""
        var destinationId = ""
        var namespace = ""
        var payloadType = CastWireMessage.PAYLOAD_STRING
        var payloadUtf8 = ""

        fun readVarint(): Long {
            var result = 0L
            var shift = 0
            while (idx < bytes.size) {
                val b = bytes[idx++].toInt() and 0xFF
                result = result or ((b and 0x7F).toLong() shl shift)
                if ((b and 0x80) == 0) return result
                shift += 7
                if (shift > 63) throw IOException("Malformed protobuf varint")
            }
            throw EOFException("Truncated protobuf varint")
        }

        fun readLengthDelimited(): ByteArray {
            val len = readVarint().toInt()
            if (len < 0 || idx + len > bytes.size) {
                throw IOException("Invalid protobuf field length: $len")
            }
            val slice = bytes.copyOfRange(idx, idx + len)
            idx += len
            return slice
        }

        while (idx < bytes.size) {
            val tag = readVarint().toInt()
            val fieldNumber = tag ushr 3
            val wireType = tag and 0x07

            when (wireType) {
                0 -> {
                    val v = readVarint()
                    if (fieldNumber == 5) payloadType = v.toInt()
                }
                1 -> {
                    if (idx + 8 > bytes.size) throw EOFException("Truncated 64-bit field")
                    idx += 8
                }
                2 -> {
                    val raw = readLengthDelimited()
                    when (fieldNumber) {
                        2 -> sourceId = String(raw, StandardCharsets.UTF_8)
                        3 -> destinationId = String(raw, StandardCharsets.UTF_8)
                        4 -> namespace = String(raw, StandardCharsets.UTF_8)
                        6 -> payloadUtf8 = String(raw, StandardCharsets.UTF_8)
                    }
                }
                5 -> {
                    if (idx + 4 > bytes.size) throw EOFException("Truncated 32-bit field")
                    idx += 4
                }
                else -> throw IOException("Unsupported protobuf wireType: $wireType")
            }
        }

        return CastWireMessage(
            sourceId = sourceId,
            destinationId = destinationId,
            namespace = namespace,
            payloadUtf8 = payloadUtf8,
            payloadType = payloadType,
        )
    }

    fun writeFramedMessage(out: OutputStream, msg: CastWireMessage) {
        val body = encodePayload(msg)
        val len = body.size
        val header = byteArrayOf(
            ((len ushr 24) and 0xFF).toByte(),
            ((len ushr 16) and 0xFF).toByte(),
            ((len ushr 8) and 0xFF).toByte(),
            (len and 0xFF).toByte(),
        )
        synchronized(out) {
            out.write(header)
            out.write(body)
            out.flush()
        }
    }

    fun readFramedMessage(inp: InputStream): CastWireMessage? {
        val header = ByteArray(4)
        var readHeader = 0
        while (readHeader < 4) {
            val n = inp.read(header, readHeader, 4 - readHeader)
            if (n < 0) {
                if (readHeader == 0) return null
                throw EOFException("Truncated Cast frame header")
            }
            readHeader += n
        }

        val len = ((header[0].toInt() and 0xFF) shl 24) or
            ((header[1].toInt() and 0xFF) shl 16) or
            ((header[2].toInt() and 0xFF) shl 8) or
            (header[3].toInt() and 0xFF)

        if (len <= 0 || len > MAX_FRAME_BYTES) {
            throw IOException("Invalid Cast frame size: $len")
        }

        val payload = ByteArray(len)
        var offset = 0
        while (offset < len) {
            val n = inp.read(payload, offset, len - offset)
            if (n < 0) throw EOFException("Truncated Cast frame payload")
            offset += n
        }
        return decodePayload(payload)
    }

    fun parseReceiverStatus(json: Json, payloadUtf8: String): ParsedReceiverStatus? = runCatching {
        val root = json.parseToJsonElement(payloadUtf8).jsonObject
        if (root["type"]?.jsonPrimitive?.contentOrNull != "RECEIVER_STATUS") return@runCatching null
        val status = root["status"]?.jsonObject ?: return@runCatching null
        val apps = status["applications"]?.jsonArray
        val app = apps?.firstOrNull()?.jsonObject
            ?: return@runCatching ParsedReceiverStatus(
                appId = null,
                displayName = null,
                transportId = null,
                supportsMediaNamespace = false,
                isIdleScreen = true,
            )

        val namespaces = app["namespaces"]?.jsonArray.orEmpty().mapNotNull {
            it.jsonObject["name"]?.jsonPrimitive?.contentOrNull
        }
        val isIdle = app["isIdleScreen"]?.jsonPrimitive?.contentOrNull == "true"
        ParsedReceiverStatus(
            appId = app["appId"]?.jsonPrimitive?.contentOrNull,
            displayName = app["displayName"]?.jsonPrimitive?.contentOrNull,
            transportId = app["transportId"]?.jsonPrimitive?.contentOrNull,
            supportsMediaNamespace = CastWireMessage.NS_MEDIA in namespaces,
            isIdleScreen = isIdle,
        )
    }.getOrNull()

    fun parseMediaStatus(json: Json, payloadUtf8: String): ParsedMediaStatus? = runCatching {
        val root = json.parseToJsonElement(payloadUtf8).jsonObject
        if (root["type"]?.jsonPrimitive?.contentOrNull != "MEDIA_STATUS") return@runCatching null
        val statusArr = root["status"]?.jsonArray ?: return@runCatching null
        val item = statusArr.firstOrNull()?.jsonObject ?: return@runCatching null

        val sessionId = item["mediaSessionId"]?.jsonPrimitive?.longOrNull ?: return@runCatching null
        val playerState = item["playerState"]?.jsonPrimitive?.contentOrNull ?: "IDLE"
        val currentTime = item["currentTime"]?.jsonPrimitive?.doubleOrNull ?: 0.0
        val playbackRate = item["playbackRate"]?.jsonPrimitive?.doubleOrNull ?: 1.0
        val media = item["media"]?.jsonObject
        val duration = media?.get("duration")?.jsonPrimitive?.doubleOrNull
        val metadata = media?.get("metadata")?.jsonObject

        ParsedMediaStatus(
            mediaSessionId = sessionId,
            playerState = playerState,
            currentTimeSec = currentTime,
            playbackRate = if (playbackRate > 0.0) playbackRate else 1.0,
            durationSec = duration,
            title = metadata?.get("title")?.jsonPrimitive?.contentOrNull,
            seriesTitle = metadata?.get("seriesTitle")?.jsonPrimitive?.contentOrNull,
            seasonNumber = metadata?.get("season")?.jsonPrimitive?.intOrNull,
            episodeNumber = metadata?.get("episode")?.jsonPrimitive?.intOrNull,
        )
    }.getOrNull()

    private fun writeTag(out: ByteArrayOutputStream, fieldNumber: Int, wireType: Int) {
        writeVarint(out, (fieldNumber shl 3) or wireType)
    }

    private fun writeStringField(out: ByteArrayOutputStream, fieldNumber: Int, value: String) {
        val utf8 = value.toByteArray(StandardCharsets.UTF_8)
        writeTag(out, fieldNumber, wireType = 2)
        writeVarint(out, utf8.size)
        out.write(utf8)
    }

    private fun writeVarint(out: ByteArrayOutputStream, value: Int) {
        var v = value
        while ((v and 0x7F.inv()) != 0) {
            out.write((v and 0x7F) or 0x80)
            v = v ushr 7
        }
        out.write(v)
    }
}
