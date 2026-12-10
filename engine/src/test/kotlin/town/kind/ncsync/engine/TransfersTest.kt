package town.kind.ncsync.engine

import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A fake Nextcloud with files in memory: GET with Range, PUT with preconditions, chunked upload v2. */
class TransfersTest {
    private lateinit var server: MockWebServer
    private val requests = mutableListOf<RecordedRequest>()
    private val files = mutableMapOf<String, Pair<ByteArray, String>>()   // rel -> (content, etag)
    private val uploads = mutableMapOf<String, MutableMap<String, ByteArray>>()  // upload id -> chunk -> bytes
    private var nextEtag = 1
    /** How many more GETs of a file to cut off halfway through the body, as the server did in finding (d). */
    private var cutGets = 0
    private lateinit var dir: File

    private val filesBase = "/cloud/remote.php/dav/files/user-7/pair/"
    private val uploadsBase = "/cloud/remote.php/dav/uploads/user-7/"

    @BeforeTest fun start() {
        dir = Files.createTempDirectory("ncsync-transfers").toFile()
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests += request
                val path = java.net.URLDecoder.decode(request.requestUrl!!.encodedPath, "UTF-8")
                return when {
                    path.startsWith(uploadsBase) -> upload(request, path.removePrefix(uploadsBase).trimEnd('/'))
                    path.startsWith(filesBase) -> file(request, path.removePrefix(filesBase).trimEnd('/')).apply {
                        if (request.method == "GET" && cutGets > 0) { cutGets--; setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY) }
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
    }

    @AfterTest fun stop() { server.shutdown(); dir.deleteRecursively() }

    private fun dav() = WebDav(OkHttpClient(), Account(server.url("/cloud/").toString(), "Login Name", "not-a-real-password"), "user-7", "pair")
    private fun transfers(chunkSize: Long = 4) = Transfers(dav(), chunkingV2 = true, chunkSize = chunkSize)

    private fun newEtag() = "e${nextEtag++}"
    private fun put(rel: String, bytes: ByteArray) = newEtag().also { files[rel] = bytes to it }

    private fun headers(r: MockResponse, rel: String) = r.setHeader("OC-ETag", "\"${files[rel]!!.second}\"").setHeader("OC-FileId", "00000777ocinstance")

    private fun preconditionFails(req: RecordedRequest, rel: String): Boolean {
        val current = files[rel]?.second
        req.getHeader("If-Match")?.let { if (current == null || it.trim('"') != current) return true }
        if (req.getHeader("If-None-Match") == "*" && current != null) return true
        return false
    }

    private fun file(req: RecordedRequest, rel: String): MockResponse = when (req.method) {
        "GET" -> {
            val (bytes, etag) = files[rel] ?: return MockResponse().setResponseCode(404)
            val range = req.getHeader("Range")?.removePrefix("bytes=")?.removeSuffix("-")?.toInt()
            val ifRange = req.getHeader("If-Range")?.trim('"')
            val base = MockResponse().setHeader("ETag", "\"$etag\"").setHeader("Last-Modified", "Sat, 28 Nov 2026 10:00:00 GMT")
            if (range != null && (ifRange == null || ifRange == etag) && range >= bytes.size)
                // As Nextcloud does: a Range starting at or past the end can't be satisfied.
                base.setResponseCode(416).setHeader("Content-Range", "bytes */${bytes.size}")
            else if (range != null && (ifRange == null || ifRange == etag))
                base.setResponseCode(206).setHeader("Content-Range", "bytes $range-${bytes.size - 1}/${bytes.size}")
                    .setBody(Buffer().write(bytes.copyOfRange(range, bytes.size)))
            else base.setBody(Buffer().write(bytes))
        }
        "PUT" -> if (preconditionFails(req, rel)) MockResponse().setResponseCode(412) else {
            val existed = rel in files
            put(rel, req.body.readByteArray())
            headers(MockResponse().setResponseCode(if (existed) 204 else 201), rel)
        }
        "PROPFIND" -> files[rel]?.let { (b, e) -> MockResponse().setResponseCode(207).setBody(multistatus(listOf("$filesBase$rel" to (e to b.size)))) }
            ?: MockResponse().setResponseCode(404)
        "MKCOL" -> MockResponse().setResponseCode(201)
        else -> MockResponse().setResponseCode(405)
    }

    private fun upload(req: RecordedRequest, rest: String): MockResponse {
        val id = rest.substringBefore('/'); val name = rest.substringAfter('/', "")
        return when {
            req.method == "MKCOL" -> if (id in uploads) MockResponse().setResponseCode(405) else { uploads[id] = sortedMapOf(); MockResponse().setResponseCode(201) }
            req.method == "PROPFIND" -> MockResponse().setResponseCode(207).setBody(multistatus(
                uploads[id]!!.map { (n, b) -> "$uploadsBase$id/$n" to ("c" to b.size) }))
            req.method == "PUT" -> { uploads[id]!![name] = req.body.readByteArray(); MockResponse().setResponseCode(201) }
            req.method == "MOVE" && name == ".file" -> {
                val rel = java.net.URLDecoder.decode(req.getHeader("Destination")!!.substringAfter(filesBase), "UTF-8")
                // Like Nextcloud: preconditions on this MOVE are tested against the source, so they fail.
                if (req.getHeader("If-None-Match") != null || req.getHeader("If-Match") != null) return MockResponse().setResponseCode(412)
                val bytes = uploads.remove(id)!!.values.fold(ByteArray(0)) { a, b -> a + b }
                assertEquals(req.getHeader("OC-Total-Length")!!.toInt(), bytes.size)
                put(rel, bytes)
                headers(MockResponse().setResponseCode(201), rel)
            }
            else -> MockResponse().setResponseCode(405)
        }
    }

    private fun multistatus(items: List<Pair<String, Pair<String, Int>>>) = buildString {
        append("""<?xml version="1.0"?><d:multistatus xmlns:d="DAV:" xmlns:oc="http://owncloud.org/ns">""")
        for ((href, v) in items) append("<d:response><d:href>${href.split('/').joinToString("/") { java.net.URLEncoder.encode(it, "UTF-8").replace("+", "%20") }}</d:href><d:propstat><d:prop>" +
            "<d:getetag>&quot;${v.first}&quot;</d:getetag><oc:fileid>777</oc:fileid><d:resourcetype/><d:getcontentlength>${v.second}</d:getcontentlength>" +
            "</d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>")
        append("</d:multistatus>")
    }

    private fun local(name: String, text: String) = File(dir, name).apply { parentFile.mkdirs(); writeText(text) }

    // ---- downloads ----

    @Test fun downloadWritesAtomicallyAndSetsMtime() {
        val etag = put("notes/ü a.md", "hello world".toByteArray())
        val target = File(dir, "notes/ü a.md")
        val res = transfers().download("notes/ü a.md", target, etag)
        assertEquals("hello world", target.readText())
        assertEquals(TransferResult(etag, -1, 11, Hashes.sha256("hello world".toByteArray())), res)
        assertEquals(WebDav.parseHttpDate("Sat, 28 Nov 2026 10:00:00 GMT"), target.lastModified())
        assertFalse(Transfers.partFile(target).exists())
        assertEquals(listOf("notes"), dir.list()!!.toList())
        assertEquals(listOf("ü a.md"), File(dir, "notes").list()!!.toList())
    }

    @Test fun interruptedDownloadResumesWithRange() {
        val etag = put("big.bin", "0123456789".toByteArray())
        val target = File(dir, "big.bin")
        Transfers.partFile(target).writeText("01234")
        File(dir, ".big.bin.ncsync-part-etag").writeText(etag)
        transfers().download("big.bin", target, etag)
        assertEquals("0123456789", target.readText())
        assertEquals("bytes=5-", requests.last().getHeader("Range"))
        assertEquals("\"$etag\"", requests.last().getHeader("If-Range"))
    }

    /** Bug (a), the tablet: a part already as long as the file made every run fail with 416. */
    @Test fun aPartAlreadyFullLengthStartsOverInsteadOf416() {
        val etag = put("big.bin", "0123456789".toByteArray())
        val target = File(dir, "big.bin")
        Transfers.partFile(target).writeText("0123456789")
        File(dir, ".big.bin.ncsync-part-etag").writeText(etag)
        val res = transfers().download("big.bin", target, etag)
        assertEquals("0123456789", target.readText())
        assertEquals(etag, res.etag)
        assertEquals(listOf("bytes=10-", null), requests.map { it.getHeader("Range") })
        assertFalse(Transfers.partFile(target).exists())
    }

    @Test fun aPartLongerThanTheFileStartsOverToo() {
        val etag = put("big.bin", "0123".toByteArray())
        val target = File(dir, "big.bin")
        Transfers.partFile(target).writeText("0123456789")
        File(dir, ".big.bin.ncsync-part-etag").writeText(etag)
        transfers().download("big.bin", target, etag)
        assertEquals("0123", target.readText())
    }

    /** Finding (d): a big download cut off mid-stream resumed only on the next run. Now it resumes at once. */
    @Test fun aDownloadCutOffMidStreamResumesInTheSameRun() {
        val etag = put("big.bin", "0123456789".toByteArray())
        val target = File(dir, "big.bin")
        cutGets = 1
        val res = transfers().download("big.bin", target, etag)
        assertEquals("0123456789", target.readText())
        assertEquals(TransferResult(etag, -1, 10, Hashes.sha256("0123456789".toByteArray()), resumedAt = 5), res)
        assertEquals(listOf(null, "bytes=5-"), requests.map { it.getHeader("Range") })
        assertEquals("\"$etag\"", requests.last().getHeader("If-Range"))
        assertFalse(Transfers.partFile(target).exists())
    }

    @Test fun cutOffTwiceFailsAndKeepsThePartForTheNextRun() {
        val etag = put("big.bin", "0123456789".toByteArray())
        val target = File(dir, "big.bin")
        cutGets = 2
        assertFailsWith<DavException> { transfers().download("big.bin", target, etag) }
        assertEquals(2, requests.size)
        assertFalse(target.exists())
        assertTrue(Transfers.partFile(target).length() in 5..9)
        // The next run picks it up from the part.
        transfers().download("big.bin", target, etag)
        assertEquals("0123456789", target.readText())
    }

    @Test fun partFromAnOlderVersionIsThrownAway() {
        val etag = put("big.bin", "new content".toByteArray())
        val target = File(dir, "big.bin")
        Transfers.partFile(target).writeText("old")
        File(dir, ".big.bin.ncsync-part-etag").writeText("stale")
        transfers().download("big.bin", target, etag)
        assertEquals("new content", target.readText())
        assertNull(requests.last().getHeader("Range"))
    }

    @Test fun serverChangedSinceThePartStartedMeansAFullDownload() {
        // The part matches the plan's ETag, but the server moved on; If-Range makes it send the whole file.
        put("big.bin", "0123456789".toByteArray())
        val target = File(dir, "big.bin")
        Transfers.partFile(target).writeText("abcde")
        File(dir, ".big.bin.ncsync-part-etag").writeText("planned")
        val res = transfers().download("big.bin", target, "planned")
        assertEquals("0123456789", target.readText())
        assertEquals(files["big.bin"]!!.second, res.etag)
    }

    @Test fun localScanSkipsPartFiles() {
        local("a.md", "x"); Transfers.partFile(File(dir, "b.md")).writeText("y"); File(dir, ".b.md.ncsync-part-etag").writeText("e")
        assertEquals(listOf("a.md"), LocalScanner.scan(dir.toPath()).map { it.path })
    }

    // ---- plain PUT ----

    @Test fun newUploadMustNotOverwrite() {
        val src = local("new.md", "mine")
        val t = Transfers(dav(), chunkingV2 = false)
        val res = t.upload("new.md", src, ifMatch = null)
        assertEquals("*", requests.last().getHeader("If-None-Match"))
        assertEquals((src.lastModified() / 1000).toString(), requests.last().getHeader("X-OC-Mtime"))
        assertEquals(777L, res.fileId)
        assertEquals(files["new.md"]!!.second, res.etag)
        // Someone else made it in the meantime: conflict, not overwrite.
        assertFailsWith<PreconditionFailed> { t.upload("new.md", local("other.md", "theirs"), ifMatch = null) }
        assertEquals("mine", String(files["new.md"]!!.first))
    }

    @Test fun replaceOnlyTheVersionThePlanSaw() {
        val etag = put("a.md", "v1".toByteArray())
        val t = Transfers(dav(), chunkingV2 = false)
        t.upload("a.md", local("a.md", "v2"), ifMatch = etag)
        assertEquals("v2", String(files["a.md"]!!.first))
        assertFailsWith<PreconditionFailed> { t.upload("a.md", local("a.md", "v3"), ifMatch = etag) }
        assertEquals("v2", String(files["a.md"]!!.first))
    }

    // ---- chunked upload v2 ----

    @Test fun largeFileGoesUpInChunks() {
        val src = local("big.bin", "0123456789")   // chunk size 4: 4 + 4 + 2
        val res = transfers().upload("sub/big.bin", src, ifMatch = null)
        assertEquals("0123456789", String(files["sub/big.bin"]!!.first))
        val chunkPuts = requests.filter { it.method == "PUT" }
        assertEquals(listOf("00001", "00002", "00003"), chunkPuts.map { it.requestUrl!!.pathSegments.last() })
        assertTrue(chunkPuts.all { it.getHeader("OC-Total-Length") == "10" && it.getHeader("Destination")!!.endsWith("/pair/sub/big.bin") })
        val move = requests.last()
        assertEquals("MOVE", move.method); assertNull(move.getHeader("If-None-Match"))
        assertEquals(files["sub/big.bin"]!!.second, res.etag)
        assertTrue(uploads.isEmpty())
    }

    @Test fun chunkedUploadResumesWhereItStopped() {
        val src = local("big.bin", "0123456789")
        val id = Transfers.uploadId("big.bin", src)
        uploads[id] = sortedMapOf("00001" to "0123".toByteArray(), "00002" to "45".toByteArray())  // second chunk cut short
        transfers().upload("big.bin", src, ifMatch = null)
        assertEquals("0123456789", String(files["big.bin"]!!.first))
        assertEquals(listOf("00002", "00003"), requests.filter { it.method == "PUT" }.map { it.requestUrl!!.pathSegments.last() })
    }

    @Test fun chunkedReplaceChecksTheDestinationBeforeMove() {
        val current = put("big.bin", "v1".toByteArray())
        transfers().upload("big.bin", local("big.bin", "0123456789"), ifMatch = current)
        assertEquals("0123456789", String(files["big.bin"]!!.first))
        assertNull(requests.last().getHeader("If-Match"))
    }

    @Test fun chunkedUploadRefusesANewerServerCopy() {
        val etag = put("big.bin", "old".toByteArray())
        put("big.bin", "someone else's".toByteArray())
        assertFailsWith<PreconditionFailed> { transfers().upload("big.bin", local("big.bin", "0123456789"), ifMatch = etag) }
        assertEquals("someone else's", String(files["big.bin"]!!.first))
        assertTrue(requests.none { it.method == "MOVE" })
    }

    @Test fun chunkedUploadRefusesAnotherFileWithTheSameEtag() {
        // The fake server reports file ID 777 for every file; the record says 778.
        val etag = put("big.bin", "v1".toByteArray())
        assertFailsWith<PreconditionFailed> { transfers().upload("big.bin", local("big.bin", "0123456789"), ifMatch = etag, knownFileId = 778) }
        assertEquals("v1", String(files["big.bin"]!!.first))
        assertTrue(requests.none { it.method == "MOVE" })
        // With the right ID it goes through.
        transfers().upload("big.bin", local("big.bin", "0123456789"), ifMatch = etag, knownFileId = 777)
        assertEquals("0123456789", String(files["big.bin"]!!.first))
    }

    @Test fun smallFilesSkipChunking() {
        transfers(chunkSize = 100).upload("a.md", local("a.md", "tiny"), ifMatch = null)
        assertEquals(listOf("PUT"), requests.map { it.method })
        assertTrue(requests.single().requestUrl!!.encodedPath.startsWith(filesBase))
    }

    @Test fun fileIdHeaderIsParsed() {
        val r = okhttp3.Response.Builder().request(okhttp3.Request.Builder().url("http://x/").build())
            .protocol(okhttp3.Protocol.HTTP_1_1).code(201).message("").header("OC-FileId", "00049458418ocb96bjbbs5t").build()
        assertEquals(49458418L, Transfers.fileIdOf(r))
    }

    /**
     * Finding (f): the replace-rename gives the new file its own date. On a desktop file system the date doesn't
     * come undone after a rename, so this checks the contract only; the undoing was seen on the phone.
     */
    @Test fun replaceKeepingDateKeepsTheNewFilesDate() {
        val old = File(dir, "a.md").apply { writeText("old"); setLastModified(1_600_000_000_000) }
        val new = File(dir, "a.md.part").apply { writeText("new"); setLastModified(1_700_000_000_000) }
        replaceKeepingDate(new, old)
        assertEquals("new", old.readText())
        assertEquals(1_700_000_000_000, old.lastModified())
        assertFalse(new.exists())
    }
}
