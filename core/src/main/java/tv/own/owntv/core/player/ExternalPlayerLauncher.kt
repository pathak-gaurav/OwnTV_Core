package tv.own.owntv.core.player

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import tv.own.owntv.core.network.StreamHeaders
import java.io.File
import tv.own.owntv.core.i18n.AppLocale
import tv.own.owntv.core.i18n.LocaleStore

// Hands a stream URL (or a downloaded file path) to an external video player (VLC, MX Player, etc.)
// via ACTION_VIEW. When it fires, the in-app player is bypassed entirely (the fullscreen player
// never opens, because OwnTVPlayer is never told to play).
//
// Network URLs (http/https/rtsp/rtmp/udp/mms) are handed over verbatim. Local download paths are
// shared through the app FileProvider with a read permission grant.
//
// A source's User-Agent and any per-channel request headers are passed as intent extras. ACTION_VIEW
// has no standard slot for these, but VLC and MX Player both read the de-facto keys used below, so a
// stream behind a UA check or per-channel auth headers now has a chance of playing instead of a
// guaranteed 403. Players that ignore the extras are unaffected — they see the same intent as before.
//
// A film's resume point goes along as "position" (ms) — MX Player reads it as an int, VLC as a long
// with an int fallback, so the int form serves both.
//
// Limitations: extras are best-effort (an unknown player may still ignore them); where the user
// stopped is not read back (that needs an Activity result), and there is no prev/next queue.
class ExternalPlayerLauncher(private val context: Context) {

    private val preferences by lazy { context.getSharedPreferences("external_players", 0) }
    fun preferred(section: String): String = preferences.getString(section, null).orEmpty()
    fun setPreferred(section: String, value: String) = preferences.edit().putString(section, value).apply()
    fun availablePlayers(): List<Pair<String, String>> {
        val pm = context.packageManager
        return listOf("https", "http").flatMap { scheme ->
            val uri = "$scheme://example.com/video.mp4".toUri()
            listOf("video/mp4", "video/*", null).flatMap { mime ->
                val intent = Intent(Intent.ACTION_VIEW)
                if (mime == null) intent.setData(uri).addCategory(Intent.CATEGORY_BROWSABLE)
                else intent.setDataAndType(uri, mime)
                pm.queryIntentActivities(intent, android.content.pm.PackageManager.MATCH_DEFAULT_ONLY)
            }
        }.filter { it.activityInfo.exported && it.activityInfo.packageName != context.packageName }
            .map { it.activityInfo.packageName to it.loadLabel(pm).toString() }
            .distinctBy { it.first }.sortedBy { it.second.lowercase() }
    }

