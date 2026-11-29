package town.kind.ncsync.engine

import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LoginFlowTest {
    private lateinit var server: MockWebServer
    private val flow = LoginFlow(OkHttpClient(), userAgent = "ncsync test")
    private fun base() = server.url("/cloud").toString()

    @BeforeTest fun start() { server = MockWebServer().apply { start() } }
    @AfterTest fun stop() = server.shutdown()

    private fun started(endpoint: String = server.url("/cloud/index.php/login/v2/poll").toString()) = server.enqueue(MockResponse().setBody(
        """{"poll":{"token":"tok123","endpoint":"$endpoint"},"login":"${server.url("/cloud/index.php/login/v2/flow/abc")}"}"""))
    private fun approved() = server.enqueue(MockResponse().setBody(
        """{"server":"${base()}","loginName":"kim","appPassword":"app-pass-1"}"""))

    @Test fun startThenApprove() {
        started()
        val s = flow.start(base())
        assertTrue(s.loginUrl.endsWith("/login/v2/flow/abc"))
        val first = server.takeRequest()
        assertEquals("POST", first.method); assertEquals("/cloud/index.php/login/v2", first.path)
        assertEquals("ncsync test", first.getHeader("User-Agent"))

        server.enqueue(MockResponse().setResponseCode(404))
        assertNull(flow.poll(s))
        val p = server.takeRequest()
        assertEquals("/cloud/index.php/login/v2/poll", p.path); assertEquals("token=tok123", p.body.readUtf8())

        approved()
        val a = flow.poll(s)!!
        assertEquals("kim", a.loginName); assertEquals("app-pass-1", a.appPassword)
        assertEquals("Account(kim @ ${Account.normalise(base())})", a.account().toString())
        assertTrue("app-pass-1" !in a.toString() && "tok123" !in s.toString())
    }

    @Test fun awaitPollsUntilApproved() {
        started(); val s = flow.start(base())
        repeat(3) { server.enqueue(MockResponse().setResponseCode(404)) }
        approved()
        val slept = mutableListOf<Long>()
        val a = flow.await(s, intervalMs = 2_000, sleep = { slept += it })
        assertEquals("kim", a.loginName); assertEquals(listOf(2_000L, 2_000L, 2_000L), slept)
    }

    @Test fun awaitGivesUp() {
        started(); val s = flow.start(base())
        repeat(5) { server.enqueue(MockResponse().setResponseCode(404)) }
        var now = 0L
        assertFailsWith<LoginTimedOut> { flow.await(s, intervalMs = 1_000, timeoutMs = 3_000, clock = { now }, sleep = { now += it }) }
        assertEquals(4, server.requestCount - 1)   // polls at 0, 1, 2 and 3 s
    }

    @Test fun aPollEndpointOnAnotherHostIsRefused() {
        started(endpoint = "https://elsewhere.example/index.php/login/v2/poll")
        val e = assertFailsWith<DavException> { flow.start(base()) }
        assertTrue("refused" in e.message!!)
    }

    @Test fun noLoginFlowIsExplained() {
        server.enqueue(MockResponse().setResponseCode(404))
        val e = assertFailsWith<DavException> { flow.start(base()) }
        assertTrue("no Login Flow v2" in e.message!!)
    }
}
