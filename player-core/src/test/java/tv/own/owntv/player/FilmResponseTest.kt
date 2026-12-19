package tv.own.owntv.player

import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.player.ManifestType

class FilmResponseTest {
    private val url = "https://example.test/movie.mp4"
    private val request = Request.Builder().url(url).build()

    @Test fun inspectOnlyMainRequest() {
        val probe = FilmResponse(url)
        assertTrue(probe.matches(request))
        assertFalse(probe.matches(request.newBuilder().header("Range", "bytes=500-").build()))
        assertFalse(probe.matches(request.newBuilder().url("$url.srt").build()))
    }

    @Test fun sniffWithoutConsumingMedia() {
        val probe = FilmResponse(url)
        for ((body, expected) in listOf(
            "#EXTM3U\n#EXT-X-TARGETDURATION:6" to ManifestType.HLS,
            "<MPD type='static'>" to ManifestType.MPD,
            "<html>error</html>" to null,
            "ordinary media bytes" to null,
        )) {
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body.toResponseBody()).build().use {
                    probe.inspect(it)
                    assertEquals(expected, probe.manifest)
                    assertEquals(body, it.body.string())
                }
        }
    }

    @Test fun onlyExplicitMetadataIdentifiesDynamicFormats() {
        assertEquals("Dolby Vision", FilmFormat.video("dvhe.05.06"))
        assertEquals("HDR10+", FilmFormat.video("hdr10plus"))
        assertEquals(null, FilmFormat.video("hevc"))
        assertEquals("Dolby Atmos", FilmFormat.audio("audio/eac3-joc"))
        assertEquals("Dolby Digital Plus", FilmFormat.audio("eac3"))
    }

    @Test fun slowOpeningIsNotADecoderFailure() {
        assertFalse(FilmOpening.canJudgeDecoder(ready = false, archive = false))
        assertTrue(FilmOpening.canJudgeDecoder(ready = true, archive = false))
        assertFalse(FilmOpening.shouldExtend(false, 1024, 1024))
        assertTrue(FilmOpening.shouldExtend(false, 1024, 4096))
        assertFalse(FilmOpening.shouldExtend(true, 1024, 8192))
    }

    @Test fun softwareRecoveryRequiresKnownSupportedFilmSize() {
        assertFalse(FilmOpening.canRetrySoftware(false, -1, false, false))
        assertFalse(FilmOpening.canRetrySoftware(false, 0, false, true))
        assertTrue(FilmOpening.canRetrySoftware(false, 1080, false, false))
        assertFalse(FilmOpening.canRetrySoftware(false, 2160, false, false))
        assertTrue(FilmOpening.canRetrySoftware(false, 2160, false, true))
        assertFalse(FilmOpening.canRetrySoftware(true, 720, false, false))
        assertTrue(FilmOpening.canRetrySoftware(false, 0, true, false))
    }

    @Test fun checksErrorDocumentsAndXml() {
        val probe = FilmResponse(url)
        for (body in listOf("<!DOCTYPE HTML><html>", "{\"error\":1}", "", "<?xml version='1.0'?><MPD>")) {
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .header("Content-Type", "video/mp4").body(body.toResponseBody()).build().use {
                    probe.inspect(it)
                    assertEquals(!body.contains("<MPD>"), probe.rejected)
                    if (!probe.rejected) assertEquals(ManifestType.MPD, probe.manifest)
                    assertEquals(body, it.body.string())
                }
        }
    }
}
