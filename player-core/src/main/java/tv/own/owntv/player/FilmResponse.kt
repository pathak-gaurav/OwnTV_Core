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

    fun inspect(response: Response) {
        val type = response.header("Content-Type").orEmpty().substringBefore(';').trim().lowercase()
        manifest = when (type) {
            "application/dash+xml" -> ManifestType.MPD
            "application/vnd.apple.mpegurl", "application/x-mpegurl", "audio/mpegurl", "audio/x-mpegurl" -> ManifestType.HLS
            else -> {
                val prefix = response.peekBody(32L).string().removePrefix("\uFEFF").trimStart()
                when {
                    prefix.startsWith("#EXTM3U") -> ManifestType.HLS
                    prefix.startsWith("<MPD ") || prefix.startsWith("<MPD>") -> ManifestType.MPD
                    else -> null
                }
            }
        }
    }
}
