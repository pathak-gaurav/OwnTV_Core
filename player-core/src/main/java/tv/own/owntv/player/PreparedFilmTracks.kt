package tv.own.owntv.player

import android.media.MediaDataSource
import android.media.MediaExtractor
import android.media.MediaFormat

/** Track preparation using only already validated bytes from the shared movie cache.
 * A container that needs an uncached index simply falls back to the real player's parser. */
internal data class PreparedFilmTracks(
    val videoMime: String,
    val width: Int,
    val height: Int,
    val audioTracks: Int,
    val bitrate: Long?,
) {
    companion object {
        fun inspect(relay: FilmRelay): PreparedFilmTracks? {
            val extractor = MediaExtractor()
            val source = object : MediaDataSource() {
                override fun getSize(): Long = relay.preparedSize
                override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int =
                    relay.readPreparedAt(position, buffer, offset, size)
                override fun close() = Unit
            }
            return try {
                extractor.setDataSource(source)
                val tracks = (0 until extractor.trackCount.coerceAtMost(64)).map(extractor::getTrackFormat)
                val video = tracks.firstOrNull { it.getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true }
                    ?: return null
                val audio = tracks.count { it.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true }
                PreparedFilmTracks(
                    video.getString(MediaFormat.KEY_MIME).orEmpty(),
                    video.intOrZero(MediaFormat.KEY_WIDTH),
                    video.intOrZero(MediaFormat.KEY_HEIGHT),
                    audio,
                    video.intOrZero(MediaFormat.KEY_BIT_RATE).toLong().takeIf { it > 0 },
                )
            } catch (_: Exception) {
                null
            } finally {
                extractor.release()
                source.close()
            }
        }

        private fun MediaFormat.intOrZero(key: String): Int =
            if (containsKey(key)) runCatching { getInteger(key) }.getOrDefault(0) else 0
    }
}
