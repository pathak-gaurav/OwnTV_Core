package tv.own.owntv.player

import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.Closeable
import java.io.IOException
import java.io.File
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
    connectionLimit: Int = 2,
    private val diskRoot: File? = null,
    diskCacheMb: Int = DEFAULT_DISK_CACHE_MB,
    ramCacheMb: Int = if (small) 16 else 96,
    private val directOnly: () -> Unit = {},
) : Closeable {
    init {
        require(origin.none { it.isISOControl() } && origin.substringBefore('?').substringAfterLast('.').lowercase() in
            setOf("mp4", "mkv", "webm"))
    }
    private val path = "/${UUID.randomUUID()}.${origin.substringBefore('?').substringAfterLast('.').lowercase()}"
    private val server = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
    val url = "http://127.0.0.1:${server.localPort}$path"
    private val maxConnections = connectionLimit.coerceIn(1, if (small) 2 else 4)
    private val worker = Executors.newFixedThreadPool((maxConnections - 1).coerceAtLeast(1)) { r -> Thread(r, "Film range").apply { isDaemon = true } }
    private val calls = ConcurrentHashMap.newKeySet<Call>()
    private val sockets = ConcurrentHashMap.newKeySet<Socket>()
    private val epoch = AtomicLong()
    private val lock = Any()
    private var active: Socket? = null
    @Volatile private var identityChanged = false
    private var etag: String? = null
    @Volatile private var size = -1L
    private val cache = LinkedHashMap<Long, ByteArray>(16, .75f, true)
    // Spill complete validated blocks only. The private disk window is per movie
    // and is removed when playback stops, including after a decoder handoff.
    private data class DiskBlock(val file: File, val length: Int)
    private val diskCache = LinkedHashMap<Long, DiskBlock>(16, .75f, true)
    private var diskDirectory: File? = null
    private var diskUsed = 0L
    @Volatile private var diskLimit = diskCacheMb.coerceIn(0, MAX_DISK_CACHE_MB).toLong() * 1024 * 1024
    private val freeSpaceFloor = 512L * 1024 * 1024
    private var used = 0
    private val limit = ramCacheMb.coerceIn(2, if (small) 16 else 256) * 1024 * 1024
    @Volatile private var chunk = if (small) 256 * 1024 else 512 * 1024
    @Volatile private var parallel = maxConnections > 1
    @Volatile private var concurrency = minOf(2, maxConnections)
    private var successfulBatches = 0
    private var trialBaselineMbps = 0.0
    private var batchMbps = 0.0
    private var trialCooldown = 0
    private val downloaded = AtomicLong()
    private var lastStatsAt = System.nanoTime()
    private var lastStatsBytes = 0L
    private var sampledMbps = 0.0
    @Volatile var bypass = false
        private set
    @Volatile private var mbps = 0.0
    private val hits = AtomicLong()
    private val prediction = AtomicLong()
    private val slots = java.util.concurrent.Semaphore(maxConnections, true)
    @Volatile private var predictionCall: Call? = null
    @Volatile private var predictionTask: java.util.concurrent.Future<*>? = null
    @Volatile private var responseCode = 0

    /** Approximate variable-rate seeks only as a hint. The player's exact GET
     * remains authoritative and may read a subrange of this validated block. */
    fun predict(positionMs: Long, durationMs: Long) {
        val seq = prediction.incrementAndGet()
        predictionTask?.cancel(true)
        predictionCall?.cancel()
        val total = size
        if (durationMs <= 0 || total < 524288 || !parallel || trimmed || bypass || server.isClosed) return
        val pos = ((positionMs.toDouble() / durationMs * total).toLong() - 65536).coerceIn(0, total - 1)
        val id = epoch.get()
        runCatching {
            predictionTask = worker.submit {
                if (seq == prediction.get() && synchronized(lock) { cache.none { pos >= it.key && pos - it.key < it.value.size } &&
                        diskCache.none { pos >= it.key && pos - it.key < it.value.length } }) {
                    runCatching { fetch(id, pos, 256 * 1024, seq) }
                }
            }
        }
    }
    data class Metrics(val active: Int, val limit: Int, val speedMbps: Double, val ramBytes: Int,
                       val diskBytes: Long, val cacheHits: Long, val httpStatus: Int)

    fun metrics(): Metrics = synchronized(lock) {
        val now = System.nanoTime()
        val elapsed = now - lastStatsAt
        val bytes = downloaded.get()
        if (elapsed >= 250_000_000L) {
            sampledMbps = (bytes - lastStatsBytes) * 8000.0 / elapsed
            lastStatsAt = now
            lastStatsBytes = bytes
        }
        Metrics(calls.size, if (bypass) calls.size else if (parallel) concurrency else 1,
            sampledMbps, used, diskUsed, hits.get(), responseCode)
    }

    val stats: String get() = metrics().let {
        "${it.limit}x HTTP | ${it.speedMbps.toInt()} Mbps | ${it.cacheHits} hits | HTTP ${it.httpStatus}"
    }

    /** Only locally validated bytes are exposed to a metadata extractor. A miss
     * terminates that speculative inspection without opening another connection. */
    fun readPreparedAt(position: Long, target: ByteArray, offset: Int, count: Int): Int = synchronized(lock) {
        if (position < 0 || position >= size || count <= 0) return@synchronized if (count == 0) 0 else -1
        val block = cached(position) ?: return@synchronized -1
        val start = (position - block.first).toInt()
        val read = minOf(count, block.second.size - start)
        block.second.copyInto(target, offset, start, start + read)
        read
    }

    val preparedSize: Long get() = size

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

    private fun cached(pos: Long): Pair<Long, ByteArray>? {
        val ramKey = cache.entries.firstOrNull { pos >= it.key && pos - it.key < it.value.size }?.key
        if (ramKey != null) return ramKey to cache.getValue(ramKey)
        val diskKey = diskCache.entries.firstOrNull { pos >= it.key && pos - it.key < it.value.length }?.key
            ?: return null
        val block = diskCache.getValue(diskKey)
        val bytes = runCatching {
            if (block.file.length() == block.length.toLong()) block.file.readBytes() else null
        }.getOrNull()
        if (bytes != null && bytes.size == block.length) return diskKey to bytes
        removeDiskBlock(diskKey)
        return null
    }

    private fun removeDiskBlock(pos: Long) {
        diskCache.remove(pos)?.let { block ->
            diskUsed -= block.length
            runCatching { block.file.delete() }
        }
    }

    private fun spill(pos: Long, bytes: ByteArray) {
        val root = diskRoot ?: return
        if (trimmed || diskLimit == 0L || bytes.isEmpty()) return
        runCatching {
            val directory = diskDirectory ?: run {
                root.mkdirs()
                // Any files from a process killed by Android are untrusted and disposable.
                synchronized(cleanedRoots) {
                    if (cleanedRoots.add(root.absolutePath)) {
                        root.listFiles()?.filter { it.name.startsWith("film-") }?.forEach { it.deleteRecursively() }
                    }
                    File(root, "film-${UUID.randomUUID()}").also {
                        if (!it.mkdir()) return
                        diskDirectory = it
                    }
                }
            }
            if (bytes.size.toLong() > diskLimit) return
            removeDiskBlock(pos)
            // Reclaim our own oldest movie ranges before giving up on new data.
            // Leave space for Android and the catalog, even on a small TV drive.
            while (diskCache.isNotEmpty() &&
                (diskUsed + bytes.size > diskLimit || directory.usableSpace < freeSpaceFloor + bytes.size))
                removeDiskBlock(diskCache.keys.first())
            if (directory.usableSpace < freeSpaceFloor + bytes.size) return
            val file = File(directory, pos.toString())
            try {
                file.writeBytes(bytes)
                diskCache[pos] = DiskBlock(file, bytes.size)
                diskUsed += bytes.size
            } catch (_: IOException) {
                file.delete()
            }
        }
    }

    fun disableDiskCache() {
        synchronized(lock) {
            diskLimit = 0
            clearDiskCache()
        }
    }

    private fun clearCache() {
        cache.clear()
        used = 0
        clearDiskCache()
    }

    private fun clearDiskCache() {
        diskCache.clear()
        diskUsed = 0
        val directory = diskDirectory
        diskDirectory = null
        // Removing a large window can involve thousands of files. Keep decoder
        // handoffs and the TV UI free of that directory walk.
        if (directory != null) diskCleanup.execute { runCatching { directory.deleteRecursively() } }
    }

    @Volatile private var trimmed = false
    /** A prepared prefix can be handed to the actual player without another origin GET. */
    fun preload(): Boolean = runCatching {
        fetch(epoch.get(), 0L, if (small) 256 * 1024 else 512 * 1024)
        !bypass
    }.getOrDefault(false)

    fun preloadIndex(): Boolean {
        val total = size
        if (!path.endsWith(".mp4") || total <= 2_097_152 || !parallel || trimmed || bypass) return false
        val pos = total - minOf(total, 512L * 1024)
        val needsIndex = synchronized(lock) {
            val first = cached(0)?.second ?: return@synchronized false
            !String(first, 0, minOf(first.size, 128 * 1024), Charsets.ISO_8859_1).contains("moov") &&
                !containsCached(pos)
        }
        return needsIndex && runCatching {
            fetch(epoch.get(), pos, (total - pos).toInt())
            true
        }.getOrDefault(false)
    }

    private fun containsCached(pos: Long): Boolean =
        cache.any { (start, bytes) -> pos >= start && pos - start < bytes.size } ||
            diskCache.any { (start, block) -> pos >= start && pos - start < block.length }

    /** Use only a currently idle connection for the next episode's small prefix. */
    fun withSpareConnection(block: () -> Boolean): Boolean {
        if (!parallel || trimmed || bypass || maxConnections < 3 || !slots.tryAcquire()) return false
        return try { block() } finally { slots.release() }
    }

    fun matches(url: String, userAgent: String): Boolean =
        !bypass && !server.isClosed && origin == url && agent == userAgent

    /** Cancel an old decoder's reads while retaining only fully validated blocks. */
    fun detachReader() {
        synchronized(lock) {
            epoch.incrementAndGet()
            prediction.incrementAndGet()
            predictionTask?.cancel(true)
            runCatching { active?.close() }
            active = null
            cancelCalls()
        }
    }

    fun trim() {
        trimmed = true
        prediction.incrementAndGet()
        predictionTask?.cancel(true)
        predictionCall?.cancel()
        parallel = false
        chunk = 128 * 1024
        synchronized(lock) { clearCache() }
    }

    override fun close() {
        runCatching { server.close() }
        epoch.incrementAndGet()
        cancelCalls()
        sockets.forEach { runCatching { it.close() } }
        worker.shutdownNow()
        synchronized(lock) { clearCache() }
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
        if (start < 0 || start > Long.MAX_VALUE - 16L * 1024 * 1024 || end < start || range != null && !range.matches(Regex("bytes=[0-9]+-[0-9]*"))) return
        val id = synchronized(lock) {
            val next = epoch.incrementAndGet()
            prediction.incrementAndGet()
            predictionTask?.cancel(true)
            active?.close()
            active = peer
            cancelCalls()
            next
        }
        val output = peer.getOutputStream()
        var sent = false
        var wholeStarted = false
        var completed = false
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
                    cached(cursor)
                }
                val nominalWidth = if (!sent) 128 * 1024 else chunk
                // A small finite extractor or seek request should not keep another
                // upstream range open after the decoder has received all its bytes.
                val width = if (last == Long.MAX_VALUE) nominalWidth else
                    minOf(nominalWidth.toLong(), (last - cursor + 1).coerceAtLeast(if (cursor == 0L) 8L else 1L)).toInt()
                val second = cursor + width
                if (index?.isDone == true) {
                    val ready = index
                    if (runCatching { ready.get() }.isFailure) parallel = false
                    index = null
                }
                val batchStart = System.nanoTime()
                val batchCursor = cursor
                val ahead = if (sent && index == null && cached == null && parallel) {
                    (1 until concurrency).mapNotNull { offset ->
                        val pos = cursor + width.toLong() * offset
                        if (pos <= last && pos < size) worker.submit<ByteArray> { fetch(id, pos, width) }
                        else null
                    }
                } else emptyList()
                val firstBlock = !sent
                var forwarded = 0
                val bytes = if (cached != null) {
                    hits.incrementAndGet()
                    cached.second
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
                    if (ahead.isEmpty() && index == null) throw e
                    synchronized(lock) {
                        current(id)
                        parallel = false
                        ahead.forEach { it.cancel(true) }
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
                        !String(bytes, 0, minOf(bytes.size, 128 * 1024), Charsets.ISO_8859_1).contains("moov") &&
                        synchronized(lock) { !containsCached(size - 131072) }) {
                        index = worker.submit<ByteArray> { fetch(id, size - 131072, 131072) }
                    }
                }
                val offset = cached?.let { (cursor - it.first).toInt() } ?: 0
                val count = minOf((bytes.size - offset).toLong(), last - cursor + 1).toInt()
                if (forwarded < count) output.write(bytes, offset + forwarded, count - forwarded)
                cursor += count
                if (ahead.isNotEmpty() && cursor == second) {
                    var completed = true
                    for (future in ahead) {
                        val next = try { future.get() } catch (_: Exception) {
                            current(id)
                            parallel = false
                            completed = false
                            break
                        }
                        current(id)
                        val take = minOf(next.size.toLong(), last - cursor + 1).toInt()
                        if (take > 0) output.write(next, 0, take)
                        cursor += take
                    }
                    if (!completed) {
                        ahead.forEach { it.cancel(true) }
                        synchronized(lock) { current(id); cancelCalls() }
                    } else if (!trimmed && parallel) {
                        adaptConcurrency(cursor - batchCursor, System.nanoTime() - batchStart)
                    }
                }
            }
            completed = true
        } catch (_: Exception) {
            if (!sent && epoch.get() == id && !server.isClosed && !identityChanged && !wholeStarted) {
                bypass = true
                output.write("HTTP/1.1 302 Found\r\nLocation: $origin\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
            }
        } finally {
            synchronized(lock) {
                if (epoch.get() == id) {
                    // Only an abandoned/interrupted reader invalidates the epoch.
                    // Completing a finite request must not erase a seek prediction
                    // issued as soon as its last byte reached the decoder.
                    if (!completed) {
                        epoch.incrementAndGet()
                        cancelCalls()
                    }
                    active = null
                }
            }
        }
    }

    private fun adaptConcurrency(bytes: Long, elapsedNs: Long) {
        if (elapsedNs <= 0 || bytes <= 0) return
        val rate = bytes * 8000.0 / elapsedNs
        batchMbps = if (successfulBatches == 0) rate else batchMbps * .7 + rate * .3
        if (++successfulBatches < 3) return
        successfulBatches = 0
        if (trialBaselineMbps > 0) {
            if (batchMbps < trialBaselineMbps * 1.08) {
                concurrency = (concurrency - 1).coerceAtLeast(2)
                trialCooldown = 3
            }
            trialBaselineMbps = 0.0
            return
        }
        if (trialCooldown > 0) {
            trialCooldown--
            return
        }
        if (concurrency < maxConnections && batchMbps >= 20) {
            trialBaselineMbps = batchMbps
            concurrency++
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
                    val input = response.body.byteStream()
                    val buffer = ByteArray(32768)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        if (read == 0) continue
                        downloaded.addAndGet(read.toLong())
                        output.write(buffer, 0, read)
                    }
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
                    downloaded.addAndGet(n.toLong())
                    if (emitted == 0) {
                        if (pos == 0L) {
                            if (filled < 8) continue
                            if (!mediaHeader(block)) throw IOException()
                        }
                        // The total and strong validator are already validated at
                        // this point. Make them visible before sending the first
                        // bytes; the decoder may issue its next request immediately.
                        if (tag == null) synchronized(lock) {
                            current(id)
                            if (etag != null && (etag != validator || size != total)) {
                                identityChanged = true
                                bypass = true
                                throw IOException()
                            }
                            etag = validator
                            size = total
                        }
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
                    if (!trimmed && pos != 0L) {
                        chunk = if (small) {
                            when {
                                limit >= 8 * 1024 * 1024 && mbps >= 35 -> 1024 * 1024
                                limit >= 4 * 1024 * 1024 && mbps >= 12 -> 512 * 1024
                                else -> 256 * 1024
                            }
                        } else when {
                            mbps >= 85 -> 4 * 1024 * 1024
                            mbps >= 35 -> 2 * 1024 * 1024
                            mbps >= 12 -> 1024 * 1024
                            else -> 512 * 1024
                        }
                    }
                    if (trimmed) return block
                    used += block.size - (cache.put(pos, block)?.size ?: 0)
                    while (used > limit) {
                        val key = cache.keys.first()
                        val evicted = cache.remove(key)!!
                        used -= evicted.size
                        spill(key, evicted)
                    }
                }
                return block
            }
        } finally {
            calls.remove(call)
            if (predictionId != null) synchronized(lock) { if (predictionCall === call) predictionCall = null }
        }
    }

    companion object {
        const val DEFAULT_DISK_CACHE_MB = 2048
        const val MAX_DISK_CACHE_MB = 4096
        val diskCacheChoicesMb = listOf(0, 256, 512, 1024, DEFAULT_DISK_CACHE_MB, MAX_DISK_CACHE_MB)
        private val cleanedRoots = ConcurrentHashMap.newKeySet<String>()
        private val diskCleanup = Executors.newSingleThreadExecutor { task ->
            Thread(task, "Film cache cleanup").apply { isDaemon = true }
        }
    }

    private fun mediaHeader(bytes: ByteArray): Boolean {
        if (bytes.size < 8) return false
        val prefix = String(bytes, 4, 4, Charsets.US_ASCII)
        return prefix in setOf("ftyp", "moov", "mdat", "free", "wide") ||
            bytes[0] == 0x1a.toByte() && bytes[1] == 0x45.toByte() && bytes[2] == 0xdf.toByte() && bytes[3] == 0xa3.toByte()
    }
}
