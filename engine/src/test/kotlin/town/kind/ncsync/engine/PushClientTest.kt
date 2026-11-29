package town.kind.ncsync.engine

import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class PushClientTest {
    private val server = MockWebServer().apply { start() }
    private val http = OkHttpClient()
    private val events = LinkedBlockingQueue<String>()
    private val listener = object : PushClient.Listener {
        override fun onConnected(firstTime: Boolean) { events += "connected first=$firstTime" }
        override fun onChange(fileIds: List<Long>?) { events += "change $fileIds" }
        override fun onRefused(message: String) { events += "refused $message" }
    }
    private val account get() = Account(server.url("/").toString(), "kim", "app-pass-1")
    private val wsUrl get() = server.url("/push/ws").toString()

    private val serverSockets = mutableListOf<WebSocket>()
    @AfterTest fun stop() {
        synchronized(serverSockets) { serverSockets.forEach { runCatching { it.close(1000, null) } } }
        // MockWebServer can time out waiting for a closing WebSocket; the assertions are already done.
        runCatching { server.shutdown() }
    }

    /** A fake push server: records what the client sends, then runs [script] once signed in. */
    private fun serve(script: (WebSocket) -> Unit, got: LinkedBlockingQueue<String> = LinkedBlockingQueue()): LinkedBlockingQueue<String> {
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) { synchronized(serverSockets) { serverSockets += webSocket } }
            override fun onMessage(webSocket: WebSocket, text: String) {
                got += text
                if (text.startsWith("listen")) script(webSocket)
            }
        }))
        return got
    }

    private fun next() = events.poll(5, TimeUnit.SECONDS)

    @Test fun signsInAndReportsFileIds() {
        val got = serve({ it.send("authenticated"); it.send("notify_file_id [12,34]"); it.send("notify_file") })
        val c = PushClient(http, account, wsUrl, listener).apply { start() }
        assertEquals("connected first=true", next())
        assertEquals("change [12, 34]", next())
        assertEquals("change null", next())
        assertEquals(listOf("kim", "app-pass-1", "listen notify_file_id"), List(3) { got.poll(5, TimeUnit.SECONDS) })
        c.close()
    }

    @Test fun refusedSignInStopsRetrying() {
        serve({ it.send("err: Invalid credentials") })
        val c = PushClient(http, account, wsUrl, listener, minBackoffMs = 10).apply { start() }
        assertEquals("refused Invalid credentials", next())
        assertNull(events.poll(300, TimeUnit.MILLISECONDS))
        assertEquals(1, server.requestCount)
        c.close()
    }

    @Test fun reconnectCountsAsAChange() {
        serve({ it.send("authenticated"); it.close(1001, "going away") })
        serve({ it.send("authenticated") })
        val c = PushClient(http, account, wsUrl, listener, minBackoffMs = 10).apply { start() }
        assertEquals("connected first=true", next())
        assertEquals("connected first=false", next())
        assertEquals("change null", next())
        c.close()
    }

    @Test fun parsesIdLists() {
        assertEquals(listOf(1L, 22L), PushClient.parseIds("[1, 22]"))
        assertEquals(emptyList(), PushClient.parseIds("[]"))
        assertNull(PushClient.parseIds("nope"))
    }
}
