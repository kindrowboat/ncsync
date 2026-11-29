package town.kind.ncsync.engine

import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

/**
 * Nextcloud's Login Flow v2: the app gets an app password of its own, and the
 * user signs in on the server's own page in a browser, so the app never sees
 * their main password.
 *
 * 1. [start] posts to `index.php/login/v2` and gets a login page and a poll token.
 * 2. The app opens [Started.loginUrl] in the browser.
 * 3. [poll] (or [await]) asks the server, every few seconds, whether the user has
 *    approved; once they have, the reply holds the server, login name and app password.
 *
 * The poll token is sent only to the server the user typed: a poll endpoint on
 * another host is refused, not followed. The token is good for 20 minutes.
 */
class LoginFlow(
    private val http: OkHttpClient,
    /** Shown in the user's "Devices & sessions" list for the new app password. */
    private val userAgent: String = "ncsync",
) {
    class Started internal constructor(val loginUrl: String, val pollEndpoint: HttpUrl, internal val token: String) {
        override fun toString() = "LoginFlow.Started(login=$loginUrl)"
    }

    /**
     * What the server gave back once the user approved. [appPassword] is public
     * so the app can encrypt and keep it; nothing else should read it, and
     * [toString] leaves it out.
     */
    class Approved(val server: String, val loginName: String, val appPassword: String) {
        fun account() = Account(server, loginName, appPassword)
        override fun toString() = "LoginFlow.Approved($loginName @ $server)"
    }

    fun start(serverUrl: String): Started {
        val server = Account.normalise(serverUrl)
        val url = server.newBuilder().addPathSegments("index.php/login/v2").build()
        val req = Request.Builder().url(url).header("User-Agent", userAgent).post(ByteArray(0).toRequestBody()).build()
        val json = http.newCall(req).execute().use { r ->
            if (!r.isSuccessful) throw DavException(r.code, "POST index.php/login/v2: HTTP ${r.code}" +
                if (r.code == 404) " (not a Nextcloud server, or it has no Login Flow v2)" else "")
            runCatching { JSONObject(r.body!!.string()) }.getOrElse { throw DavException(r.code, "POST index.php/login/v2: the reply isn't JSON") }
        }
        val poll = json.optJSONObject("poll")
        val endpoint = poll?.optString("endpoint")?.toHttpUrlOrNull()
        val token = poll?.optString("token").orEmpty()
        val login = json.optString("login")
        if (endpoint == null || token.isEmpty() || login.isEmpty()) throw DavException(200, "POST index.php/login/v2: the reply has no poll endpoint, token or login page")
        if (endpoint.host != server.host || endpoint.scheme != server.scheme)
            throw DavException(200, "the server asked to be polled at ${endpoint.scheme}://${endpoint.host}, not ${server.scheme}://${server.host}; refused")
        return Started(login, endpoint, token)
    }

    /** One poll: the approval once the user has signed in, or null while still waiting. */
    fun poll(s: Started): Approved? {
        val req = Request.Builder().url(s.pollEndpoint).header("User-Agent", userAgent)
            .post(FormBody.Builder().add("token", s.token).build()).build()
        http.newCall(req).execute().use { r ->
            if (r.code == 404) return null
            if (!r.isSuccessful) throw DavException(r.code, "login poll: HTTP ${r.code}")
            val j = runCatching { JSONObject(r.body!!.string()) }.getOrElse { throw DavException(r.code, "login poll: the reply isn't JSON") }
            val server = j.optString("server"); val login = j.optString("loginName"); val pass = j.optString("appPassword")
            if (server.isEmpty() || login.isEmpty() || pass.isEmpty()) throw DavException(r.code, "login poll: the reply is missing the server, login name or app password")
            return Approved(server, login, pass)
        }
    }

    /**
     * Polls every [intervalMs] until the user approves, or throws
     * [LoginTimedOut] after [timeoutMs] (the server forgets the token after 20 minutes).
     */
    fun await(
        s: Started,
        intervalMs: Long = 2_000,
        timeoutMs: Long = 20 * 60_000,
        clock: () -> Long = System::currentTimeMillis,
        sleep: (Long) -> Unit = Thread::sleep,
    ): Approved {
        val until = clock() + timeoutMs
        while (true) {
            poll(s)?.let { return it }
            if (clock() + intervalMs > until) throw LoginTimedOut()
            sleep(intervalMs)
        }
    }
}

class LoginTimedOut : Exception("the sign-in wasn't approved in time; start again")
