package tv.own.owntv.player

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okhttp3.Response
import tv.own.owntv.core.player.ManifestType

/** Per-film hints from the original GET. No separate request or cached media bytes. */
internal class FilmResponse(url: String) {
    private val target = url.toHttpUrlOrNull()
    @Volatile var manifest: ManifestType? = null
        private set

    fun matches(request: Request): Boolean =
        request.method == "GET" && request.url == target && request.header("Range") == null

    @Volatile var rejected = false
        private set

    fun inspect(response: Response) {
        val type = response.header("Content-Type").orEmpty().substringBefore(';').trim().lowercase()
        val prefix = response.peekBody(512L).bytes().toString(Charsets.UTF_8).removePrefix("\uFEFF").trimStart()
        rejected = response.body.contentLength() == 0L || type == "text/html" ||
            prefix.startsWith("<html", true) || prefix.startsWith("<!doctype html", true) ||
            prefix.startsWith("{") || (response.code == 206 &&
                response.header("Content-Range")?.startsWith("bytes 0-") != true)
        manifest = when {
            rejected -> null
            prefix.startsWith("#EXTM3U") -> ManifestType.HLS
            prefix.startsWith("<MPD") || prefix.startsWith("<?xml") && prefix.contains("<MPD") -> ManifestType.MPD
            else -> when (type) {
                "application/dash+xml" -> ManifestType.MPD
                "application/vnd.apple.mpegurl", "application/x-mpegurl", "audio/mpegurl", "audio/x-mpegurl" -> ManifestType.HLS
                else -> null
            }
        }
    }
}
