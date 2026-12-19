package tv.own.owntv.player

import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/** Per-film loopback reader shared by both engines. The caller retains the original URL. */
internal class FilmRelay(
    private val client: OkHttpClient,
    private val origin: String,
    private val agent: String,
    private val small: Boolean,
    private val directOnly: () -> Unit = {},
) : Closeable {
    init {
        require(origin.none { it.isISOControl() } && origin.substringBefore('?').substringAfterLast('.').lowercase() in
            setOf("mp4", "mkv", "webm"))
    }
    private val path = "/${UUID.randomUUID()}.${origin.substringBefore('?').substringAfterLast('.').lowercase()}"
    private val server = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
    val url = "http://127.0.0.1:${server.localPort}$path"
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "Film range").apply { isDaemon = true } }
    private val calls = ConcurrentHashMap.newKeySet<Call>()
    private val sockets = ConcurrentHashMap.newKeySet<Socket>()
    private val epoch = AtomicLong()
    private val lock = Any()
    private var active: Socket? = null
    @Volatile private var identityChanged = false
    private var etag: String? = null
    @Volatile private var size = -1L
    private val cache = LinkedHashMap<Long, ByteArray>()
    private var used = 0
    private val limit = (if (small) 2 else 8) * 1024 * 1024
    @Volatile private var chunk = if (small) 256 * 1024 else 512 * 1024
    @Volatile private var parallel = true
    @Volatile var bypass = false
        private set
    @Volatile private var mbps = 0.0
    private val hits = AtomicLong()
    private val prediction = AtomicLong()
    private val slots = java.util.concurrent.Semaphore(2, true)
    @Volatile private var predictionCall: Call? = null
    @Volatile private var responseCode = 0

    /** Approximate variable-rate seeks only as a hint. The player's exact GET
     * remains authoritative and may read a subrange of this validated block. */
    fun predict(positionMs: Long, durationMs: Long) {
        val seq = prediction.incrementAndGet()
        predictionCall?.cancel()
        val total = size
        if (durationMs <= 0 || total < 524288 || !parallel || trimmed || bypass || server.isClosed) return
        val pos = ((positionMs.toDouble() / durationMs * total).toLong() - 65536).coerceIn(0, total - 1)
        val id = epoch.get()
        runCatching {
            worker.submit {
                if (seq == prediction.get() && synchronized(lock) { cache.none { pos >= it.key && pos - it.key < it.value.size } }) {
                    runCatching { fetch(id, pos, 256 * 1024, seq) }
                }
            }
        }
    }
    val stats: String get() = "${if (bypass) 0 else if (parallel) 2 else 1}× HTTP · ${mbps.toInt()} Mbps · ${hits.get()} ↺ · HTTP $responseCode"

    init {
        thread(isDaemon = true, name = "Film loopback") {
            while (!server.isClosed) {
                val peer = runCatching { server.accept() }.getOrNull() ?: break
                if (sockets.size >= 5 || server.isClosed) { peer.close(); continue }
                sockets.add(peer)
                thread(isDaemon = true, name = "Film request") {
                    try { peer.use { serve(it) } } catch (_: IOException) {
                        // A seek closes the old socket.
                    } finally { sockets.remove(peer) }
                }
            }
        }
    }

    private fun current(id: Long) {
        if (bypass || server.isClosed || id != epoch.get()) throw IOException()
    }

    private fun cancelCalls() = calls.forEach { it.cancel() }

    @Volatile private var trimmed = false
    fun trim() {
        trimmed = true
        parallel = false
        chunk = 128 * 1024
        synchronized(lock) { cache.clear(); used = 0 }
    }

    override fun close() {
        runCatching { server.close() }
        epoch.incrementAndGet()
        cancelCalls()
        sockets.forEach { runCatching { it.close() } }
        worker.shutdownNow()
        synchronized(lock) { cache.clear(); used = 0 }
    }

    private fun serve(peer: Socket) {
        peer.soTimeout = 4000
        val input = peer.getInputStream().buffered()
        val header = StringBuilder()
        while (header.length < 16384 && !header.endsWith("\r\n\r\n")) {
            val b = input.read()
            if (b < 0) return
            header.append(b.toChar())
        }
        val lines = header.toString().split("\r\n")
        if (!lines.first().startsWith("GET $path HTTP/1.") || !header.endsWith("\r\n\r\n")) return
        val range = lines.firstOrNull { it.startsWith("Range:", true) }?.substringAfter(':')?.trim()
        val start = range?.substringAfter("bytes=", "")?.substringBefore('-')?.toLongOrNull() ?: 0L
        val end = range?.substringAfter('-', "")?.toLongOrNull() ?: Long.MAX_VALUE
        if (start < 0 || start > Long.MAX_VALUE - 2097152 || end < start || range != null && !range.matches(Regex("bytes=[0-9]+-[0-9]*"))) return
        val id = synchronized(lock) {
            val next = epoch.incrementAndGet()
            active?.close()
            active = peer
            cancelCalls()
            next
        }
        val output = peer.getOutputStream()
        var sent = false
        var wholeStarted = false
        var last = end
        fun headers(total: Long) {
            if (sent) return
            last = minOf(end, total - 1)
            val status = if (range == null) "200 OK" else "206 Partial Content\r\nContent-Range: bytes $start-$last/$total"
            output.write(("HTTP/1.1 $status\r\nAccept-Ranges: bytes\r\nContent-Length: ${last - start + 1}\r\n" +
                "Content-Type: application/octet-stream\r\nConnection: close\r\n\r\n").toByteArray())
            sent = true
        }
        try {
            if (bypass) throw IOException()
            var cursor = start
            var index: java.util.concurrent.Future<ByteArray>? = null
            while (cursor <= last) {
                current(id)
                val cached = synchronized(lock) {
                    cache.entries.firstOrNull { cursor >= it.key && cursor - it.key < it.value.size }
                        ?.let { it.key to it.value }
                }
                val width = if (!sent) 128 * 1024 else chunk
                val second = cursor + width
                if (index?.isDone == true) {
                    val ready = index
                    if (runCatching { ready.get() }.isFailure) parallel = false
                    index = null
                }
                val ahead = if (sent && index == null && cached == null && parallel && second <= last) {
                    worker.submit<ByteArray> { fetch(id, second, width) }
                } else null
                val firstBlock = !sent
                var forwarded = 0
                val bytes = if (cached != null) {
                    hits.incrementAndGet()
                    cached.second.copyOfRange((cursor - cached.first).toInt(), cached.second.size)
                } else try {
                    val acceptFull = firstBlock && start == 0L && end == Long.MAX_VALUE
                    val onWhole: (() -> Unit)? = if (acceptFull) ({ wholeStarted = true }) else null
                    fetch(id, cursor, width, output = output, onWhole = onWhole) { block, offset, length, total ->
                        current(id)
                        headers(total)
                        val n = minOf(length.toLong(), last - cursor - forwarded + 1).toInt()
                        if (n > 0) {
                            output.write(block, offset, n)
                            forwarded += n
                        }
                    }
                } catch (e: IOException) {
                    if (forwarded > 0 || sent && firstBlock) throw e
                    if (ahead == null && index == null) throw e
                    synchronized(lock) {
                        current(id)
                        parallel = false
                        ahead?.cancel(true)
                        index?.cancel(true)
                        cancelCalls()
                    }
                    fetch(id, cursor, width)
                }
                if (bytes.isEmpty()) return
                current(id)
                if (firstBlock) {
                    headers(size)
                    // Probe a likely end-of-file MP4 index while the player consumes the header.
                    if (parallel && cursor == 0L && path.endsWith(".mp4") && size > 2_097_152 &&
                        !String(bytes, Charsets.ISO_8859_1).contains("moov")) {
                        index = worker.submit<ByteArray> { fetch(id, size - 131072, 131072) }
                    }
                }
                val count = minOf(bytes.size.toLong(), last - cursor + 1).toInt()
                if (forwarded < count) output.write(bytes, forwarded, count - forwarded)
                cursor += count
                if (ahead != null && !ahead.isCancelled && cursor == second) {
                    val next = try { ahead.get() } catch (_: Exception) {
                        current(id)
                        parallel = false
                        continue
                    }
                    current(id)
                    val take = minOf(next.size.toLong(), last - cursor + 1).toInt()
                    output.write(next, 0, take)
                    cursor += take
                }
            }
        } catch (_: Exception) {
            if (!sent && epoch.get() == id && !server.isClosed && !identityChanged && !wholeStarted) {
                bypass = true
                output.write("HTTP/1.1 302 Found\r\nLocation: $origin\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
            }
        } finally {
            synchronized(lock) {
                if (epoch.get() == id) {
                    epoch.incrementAndGet()
                    cancelCalls()
                    active = null
                }
            }
        }
    }

    private fun fetch(
        id: Long, pos: Long, width: Int, predictionId: Long? = null,
        output: java.io.OutputStream? = null, onWhole: (() -> Unit)? = null,
        forward: ((ByteArray, Int, Int, Long) -> Unit)? = null,
    ): ByteArray {
        slots.acquire()
        try {
            return download(id, pos, width, predictionId, output, onWhole, forward)
        } finally {
            slots.release()
        }
    }

    private fun download(
        id: Long, pos: Long, width: Int, predictionId: Long?, output: java.io.OutputStream?,
        onWhole: (() -> Unit)?, forward: ((ByteArray, Int, Int, Long) -> Unit)?,
    ): ByteArray {
        val tag = synchronized(lock) { current(id); etag }
        val last = minOf(pos + width - 1, if (tag == null) Long.MAX_VALUE else size - 1)
        val req = Request.Builder().url(origin).header("User-Agent", agent).header("Accept-Encoding", "identity")
            .header("Range", "bytes=$pos-$last").apply { if (tag != null) header("If-Range", tag) }.build()
        val call = client.newCall(req)
        synchronized(lock) {
            current(id)
            if (predictionId != null) {
                if (predictionId != prediction.get()) throw IOException()
                predictionCall = call
            }
            calls.add(call)
        }
        val then = System.nanoTime()
        try {
            call.execute().use { response ->
                responseCode = response.code
                current(id)
                if (LiveStreamQuirks.isSessionLimit(response.code)) {
                    LiveStreamQuirks.rememberSessionLimit(origin)
                    parallel = false
                    directOnly()
                }
                // Some servers ignore Range. Reuse that connection instead of closing
                // it and spending a second movie session on the exact same request.
                if (tag == null && onWhole != null && response.code == 200 && output != null &&
                    response.body.contentLength() > 0 && mediaHeader(response.peekBody(16).bytes())) {
                    val length = response.body.contentLength()
                    onWhole()
                    directOnly()
                    parallel = false
                    output.write(("HTTP/1.1 200 OK\r\nContent-Length: $length\r\n" +
                        "Content-Type: application/octet-stream\r\nConnection: close\r\n\r\n").toByteArray())
                    bypass = true
                    response.body.byteStream().copyTo(output, 32768)
                    return ByteArray(0)
                }
                val validator = response.header("ETag")
                if (tag == null && (response.code != 206 || validator == null || validator.startsWith("W/") ||
                        response.cacheControl.noStore)) directOnly()
                val total = response.header("Content-Range")?.substringAfterLast('/')?.toLongOrNull() ?: throw IOException()
                val actual = minOf(last, total - 1)
                val length = actual - pos + 1
                if (tag != null && (validator != tag || size != total)) {
                    synchronized(lock) {
                        current(id)
                        identityChanged = true
                        bypass = true
                    }
                    throw IOException()
                }
                if (response.code != 206 || total <= pos || length !in 1..width.toLong() ||
                    response.header("Content-Range") != "bytes $pos-$actual/$total" ||
                    validator == null || validator.length < 3 || !validator.startsWith('"') || !validator.endsWith('"') ||
                    response.cacheControl.noStore || response.body.contentLength() != length ||
                    response.header("Content-Encoding")?.equals("identity", true) == false ||
                    response.header("Content-Type").orEmpty().startsWith("text/", true)) throw IOException()
                // A validated demand read goes to the decoder as the bytes arrive.
                // Publish it to the cache only after the entire block has arrived.
                val block = ByteArray(length.toInt())
                val input = response.body.byteStream()
                var filled = 0
                var emitted = 0
                while (filled < block.size) {
                    val n = input.read(block, filled, block.size - filled)
                    if (n <= 0) throw IOException()
                    filled += n
                    if (pos == 0L && emitted == 0) {
                        if (filled < 8) continue
                        if (!mediaHeader(block)) throw IOException()
                    }
                    forward?.invoke(block, emitted, filled - emitted, total)
                    emitted = filled
                }
                if (emitted != block.size) throw IOException()
                val millis = ((System.nanoTime() - then) / 1_000_000).coerceAtLeast(1)
                synchronized(lock) {
                    current(id)
                    if (etag != null && (etag != validator || size != total)) {
                        identityChanged = true
                        bypass = true
                        throw IOException()
                    }
                    etag = validator
                    size = total
                    mbps = block.size * .008 / millis
                    if (!small && !trimmed) chunk = if (mbps >= 35) 1024 * 1024 else 512 * 1024
                    if (trimmed) return block
                    used += block.size - (cache.put(pos, block)?.size ?: 0)
                    while (used > limit) used -= cache.remove(cache.keys.first())!!.size
                }
                return block
            }
        } finally {
            calls.remove(call)
            if (predictionId != null) predictionCall = null
        }
    }

    private fun mediaHeader(bytes: ByteArray): Boolean {
        if (bytes.size < 8) return false
        val prefix = String(bytes, 4, 4, Charsets.US_ASCII)
        return prefix in setOf("ftyp", "moov", "mdat", "free", "wide") ||
            bytes[0] == 0x1a.toByte() && bytes[1] == 0x45.toByte() && bytes[2] == 0xdf.toByte() && bytes[3] == 0xa3.toByte()
    }
}
