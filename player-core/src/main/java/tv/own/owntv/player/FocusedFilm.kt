package tv.own.owntv.player

import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** A single GET, from focus through playback. No range splice or second connection. */
internal class FocusedFilm(client: OkHttpClient, url: String, private val agent: String) : AutoCloseable {
    // ProgressiveMediaPeriod includes the ICY opt-in even for progressive video.
    // Omitting it makes a normal Media3 open miss this request and acquire a second slot.
    private val request = Request.Builder().url(url).header("User-Agent", agent).header(ICY, "1")
        .header("Accept-Encoding", "identity").build()
    private val call = client.newCall(request)
    private val io = client.dispatcher.executorService
    private val ready = CountDownLatch(1)
    private val response = AtomicReference<Response?>()
    private val claimed = AtomicBoolean()

    init {
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = ready.countDown()
            override fun onResponse(call: Call, response: Response) {
                this@FocusedFilm.response.set(response)
                if (call.isCanceled()) this@FocusedFilm.response.getAndSet(null)?.close()
                ready.countDown()
            }
        })
    }

    fun matches(url: String, ua: String) = request.url.toString() == url && agent == ua

    /** Called only on the loader thread. Keep the original final URL after redirects. */
    fun take(actual: Request): Response? {
        if (actual.url != request.url || actual.method != request.method ||
            actual.headers.names().any { actual.headers(it) != request.headers(it) } ||
            actual.header("User-Agent") != agent || !claimed.compareAndSet(false, true)) return null
        try {
            if (!ready.await(12, TimeUnit.SECONDS)) close()
        } catch (e: InterruptedException) {
            close()
            Thread.currentThread().interrupt()
            throw java.io.InterruptedIOException()
        }
        return response.getAndSet(null)
    }

    override fun close() {
        call.cancel()
        ready.countDown()
        // Closing an unread HTTP/1 body can drain the socket. Focus changes
        // and activity teardown arrive on Android's main thread.
        response.getAndSet(null)?.let { unused ->
            io.execute { runCatching { unused.close() } }
        }
    }

    private companion object {
        const val ICY = "Icy-MetaData"
    }
}
