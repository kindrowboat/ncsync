package town.kind.ncsync.engine

import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A fake Nextcloud that lives in a subfolder (`/cloud`) and whose DAV user ID
 * differs from the login name, so neither is taken for granted.
 */
class WebDavTest {
    private lateinit var server: MockWebServer
    private val http = OkHttpClient()
    private val requests = mutableListOf<RecordedRequest>()
    private var refuseInfinity = false
    private var lastSearchBody = ""

    // name -> (isDir, fileId, etag, size)
    private val tree = sortedMapOf(
        "" to Node(true, 100, "root1", 0),
        "notes" to Node(true, 101, "n1", 0),
        "notes/a b.md" to Node(false, 102, "f1", 12),
        "notes/sub" to Node(true, 103, "s1", 0),
        "notes/sub/ü.txt" to Node(false, 104, "f2", 3),
        "pic.jpg" to Node(false, 105, "f3", 5000),
    )
    data class Node(val isDir: Boolean, val id: Long, val etag: String, val size: Long)

    private val base = "/cloud/remote.php/dav/files/user-7/pair"

    @BeforeTest fun start() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests += request
                val path = request.requestUrl!!.encodedPath
                return when {
                    request.method == "GET" && path == "/cloud/status.php" -> json("""{"installed":true,"maintenance":false,"versionstring":"33.0.9","productname":"Nextcloud"}""")
                    request.method == "GET" && path == "/cloud/ocs/v2.php/cloud/user" -> json("""{"ocs":{"data":{"id":"user-7"}}}""")
                    request.method == "GET" && path == "/cloud/ocs/v2.php/cloud/capabilities" ->
                        json("""{"ocs":{"data":{"capabilities":{"dav":{"chunking":"1.0","bulkupload":"1.0"},"notify_push":{"endpoints":{"websocket":"wss://example.test/push/ws"}}}}}}""")
                    request.method == "PROPFIND" -> propfind(request)
                    request.method == "SEARCH" -> search(request)
                    else -> MockResponse().setResponseCode(405)
                }
            }
        }
        server.start()
    }

    @AfterTest fun stop() = server.shutdown()

    private fun account() = Account(server.url("/cloud/").toString(), "Login Name", "not-a-real-password")
    private fun dav() = WebDav(http, account(), "user-7", "pair")

    private fun json(s: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(s)

    private fun enc(rel: String) = rel.split('/').filter { it.isNotEmpty() }.joinToString("") {
        "/" + java.net.URLEncoder.encode(it, "UTF-8").replace("+", "%20")
    }

    private fun xmlFor(paths: List<String>) = buildString {
        append("""<?xml version="1.0"?><d:multistatus xmlns:d="DAV:" xmlns:oc="http://owncloud.org/ns" xmlns:s="http://sabredav.org/ns">""")
        for (p in paths) {
            val n = tree[p]!!
            append("<d:response><d:href>$base${enc(p)}${if (n.isDir) "/" else ""}</d:href><d:propstat><d:prop>")
            append("<d:getetag>&quot;${n.etag}&quot;</d:getetag><oc:fileid>${n.id}</oc:fileid>")
            append("<d:getlastmodified>Sat, 28 Nov 2026 10:00:00 GMT</d:getlastmodified>")
            if (n.isDir) append("<d:resourcetype><d:collection/></d:resourcetype><oc:size>${n.size}</oc:size>")
            else append("<d:resourcetype/><d:getcontentlength>${n.size}</d:getcontentlength>")
            append("</d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat>")
            append("<d:propstat><d:prop><oc:missing/></d:prop><d:status>HTTP/1.1 404 Not Found</d:status></d:propstat></d:response>")
        }
        append("</d:multistatus>")
    }

    private fun propfind(req: RecordedRequest): MockResponse {
        val segs = req.requestUrl!!.pathSegments.filter { it.isNotEmpty() }
        val prefix = listOf("cloud", "remote.php", "dav", "files", "user-7", "pair")
        if (segs.take(prefix.size) != prefix) return MockResponse().setResponseCode(404)
        val rel = segs.drop(prefix.size).joinToString("/")
        if (rel !in tree) return MockResponse().setResponseCode(404)
        val depth = req.getHeader("Depth")
        val paths = when (depth) {
            "0" -> listOf(rel)
            "1" -> listOf(rel) + tree.keys.filter { it != rel && it.parent().orEmpty() == rel }
            "infinity" -> if (refuseInfinity) return MockResponse().setResponseCode(403)
                else tree.keys.filter { rel == "" || it.isAtOrUnder(rel) }
            else -> return MockResponse().setResponseCode(400)
        }
        return MockResponse().setResponseCode(207).setBody(xmlFor(paths))
    }

    private fun search(req: RecordedRequest): MockResponse {
        val body = req.body.readUtf8()
        lastSearchBody = body
        val ids = Regex("<d:literal>(\\d+)</d:literal>").findAll(body).map { it.groupValues[1].toLong() }.toSet()
        val hits = tree.filter { it.value.id in ids }.keys.toList()
        // Ask about one ID outside the pair too: it comes back under another folder and must be dropped.
        val outside = """<d:response><d:href>/cloud/remote.php/dav/files/user-7/elsewhere/x.md</d:href><d:propstat><d:prop><oc:fileid>999</oc:fileid><d:getetag>"z"</d:getetag><d:resourcetype/></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>"""
        return MockResponse().setResponseCode(207).setBody(xmlFor(hits).replace("</d:multistatus>", "$outside</d:multistatus>"))
    }

    @Test fun normalisesServerAddresses() {
        assertEquals("https://cloud.example.org/", Account.normalise("cloud.example.org").toString())
        assertEquals("https://example.org/nextcloud", Account.normalise("https://example.org/nextcloud/").toString())
    }

    @Test fun probeReadsWhatTheServerOffers() {
        val info = ServerProbe.detect(http, account())
        assertEquals("user-7", info.userId)
        assertEquals("33.0.9", info.version)
        assertEquals("wss://example.test/push/ws", info.pushWebSocket)
        assertTrue(info.bulkUpload && info.chunkingV2)
        val ocs = requests.first { it.requestUrl!!.encodedPath.endsWith("/cloud/user") }
        assertEquals("true", ocs.getHeader("OCS-APIRequest"))
        assertTrue(ocs.getHeader("Authorization")!!.startsWith("Basic "))
    }

    @Test fun etagAndStat() {
        val d = dav()
        assertEquals("root1", d.etag())
        assertEquals(RemoteEntry("notes/a b.md", false, 102, "f1", 1795860000000, 12), d.stat("notes/a b.md"))
        assertNull(d.etag("nope"))
        assertEquals("0", requests.last().getHeader("Depth"))
    }

    @Test fun listAllUsesOneInfinityRequest() {
        val d = dav()
        val all = d.listAll()
        assertEquals(listOf("notes", "notes/a b.md", "notes/sub", "notes/sub/ü.txt", "pic.jpg"), all.map { it.path }.sorted())
        assertEquals(1, d.requestCount)
        assertEquals(103, all.first { it.path == "notes/sub" }.fileId)
        assertTrue(all.first { it.path == "notes/sub" }.isDir)
    }

    @Test fun listAllFallsBackToAWalkWhenInfinityIsRefused() {
        refuseInfinity = true
        val d = dav()
        val all = d.listAll()
        assertEquals(5, all.size)
        assertTrue(d.depthInfinityRefused)
        assertEquals(1 + 3, d.requestCount) // refused + root, notes, notes/sub
        d.listAll()
        assertEquals(4 + 3, d.requestCount) // remembered: no second Depth:infinity
    }

    @Test fun walkOnlyDescendsWhereAsked() {
        val d = dav()
        val entries = d.walk { it.path != "notes" }
        assertEquals(listOf("notes", "pic.jpg"), entries.map { it.path }.sorted())
        assertEquals(1, d.requestCount)
    }

    @Test fun searchByFileIdsKeepsOnlyThisPair() {
        val d = dav()
        val hits = d.searchByFileIds(listOf(104, 105, 999))
        assertEquals(listOf("notes/sub/ü.txt", "pic.jpg"), hits.map { it.path }.sorted())
        assertTrue("<d:href>/files/user-7/pair</d:href>" in lastSearchBody, lastSearchBody)
        assertTrue("<d:or>" in lastSearchBody)
        val sent = requests.last { it.method == "SEARCH" }
        assertEquals("/cloud/remote.php/dav/", sent.requestUrl!!.encodedPath)
    }

    private fun indexedStore(): InMemoryStateStore {
        val store = InMemoryStateStore()
        RemoteLister(dav()).snapshot(store) // first: a full listing, saved as the index
        return store
    }

    @Test fun remoteListerFirstListsEverythingAndSavesTheIndex() {
        val store = InMemoryStateStore()
        val d = dav()
        val r = RemoteLister(d).snapshot(store)
        assertTrue(r.fullListing)
        assertEquals(2, d.requestCount) // root ETag, then Depth:infinity
        assertEquals("root1", store.remoteIndex()!!.rootEtag)
        assertEquals(5, store.remoteIndex()!!.entries.size)
    }

    @Test fun remoteListerUsesTheIndexWhenRootEtagUnchanged() {
        val store = indexedStore()
        // Only one file has a sync record: the index, not the records, must fill the snapshot.
        store.put(FileRecord("pic.jpg", false, 105, "f3", 0, 5000, 0))
        val d = dav()
        val r = RemoteLister(d).snapshot(store)
        assertEquals(1, d.requestCount)
        assertEquals(5, r.snapshot.size)
    }

    @Test fun remoteListerDoesntRewriteAnUnchangedIndex() {
        val store = indexedStore()
        var writes = 0
        val counting = object : StateStore by store {
            override fun putRemoteIndex(index: RemoteIndex) { writes++; store.putRemoteIndex(index) }
        }
        RemoteLister(dav()).snapshot(counting)
        assertEquals(0, writes) // root ETag unchanged: the saved index stands
        tree[""] = tree[""]!!.copy(etag = "root2")
        RemoteLister(dav()).snapshot(counting)
        assertEquals(1, writes)
        assertEquals("root2", store.remoteIndex()!!.rootEtag)
    }

    @Test fun remoteListerWalksOnlyChangedFolders() {
        val store = indexedStore()
        // "notes/sub" changed on the server since the last listing, and so did its ancestors.
        tree["notes/sub/ü.txt"] = tree["notes/sub/ü.txt"]!!.copy(etag = "f2b")
        tree["notes/sub"] = tree["notes/sub"]!!.copy(etag = "s2")
        tree["notes"] = tree["notes"]!!.copy(etag = "n2")
        tree[""] = tree[""]!!.copy(etag = "root2")
        val d = dav()
        val r = RemoteLister(d).snapshot(store)
        assertEquals("f2b", r.snapshot["notes/sub/ü.txt"]!!.etag)
        assertEquals(5, r.snapshot.size)
        assertEquals(1 + 3, d.requestCount) // etag, then root, notes, notes/sub
        assertEquals("root2", store.remoteIndex()!!.rootEtag)
    }

    @Test fun remoteListerKeepsUnchangedSubtreesFromTheIndex() {
        val store = indexedStore()
        tree["pic.jpg"] = tree["pic.jpg"]!!.copy(etag = "f3b")
        tree.remove("notes/sub/ü.txt") // must NOT be noticed: notes' ETag is (wrongly) unchanged here
        tree[""] = tree[""]!!.copy(etag = "root2")
        val d = dav()
        val r = RemoteLister(d).snapshot(store)
        assertEquals(1 + 1, d.requestCount) // etag, root listing; "notes" unchanged, not entered
        assertEquals(setOf("notes", "notes/a b.md", "notes/sub", "notes/sub/ü.txt", "pic.jpg"), r.snapshot.paths)
        assertEquals("f3b", r.snapshot["pic.jpg"]!!.etag)
    }
}
