package tv.own.owntv.player

import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import okhttp3.OkHttpClient
import okhttp3.Request

/** Short-lived, bounded memory for immutable progressive video. Never write media to disk. */
@androidx.annotation.OptIn(UnstableApi::class)
internal class FilmRanges {
    private data class Block(val start: Long, val bytes: ByteArray, val length: Long)
    private val blocks = ArrayDeque<Block>()
    private var source = ""
    private var expiry = 0L
    private var epoch = 0L

    @Synchronized fun clear() {
        blocks.clear()
        source = ""
        epoch++
    }

    @Synchronized private fun select(url: String): Long {
        if (url != source || android.os.SystemClock.elapsedRealtime() >= expiry) {
            clear()
            source = url
            expiry = android.os.SystemClock.elapsedRealtime() + 90_000
        }
        return epoch
    }

    @Synchronized private fun add(token: Long, block: Block) {
        if (epoch != token) return
        while (blocks.size >= 32) blocks.removeFirst()
        blocks.addLast(block)
    }

    private fun eligible(url: String): Boolean {
        val path = url.substringBefore('?').lowercase()
        return (path.startsWith("https://") || path.startsWith("http://")) &&
            (path.endsWith(".mp4") || path.endsWith(".mkv") || path.endsWith(".webm"))
    }

    fun warm(client: OkHttpClient, url: String) {
        if (!eligible(url)) return
        val token = select(url)
        val request = Request.Builder().url(url).header("Range", "bytes=0-65535")
            .header("User-Agent", tv.own.owntv.core.network.HttpClient.DEFAULT_USER_AGENT).build()
        client.newCall(request).execute().use { response ->
            if (response.code != 206 || response.cacheControl.noStore) return
            val range = response.header("Content-Range") ?: return
            if (!range.startsWith("bytes 0-65535/")) return
            val length = range.substringAfter('/').toLongOrNull() ?: return
            if (length >= 65536 && response.body.contentLength() == 65536L) {
                add(token, Block(0, response.body.source().readByteArray(65536), length))
            }
        }
    }

    fun wrap(upstream: DataSource, enabled: () -> Boolean): DataSource = object : DataSource by upstream {
        private var cached: Block? = null
        private var pending: DataSpec? = null
        private var reading = false
        private var offset = 0
        private var remaining = 0L
        private var token = -1L
        private var start = 0L
        private var total = -1L
        private var capture: ByteArray? = null
        private var filled = 0

        override fun open(dataSpec: DataSpec): Long {
            val url = dataSpec.uri.toString()
            if (enabled() && dataSpec.httpMethod == DataSpec.HTTP_METHOD_GET &&
                dataSpec.httpRequestHeaders.isEmpty() && eligible(url)) {
                token = select(url)
                val pos = dataSpec.position
                val block = synchronized(this@FilmRanges) {
                    blocks.lastOrNull { token == epoch && pos >= it.start && pos < it.start + it.bytes.size }
                }
                if (block != null) {
                    cached = block
                    pending = dataSpec
                    offset = (pos - block.start).toInt()
                    remaining = if (dataSpec.length == C.LENGTH_UNSET.toLong()) block.length - pos else dataSpec.length
                    return remaining
                }
            }
            reading = true
            val length = upstream.open(dataSpec)
            if (token >= 0 && dataSpec.length == C.LENGTH_UNSET.toLong() && length >= 65536 &&
                upstream.responseHeaders.none { it.key.equals("Cache-Control", true) && it.value.any { v -> v.contains("no-store", true) } }) {
                start = dataSpec.position
                total = start + length
                capture = ByteArray(65536)
            }
            return length
        }

        override fun getUri() = pending?.uri ?: upstream.uri

        override fun read(buffer: ByteArray, offsetInBuffer: Int, length: Int): Int {
            if (length == 0) return 0
            val block = cached
            if (block != null) {
                if (remaining <= 0) return C.RESULT_END_OF_INPUT
                val count = minOf(length, block.bytes.size - offset, remaining.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
                if (count > 0) {
                    block.bytes.copyInto(buffer, offsetInBuffer, offset, offset + count)
                    offset += count
                    remaining -= count
                    return count
                }
                val spec = checkNotNull(pending)
                cached = null
                pending = null
                reading = true
                upstream.open(spec.subrange(block.start + offset - spec.position))
            }
            val n = upstream.read(buffer, offsetInBuffer, length)
            val target = capture
            if (n > 0 && target != null) {
                val copied = minOf(n, target.size - filled)
                buffer.copyInto(target, filled, offsetInBuffer, offsetInBuffer + copied)
                filled += copied
                if (filled == target.size) {
                    add(token, Block(start, target, total))
                    capture = null
                }
            }
            return n
        }

        override fun close() {
            cached = null
            pending = null
            capture = null
            filled = 0
            token = -1
            if (reading) {
                reading = false
                upstream.close()
            }
        }
    }
}
