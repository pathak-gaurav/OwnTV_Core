package tv.own.owntv.player

import android.net.Uri
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSpec
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@androidx.annotation.OptIn(UnstableApi::class)
class FilmRangesTest {
    @Test fun replayInsideBlockAndReadAcrossBoundary() {
        val bytes = ByteArray(140000) { (it % 251).toByte() }
        val source = FilmRanges().wrap(ByteArrayDataSource(bytes)) { true }
        val request = DataSpec(Uri.parse("https://example.test/clip.mp4"))
        source.open(request)
        assertEquals(65536, source.read(ByteArray(65536), 0, 65536))
        source.close()
        assertEquals(100L, source.open(request.subrange(65520, 100)))
        val output = ByteArray(100)
        assertEquals(16, source.read(output, 0, 100))
        assertEquals(84, source.read(output, 16, 84))
        assertArrayEquals(bytes.copyOfRange(65520, 65620), output)
        assertEquals(-1, source.read(output, 0, 100))
        source.close()
    }

    @Test fun onlyExplicitMetadataIdentifiesDynamicFormats() {
        assertEquals("Dolby Vision", FilmFormat.video("dvhe.05.06"))
        assertEquals("HDR10+", FilmFormat.video("hdr10plus"))
        assertEquals(null, FilmFormat.video("hevc"))
        assertEquals("Dolby Atmos", FilmFormat.audio("audio/eac3-joc"))
        assertEquals("Dolby Digital Plus", FilmFormat.audio("eac3"))
    }
}