    private fun launchPackage(
        pkg: String, url: String, title: String?, userAgent: String?, headers: String?, position: Long,
        start: ((Intent) -> Unit)? = null,
    ): Boolean {
        val uri = url.toUri()
        if (pkg.isBlank() || pkg == context.packageName || uri.scheme !in listOf("https", "http")) return false
        for (mime in mimeCandidates(url) + listOf<String?>(null)) {
            val intent = Intent(Intent.ACTION_VIEW).setPackage(pkg)
            if (mime == null) intent.setData(uri).addCategory(Intent.CATEGORY_BROWSABLE)
            else {
                intent.setDataAndType(uri, mime)
                applyHeaders(intent, url, userAgent, headers)
                title?.let { intent.putExtra("title", it) }
                if (position > 0) intent.putExtra("position", position.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
                if (start != null) intent.putExtra("return_result", true)
            }
            if (intent.resolveActivity(context.packageManager) == null) continue
            if (runCatching {
                    if (start == null) context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    else start(intent)
                }.isSuccess) return true
        }
        return false
    }

    /** OwnTV's platform-player screen. The explicit component is private to the host app. */
    fun openNative(url: String, title: String?, userAgent: String?, headers: String?, position: Long,
                   start: (Intent) -> Unit, sourceId: Long = -1): Boolean {
        val uri = url.toUri()
        if (uri.scheme?.lowercase() !in listOf("http", "https")) return false
        val intent = Intent().setClassName(context.packageName, "tv.own.owntv.player.NativePlayerActivity")
            .setData(uri)
            .putExtra("title", title)
            .putExtra("position", position.coerceAtLeast(0))
            .putExtra("source_id", sourceId)
        applyHeaders(intent, url, userAgent, headers)
        return runCatching { start(intent) }.isSuccess
    }

    fun recover(section: String, url: String, title: String?, ua: String?, headers: String?, position: Long, start: (Intent) -> Unit, sourceId: Long = -1): Boolean {
        val pref = preferred(section)
        if (pref == "fallback:native") return openNative(url, title, ua, headers, position, start, sourceId)
        return pref.startsWith("fallback:") && launchPackage(pref.substringAfter(':'), url, title, ua, headers, position, start)
    }

    // Open url externally. Returns true if an external app was actually launched.
    // [userAgent] is the source's UA; [httpHeaders] is the stored `Key: Value` per-line block from
    // ChannelEntity.httpHeaders (M3U `#EXTVLCOPT`/`#EXTHTTP`/`#KODIPROP`). Both are optional.
    fun launch(
        url: String,
        title: String? = null,
        subtitle: String? = null,
        userAgent: String? = null,
        httpHeaders: String? = null,
        /** Where to start, in ms — the item's saved resume point; 0 plays from the beginning. */
        startPositionMs: Long = 0L,
        section: String? = null,
    ): Boolean {
        if (section != null && launchPackage(preferred(section), url, title, userAgent, httpHeaders, startPositionMs)) return true
        return launch(url, title, subtitle, userAgent, httpHeaders, startPositionMs, audio = false)
    }

    fun choose(url: String, title: String?, subtitle: String?, userAgent: String?, httpHeaders: String?, position: Long, start: ((Intent) -> Unit)? = null) =
        launch(url, title, subtitle, userAgent, httpHeaders, position, audio = false, choose = true, start = start)

    fun launchLocal(file: tv.own.owntv.core.files.LocalFile): Boolean = launch(
        file.location, file.title, null, null, null, 0,
        audio = file.kind == tv.own.owntv.core.files.LocalFileKind.AUDIO,
    )

    private fun launch(
        url: String,
        title: String?,
        subtitle: String?,
        userAgent: String?,
        httpHeaders: String?,
        startPositionMs: Long,
        audio: Boolean,
        choose: Boolean = false,
        start: ((Intent) -> Unit)? = null,
    ): Boolean {
        val uri = uriFor(url)
        if (uri == null) {
            toast(localizedContext().getString(tv.own.owntv.core.R.string.player_external_could_not_open))
            return false
        }
        // Try the precise MIME first, then widen. VLC and MX Player advertise `video/*` but NOT every
        // specific type: a live channel ending `.ts` (video/mp2t) or `.m3u8` (application/x-mpegURL)
        // matched no activity at all and reported "no external player installed", even though the same
        // players happily took a movie's video/mp4. Falling back to `video/*`, and finally to the URI
        // with no type at all, gets live streams to the same players without touching the movie path.
        val candidates = if (audio) listOf("audio/*", null) else if (choose) listOf("video/*") + mimeCandidates(url) else mimeCandidates(url)
        for (mime in candidates) {
            val intent = Intent(Intent.ACTION_VIEW)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            if (mime != null) intent.setDataAndType(uri, mime) else intent.data = uri
            if (!choose || mime != null) applyHeaders(intent, url, userAgent, httpHeaders)
            // VLC and MX Player show this as the name of what is playing, instead of the URL.
            (if (title != null && subtitle != null) "$title · $subtitle" else title)?.let { intent.putExtra("title", it) }
            if (startPositionMs > 0) intent.putExtra("position", startPositionMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())

            if (context.packageManager.queryIntentActivities(intent, 0).isEmpty()) continue
            if (choose) {
                if (start != null) {
                    intent.flags = intent.flags and Intent.FLAG_ACTIVITY_NEW_TASK.inv()
                    intent.putExtra("return_result", true)
                }
                val chooser = Intent.createChooser(intent, null)
                if (mime != null) {
                    // Some TV browsers register for web links only. Include a bare
                    // URL option without passing video request headers to a browser.
                    val web = Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE)
                    chooser.putExtra(Intent.EXTRA_ALTERNATE_INTENTS, arrayOf(web))
                }
                if (start != null) return runCatching { start(chooser) }
                    .onFailure { toast(localizedContext().getString(tv.own.owntv.core.R.string.player_external_not_found)) }.isSuccess
                return startActivity(chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
            // The intent itself, never Intent.createChooser: only the system's own "Open with" window
            // offers Just once / Always, so a user can make one player the default.
            return startActivity(intent)
        }
        toast(localizedContext().getString(tv.own.owntv.core.R.string.player_external_not_found))
        return false
    }

    // Whether any installed app can handle a video URL.
    fun isAvailable(): Boolean {
        val probe = Intent(Intent.ACTION_VIEW)
            .setDataAndType("https://example.com/video.mp4".toUri(), "video/mp4")
        return context.packageManager.queryIntentActivities(probe, 0).isNotEmpty()
    }

    private fun startActivity(intent: Intent): Boolean =
        runCatching { context.startActivity(intent) }
            .onFailure { toast(localizedContext().getString(tv.own.owntv.core.R.string.player_external_not_found)) }
            .isSuccess

    // Attach the source User-Agent and per-channel headers to the intent, using the keys the common
    // Android players read. Local files need none of this, and an empty header set adds no extras.
    //
    // Keys, all de-facto rather than platform API:
    //  - "headers": String[] of alternating name/value — MX Player, and VLC for Android since 3.x.
    //  - "User-Agent": read by several players (incl. older VLC builds) as a standalone override.
    //  - "android.media.intent.extra.HTTP_HEADERS": the Bundle form some ExoPlayer-based players use.
    // A player that knows none of them ignores the extras entirely, which is the behaviour we had.
    private fun applyHeaders(intent: Intent, url: String, userAgent: String?, httpHeaders: String?) {
        if (url.toUri().scheme?.lowercase() !in NETWORK_SCHEMES) return
        val headers = LinkedHashMap<String, String>(4)
        userAgent?.takeIf { it.isNotBlank() }?.let { headers["User-Agent"] = it }
        // Per-channel headers win over the source UA: a playlist that sets its own User-Agent set it
        // for this specific stream, which is the more specific instruction (same order the in-app
        // engines apply them in).
        headers.putAll(StreamHeaders.decode(httpHeaders))
        if (headers.isEmpty()) return

        intent.putExtra("headers", headers.flatMap { listOf(it.key, it.value) }.toTypedArray())
        headers["User-Agent"]?.let { intent.putExtra("User-Agent", it) }
        intent.putExtra(
            "android.media.intent.extra.HTTP_HEADERS",
            Bundle().apply { headers.forEach { (k, v) -> putString(k, v) } },
        )
    }

    // Network scheme: hand the URL over verbatim; otherwise treat as a local file path.
    private fun uriFor(url: String): Uri? {
        val scheme = url.toUri().scheme?.lowercase()
        if (scheme in NETWORK_SCHEMES) return url.toUri()
        // A download or recording saved into a folder the user picked is already a shareable URI —
        // it needs no FileProvider, and wrapping it in one is impossible anyway. It is passed
        // through with the read grant the intent already carries. Whether the other app is allowed
        // to open it is then between it and the provider; before this, a document simply fell
        // through to File(), did not exist, and the external player silently refused to start.
        if (scheme == CONTENT_SCHEME) return url.toUri()
        val file = File(url)
        if (!file.exists()) return null
        val authority = context.packageName + ".fileprovider"
        return runCatching {
            FileProvider.getUriForFile(context, authority, file)
        }.getOrNull()
    }

    // MIME types to offer for a URL, most specific first, ending with an untyped attempt. Duplicates
    // are dropped so a plain video/* URL doesn't query the same intent twice.
    private fun mimeCandidates(url: String): List<String?> {
        val path = url.substringBefore('?').substringAfterLast('/', "")
        val ext = path.substringAfterLast('.', "").lowercase()
        val specific = when (ext) {
            "m3u8", "m3u" -> "application/x-mpegURL"
            "ts", "m2t", "mts" -> "video/mp2t"
            "mp4", "m4v", "mov", "3gp" -> "video/mp4"
            else -> "video/*"
        }
        return listOf(specific, "video/*", null).distinct()
    }

    // A blocking DataStore read — only the error toasts need it, never a successful launch.
    private fun localizedContext(): Context =
        AppLocale.wrap(context, LocaleStore.from(context).readBlocking())

    private fun toast(message: String) {
        Toast.makeText(context, message, Toast.LENGTH_LONG).show()
    }

    private companion object {
        /** URL schemes handed to the external player as-is (everything else is a local file path). */
        val NETWORK_SCHEMES = setOf("http", "https", "rtsp", "rtmp", "udp", "mms")

        /** A file saved into a folder the user picked through the system picker. */
        const val CONTENT_SCHEME = "content"
    }
}
