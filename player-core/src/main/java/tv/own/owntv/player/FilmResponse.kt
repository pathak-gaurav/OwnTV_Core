package tv.own.owntv.player

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okhttp3.Response
import tv.own.owntv.core.player.ManifestType

/** Per-film hints from the original GET. No separate request or cached media bytes. */
internal class FilmResponse(url: String) {
    private val target = url.toHttpUrlOrNull()
    private class Route(val request: Request, val length: Long, val tag: String?)
    @Volatile private var route: Route? = null
    fun isMovie(url: String): Boolean = target != null && target == url.toHttpUrlOrNull() && manifest == null
    @Volatile var manifest: ManifestType? = null
        private set

    fun matches(request: Request): Boolean =
        request.method == "GET" && request.url == target && request.header("Range") == null

    @Volatile var rejected = false
        private set

    fun inspect(response: Response) {
        route = null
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
        // Keep only the final GET of this open movie. A range sent back to the
        // catalogue URL can allocate a new session on every remote-control press.
        val final = response.request
        val length = response.body.contentLength()
        if (!rejected && manifest == null && response.code == 200 && length > 0 &&
            response.priorResponse?.isRedirect == true && final.url != target &&
            target?.encodedPath?.substringAfterLast('.')?.lowercase() in setOf("mp4", "mkv", "webm") &&
            (target?.isHttps != true || final.url.isHttps)) {
            route = Route(final, length, response.header("ETag"))
        }
    }

    fun range(request: Request, fetch: (Request) -> Response): Response {
        val active = route ?: return fetch(request)
        val range = request.header("Range") ?: return fetch(request)
        val start = range.removePrefix("bytes=").substringBefore('-').toLongOrNull()
        if (request.url != target || request.method != "GET" || start == null || start !in 1 until active.length ||
            request.headers.names().any { it.lowercase() !in safeHeaders }) return fetch(request)
        // Never forward provider-specific credentials or copy cookies from an earlier response.
        val redirected = request.newBuilder().url(active.request.url).build()
        val response = try {
            fetch(redirected)
        } catch (e: java.io.IOException) {
            route = null
            throw e
        }
        val contentRange = response.header("Content-Range")
        if (response.code == 206 && contentRange?.startsWith("bytes $start-") == true &&
            contentRange.substringAfterLast('/').toLongOrNull() == active.length &&
            (active.tag == null || active.tag == response.header("ETag"))) return response
        route = null
        // Let the loader back off on a busy session. Never race it with another GET.
        if (LiveStreamQuirks.isSessionLimit(response.code)) return response
        response.close()
        return fetch(request)
    }

    private companion object {
        val safeHeaders = setOf("range", "user-agent", "accept-encoding", "icy-metadata")
    }
}
