package tv.own.owntv.player

import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.*
import org.junit.Test
import java.io.Closeable
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

class FilmRelayTest {
    private val client = OkHttpClient.Builder().callTimeout(10, TimeUnit.SECONDS).build()
    private val data = ByteArray(1_400_090) { (it % 251).toByte() }.apply { "ftyp".toByteArray().copyInto(this, 4) }
    private inner class Origin(val mode: String = "") : Closeable {
        val listener = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val url = "http://127.0.0.1:${listener.localPort}/movie.mp4"
        val starts = CopyOnWriteArrayList<Int>()
        val active = AtomicInteger()
        val peak = AtomicInteger()
        val pairs = CountDownLatch(2)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        @Volatile var invalid = false
        init {
            thread(isDaemon = true) {
                while (!listener.isClosed) {
                    val peer = runCatching { listener.accept() }.getOrNull() ?: break
                    thread(isDaemon = true) {
                        runCatching {
                            peer.use { socket ->
                                val input = socket.getInputStream().bufferedReader()
                                val lines = generateSequence { input.readLine() }.takeWhile { it.isNotEmpty() }.toList()
                                val range = lines.firstOrNull { it.startsWith("Range:", true) }?.substringAfter("bytes=")
                                val first = range?.substringBefore('-')?.toInt() ?: 0
                                val last = if (mode == "ignored") data.lastIndex else minOf(range?.substringAfter('-')?.toIntOrNull() ?: data.lastIndex, data.lastIndex)
                                starts.add(first)
                                val n = active.incrementAndGet()
                                peak.updateAndGet { maxOf(it, n) }
                                try {
                                    if (first > 0 && lines.none { it.equals("If-Range: \"file\"", true) }) invalid = true
                                    if (mode == "parallel" && first > 0) {
                                        pairs.countDown()
                                        pairs.await(2, TimeUnit.SECONDS)
                                    }
                                    if (mode == "slow" && first in 1..800000) {
                                        entered.countDown()
                                        release.await(4, TimeUnit.SECONDS)
                                    }
                                    val output = socket.getOutputStream()
                                    if (mode == "refuse" && first == 393216 && starts.count { it == first } == 1) {
                                        output.write("HTTP/1.1 429 Busy\r\nConnection: close\r\nContent-Length: 0\r\n\r\n".toByteArray())
                                        return@use
                                    }
                                    val tag = when {
                                        mode == "weak" -> "W/\"file\""
                                        mode == "changed" && first != 0 -> "\"other\""
                                        else -> "\"file\""
                                    }
                                    val status = if (range == null || mode == "ignored") "200 OK" else "206 Partial Content"
                                    val offset = if (mode == "bad") first + 1 else first
                                    output.write(("HTTP/1.1 $status\r\nContent-Range: bytes $offset-$last/${data.size}\r\n" +
                                        "ETag: $tag\r\nContent-Length: ${last - first + 1}\r\nConnection: close\r\n\r\n").toByteArray())
                                    if (mode == "split" && first == 0) {
                                        output.write(data, 0, 4096)
                                        output.flush()
                                        entered.countDown()
                                        release.await(5, TimeUnit.SECONDS)
                                        output.write(data, 4096, last - 4095)
                                    } else output.write(data, first, last - first + 1)
                                } finally { active.decrementAndGet() }
                            }
                        }
                    }
                }
            }
        }
        override fun close() { release.countDown(); listener.close() }
    }

    private fun get(relay: FilmRelay, range: String? = null) = client.newCall(Request.Builder()
        .url(relay.url).apply { if (range != null) header("Range", range) }.build()).execute()

    @Test fun firstBytesReachTheDecoderBeforeTheRestOfTheBlock() {
        Origin("split").use { source ->
            FilmRelay(client, source.url, "test", true).use { relay ->
                val read = java.util.concurrent.CompletableFuture.supplyAsync {
                    get(relay).use { response ->
                        val input = response.body.byteStream()
                        assertEquals(data[0].toInt(), input.read())
                        source.release.countDown()
                        input.readBytes()
                    }
                }
                assertTrue(source.entered.await(3, TimeUnit.SECONDS))
                assertTrue("reader should not wait for the rest of the range", source.release.await(2, TimeUnit.SECONDS))
                assertArrayEquals(data.copyOfRange(1, data.size), read.get(6, TimeUnit.SECONDS))
            }
        }
    }

    @Test fun validatedParallelReadAndCachedSeek() {
        Origin("parallel").use { source ->
            FilmRelay(client, source.url, "test", true).use { relay ->
                get(relay).use { assertArrayEquals(data, it.body.bytes()) }
                assertEquals(2, source.peak.get())
                assertFalse(source.invalid)
                val before = source.starts.size
                get(relay, "bytes=131070-131080").use {
                    assertEquals(206, it.code)
                    assertArrayEquals(data.copyOfRange(131070, 131081), it.body.bytes())
                }
                assertEquals(before, source.starts.size)
            }
        }
    }

    @Test fun invalidResponsesReturnToDirectPlayback() {
        for (mode in listOf("weak", "ignored", "bad")) {
            Origin(mode).use { source ->
                FilmRelay(client, source.url, "test", true).use { relay ->
                    get(relay).use { assertArrayEquals(data, it.body.bytes()) }
                    assertTrue(relay.bypass)
                    if (mode == "ignored") assertEquals(listOf(0), source.starts.toList())
                    if (mode == "weak") {
                        get(relay, "bytes=250000-250031").use {
                            assertArrayEquals(data.copyOfRange(250000, 250032), it.body.bytes())
                        }
                    }
                }
            }
        }
    }

    @Test fun refusalDowngradesWithoutLosingBytes() {
        Origin("refuse").use { source ->
            FilmRelay(client, source.url, "test", true).use { relay ->
                get(relay).use { assertArrayEquals(data, it.body.bytes()) }
                assertTrue(relay.stats.startsWith("1"))
            }
        }
    }

    @Test fun changedValidatorNeverSplicesFiles() {
        Origin("changed").use { source ->
            FilmRelay(client, source.url, "test", true).use { relay ->
                val read = runCatching { get(relay).use { it.body.bytes() } }
                assertTrue(read.isFailure)
                assertTrue(relay.bypass)
            }
        }
    }

    @Test fun seekSupersedesSlowReads() {
        Origin("slow").use { source ->
            FilmRelay(client, source.url, "test", true).use { relay ->
                get(relay).use {
                    assertTrue(source.entered.await(3, TimeUnit.SECONDS))
                    get(relay, "bytes=1000000-1000100").use { jump ->
                        assertArrayEquals(data.copyOfRange(1000000, 1000101), jump.body.bytes())
                    }
                }
            }
        }
    }

    @Test fun predictionRequestsTargetAndTrimReleasesCache() {
        Origin().use { source ->
            FilmRelay(client, source.url, "test", true).use { relay ->
                get(relay, "bytes=0-1023").use { assertEquals(1024, it.body.bytes().size) }
                relay.predict(500L, 1000L)
                val predicted = data.size / 2 - 65536
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
                while (predicted !in source.starts && System.nanoTime() < deadline) Thread.sleep(5)
                assertTrue(predicted in source.starts)
                get(relay, "bytes=700045-700090").use {
                    assertArrayEquals(data.copyOfRange(700045, 700091), it.body.bytes())
                }
                relay.trim()
                get(relay, "bytes=0-50").use { assertArrayEquals(data.copyOfRange(0, 51), it.body.bytes()) }
                assertEquals(2, source.starts.count { it == 0 })
            }
        }
    }
}
