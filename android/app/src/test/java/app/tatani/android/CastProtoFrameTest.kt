package app.tatani.android

import app.tatani.android.watch.cast.CastConnectionPhase
import app.tatani.android.watch.cast.CastProtoFrame
import app.tatani.android.watch.cast.CastSessionState
import app.tatani.android.watch.cast.CastV2Client
import app.tatani.android.watch.cast.CastWireMessage
import app.tatani.android.watch.cast.ClockSourceMode
import app.tatani.android.watch.cast.PlaybackClockSnapshot
import app.tatani.android.watch.cast.PlaybackClockTransitions
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.InetAddress

class CastProtoFrameTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `CastProtoFrame encodes and decodes length-prefixed UTF-8 CastMessage frames back-to-back`() {
        val msg1 = CastWireMessage(
            sourceId = "sender-tatani",
            destinationId = "receiver-0",
            namespace = CastWireMessage.NS_CONNECTION,
            payloadUtf8 = """{"type":"CONNECT","origin":{}}""",
        )
        val msg2 = CastWireMessage(
            sourceId = "sender-tatani",
            destinationId = "web-7",
            namespace = CastWireMessage.NS_MEDIA,
            payloadUtf8 = """{"type":"SEEK","mediaSessionId":42,"currentTime":125.7,"Japanese":"覚悟"}""",
        )

        val stream = ByteArrayOutputStream()
        CastProtoFrame.writeFramedMessage(stream, msg1)
        CastProtoFrame.writeFramedMessage(stream, msg2)

        val inp = ByteArrayInputStream(stream.toByteArray())
        val decoded1 = CastProtoFrame.readFramedMessage(inp)
        val decoded2 = CastProtoFrame.readFramedMessage(inp)
        val eof = CastProtoFrame.readFramedMessage(inp)

        assertEquals(msg1, decoded1)
        assertEquals(msg2, decoded2)
        assertNull(eof)
    }

    @Test
    fun `CastProtoFrame parses RECEIVER_STATUS and MEDIA_STATUS payloads`() {
        val receiverJson = """
            {
              "requestId": 1,
              "type": "RECEIVER_STATUS",
              "status": {
                "applications": [
                  {
                    "appId": "CA5E8412",
                    "displayName": "Crunchyroll",
                    "isIdleScreen": false,
                    "transportId": "web-9",
                    "namespaces": [
                      {"name": "urn:x-cast:com.google.cast.tp.connection"},
                      {"name": "urn:x-cast:com.google.cast.media"}
                    ]
                  }
                ]
              }
            }
        """.trimIndent()

        val rec = CastProtoFrame.parseReceiverStatus(json, receiverJson)
        assertNotNull(rec)
        assertEquals("Crunchyroll", rec!!.displayName)
        assertEquals("web-9", rec.transportId)
        assertTrue(rec.supportsMediaNamespace)
        assertFalse(rec.isIdleScreen)

        val mediaJson = """
            {
              "requestId": 2,
              "type": "MEDIA_STATUS",
              "status": [
                {
                  "mediaSessionId": 15,
                  "playbackRate": 1.0,
                  "playerState": "PLAYING",
                  "currentTime": 312.45,
                  "media": {
                    "duration": 1420.0,
                    "metadata": {
                      "title": "The Secret Mission",
                      "seriesTitle": "SPY x FAMILY",
                      "season": 1,
                      "episode": 3
                    }
                  }
                }
              ]
            }
        """.trimIndent()

        val media = CastProtoFrame.parseMediaStatus(json, mediaJson)
        assertNotNull(media)
        assertEquals(15L, media!!.mediaSessionId)
        assertEquals("PLAYING", media.playerState)
        assertEquals(312.45, media.currentTimeSec, 0.001)
        assertEquals(1420.0, media.durationSec!!, 0.001)
        assertEquals("SPY x FAMILY", media.seriesTitle)
        assertEquals(3, media.episodeNumber)
    }

    @Test
    fun `CastV2Client restricts self-signed Cast TLS trust strictly to private LAN addresses`() {
        assertTrue(CastV2Client.isPrivateLanAddress(InetAddress.getByName("192.168.1.44")))
        assertTrue(CastV2Client.isPrivateLanAddress(InetAddress.getByName("10.0.0.12")))
        assertTrue(CastV2Client.isPrivateLanAddress(InetAddress.getByName("172.16.5.9")))
        assertFalse(CastV2Client.isPrivateLanAddress(InetAddress.getByName("8.8.8.8")))
        assertFalse(CastV2Client.isPrivateLanAddress(InetAddress.getByName("1.1.1.1")))
    }

    @Test
    fun `PlaybackClockTransitions interpolates 60fps time, applies subtitle offset, and falls back on DRM`() {
        val initial = PlaybackClockSnapshot(
            mode = ClockSourceMode.LOCAL_MANUAL,
            isPlaying = false,
            anchorRawVideoMs = 0L,
            anchorElapsedMs = 1_000L,
            subtitleOffsetMs = 500L,
        )

        val liveCast = CastSessionState(
            phase = CastConnectionPhase.CONNECTED,
            deviceName = "Living Room TV",
            transportId = "web-1",
            supportsMediaNamespace = true,
            mediaSessionId = 9L,
            playerState = "PLAYING",
            currentTimeSec = 60.0,
            durationSec = 1400.0,
            updatedAtElapsedMs = 10_000L,
        )

        val synced = PlaybackClockTransitions.applyCastUpdate(
            prev = initial,
            cast = liveCast,
            nowElapsedMs = 10_000L,
            forceManualMode = false,
        )
        assertEquals(ClockSourceMode.CAST_LIVE, synced.mode)
        assertTrue(synced.isPlaying)
        // 250ms later at 60fps: raw = 60_250ms, effectiveCue = 60_250 + 500 = 60_750ms
        assertEquals(60_250L, synced.computeRawVideoMs(10_250L))
        assertEquals(60_750L, synced.computeEffectiveCueMs(10_250L))

        // "Sync to Line" locks offset directly to cue.startMs
        val lockOffset = PlaybackClockTransitions.computeOffsetToAlignCue(
            prev = synced,
            targetCueStartMs = 62_000L,
            nowElapsedMs = 10_250L,
        )
        assertEquals(1_750L, lockOffset)

        // DRM hides currentTime -> automatic switch to LOCAL_MANUAL preserving carried timestamp
        val drmCast = liveCast.copy(drmTimeHidden = true)
        val fallback = PlaybackClockTransitions.applyCastUpdate(
            prev = synced,
            cast = drmCast,
            nowElapsedMs = 11_000L,
            forceManualMode = false,
        )
        assertEquals(ClockSourceMode.LOCAL_MANUAL, fallback.mode)
        assertTrue(fallback.autoDrmFallback)
        assertEquals(61_000L, fallback.anchorRawVideoMs)
    }
}
