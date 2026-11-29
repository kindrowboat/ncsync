package town.kind.ncsync.engine

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * Listens to Nextcloud's Client Push (`notify_push`) WebSocket. Protocol, as
 * spike 0a used it: send the login name, then the app password, then
 * `listen notify_file_id`; the server answers `authenticated`, then sends
 * `notify_file` or `notify_file_id [ids…]` when files change (batched, about
 * every 20 s; a delete names only the parent folder's ID). Pings are answered
 * by OkHttp.
 *
 * [Listener.onChange] gets the IDs, or null when they aren't known: a plain
 * `notify_file`, or a reconnect, after which messages may have been missed.
 * The connection retries by itself with backoff (2 s doubling to 5 min) until
 * [close], except when the server refuses the sign-in.
 */
class PushClient(
    private val http: OkHttpClient,
    private val account: Account,
    private val webSocketUrl: String,
    private val listener: Listener,
    private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor(),
    private val minBackoffMs: Long = 2_000,
    private val maxBackoffMs: Long = 5 * 60_000,
) {
    interface Listener {
        fun onConnected(firstTime: Boolean) {}
        fun onChange(fileIds: List<Long>?)
        fun onDisconnected(reason: String) {}
        /** The server refused the sign-in; no more retries. */
        fun onRefused(message: String) {}
    }

    @Volatile private var closed = false
    private var socket: WebSocket? = null
    private var backoff = minBackoffMs
    private var everConnected = false

    fun start() = connect()

    fun close() {
        closed = true
        socket?.close(1000, "bye")
        scheduler.shutdownNow()
    }

    private fun connect() {
        if (closed) return
        val req = Request.Builder().url(webSocketUrl).build()
        socket = http.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                webSocket.send(account.loginName)
                webSocket.send(account.appPassword)
                webSocket.send("listen notify_file_id")
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                when {
                    text == "authenticated" -> {
                        backoff = minBackoffMs
                        val first = !everConnected
                        everConnected = true
                        listener.onConnected(first)
                        // Anything could have changed while we weren't listening.
                        if (!first) listener.onChange(null)
                    }
                    text.startsWith("err:") -> {
                        closed = true
                        webSocket.close(1000, null)
                        listener.onRefused(text.removePrefix("err:").trim())
                    }
                    text == "notify_file" -> listener.onChange(null)
                    text.startsWith("notify_file_id ") -> listener.onChange(parseIds(text.removePrefix("notify_file_id ")))
                }
            }

            // The server started closing: finish the close, then onClosed retries.
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(1000, null) }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = retry("$t")
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = retry("closed by the server ($code $reason)")
        })
    }

    private fun retry(reason: String) {
        if (closed) return
        listener.onDisconnected(reason)
        val wait = backoff
        backoff = (backoff * 2).coerceAtMost(maxBackoffMs)
        runCatching { scheduler.schedule({ connect() }, wait, TimeUnit.MILLISECONDS) }
    }

    internal companion object {
        /** `[1,2,3]` → the IDs; null if it isn't a JSON list of numbers. */
        fun parseIds(s: String): List<Long>? = runCatching {
            val t = s.trim()
            require(t.startsWith("[") && t.endsWith("]"))
            t.substring(1, t.length - 1).split(',').map { it.trim() }.filter { it.isNotEmpty() }.map { it.toLong() }
        }.getOrNull()
    }
}
