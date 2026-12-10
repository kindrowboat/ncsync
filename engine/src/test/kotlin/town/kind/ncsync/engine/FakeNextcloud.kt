package town.kind.ncsync.engine

import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.json.JSONObject
import java.security.MessageDigest
import java.util.TreeMap

/**
 * A fake Nextcloud with a file tree in memory, for one user (`user-7`) and one
 * pair root (`pair`). It does what the executor and bulk upload need: PROPFIND
 * at any depth, GET, PUT with preconditions, MKCOL, DELETE with `If-Match`
 * (deleted items go to [trash]; like Nextcloud, `If-Match` on a folder is refused), MOVE with `Overwrite: F`, and the bulk
 * endpoint, which, like Nextcloud's, ignores preconditions and overwrites.
 * Folder ETags change when anything below them does.
 */
class FakeNextcloud : AutoCloseable {
    data class Node(val isDir: Boolean, val bytes: ByteArray = ByteArray(0), val etag: String, val fileId: Long, val mtime: Long = 0)

    val server = MockWebServer()
    val requests = mutableListOf<RecordedRequest>()
    /** Rel path in the pair -> node. "" is the pair root. */
    val nodes = TreeMap<String, Node>()
    val trash = mutableListOf<String>()
    private var next = 100L
    /** Paths whose next GET is cut off halfway through the body, as the server did in finding (d). */
    val cutOnce = mutableSetOf<String>()

    val filesBase = "/cloud/remote.php/dav/files/user-7/pair/"
    private val bulkPath = "/cloud/remote.php/dav/bulk"

    init {
        nodes[""] = Node(true, etag = etag(), fileId = id())
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = synchronized(this@FakeNextcloud) {
                requests += request
                val path = java.net.URLDecoder.decode(request.requestUrl!!.encodedPath, "UTF-8")
                when {
                    path == bulkPath && request.method == "POST" -> bulk(request)
                    path.startsWith(filesBase) || path == filesBase.trimEnd('/') ->
                        file(request, path.removePrefix(filesBase.trimEnd('/')).trim('/'))
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
    }

    override fun close() = server.shutdown()

    fun dav() = WebDav(OkHttpClient(), Account(server.url("/cloud/").toString(), "Login Name", "not-a-real-password"), "user-7", "pair")

    private fun etag() = "e${next++}"
    private fun id() = next++

    // ---- setting up and reading the tree ----

    fun mkdir(rel: String): Node = nodes[rel] ?: run {
        rel.parent()?.let { mkdir(it) }
        Node(true, etag = etag(), fileId = id()).also { nodes[rel] = it; touchAncestors(rel) }
    }

    fun putFile(rel: String, text: String, mtime: Long = 0): Node {
        rel.parent()?.let { mkdir(it) }
        val old = nodes[rel]
        return Node(false, text.toByteArray(), etag(), old?.fileId ?: id(), mtime).also { nodes[rel] = it; touchAncestors(rel) }
    }

    fun text(rel: String) = nodes[rel]?.let { String(it.bytes) }

    /** A listing as [RemoteLister] would give it. */
    fun snapshot() = remoteSnapshot(nodes.filterKeys { it.isNotEmpty() }.map { (p, n) ->
        RemoteEntry(p, n.isDir, n.fileId, n.etag, n.mtime, if (n.isDir) 0 else n.bytes.size.toLong())
    })

    private fun touchAncestors(rel: String) {
        var p: String? = rel.parent() ?: ""
        while (p != null) {
            nodes[p]?.let { nodes[p!!] = it.copy(etag = etag()) }
            p = if (p.isEmpty()) null else p.parent() ?: ""
        }
    }

    private fun under(rel: String) = nodes.keys.filter { rel.isEmpty() || it.isAtOrUnder(rel) }

    // ---- WebDAV ----

    private fun file(req: RecordedRequest, rel: String): MockResponse {
        val node = nodes[rel]
        return when (req.method) {
            "PROPFIND" -> {
                node ?: return MockResponse().setResponseCode(404)
                val paths = when (req.getHeader("Depth")) {
                    "0" -> listOf(rel)
                    "1" -> listOf(rel) + nodes.keys.filter { it != rel && it.isNotEmpty() && (it.parent() ?: "") == rel }
                    else -> under(rel)
                }
                MockResponse().setResponseCode(207).setBody(multistatus(paths))
            }
            "GET" -> {
                if (node == null || node.isDir) return MockResponse().setResponseCode(404)
                val r = MockResponse().setHeader("ETag", "\"${node.etag}\"")
                // As Nextcloud does; only when the test gave the file a date.
                if (node.mtime > 0) r.setHeader("Last-Modified", java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME
                    .format(java.time.Instant.ofEpochMilli(node.mtime).atZone(java.time.ZoneOffset.UTC)))
                if (cutOnce.remove(rel)) r.setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
                val from = req.getHeader("Range")?.removePrefix("bytes=")?.removeSuffix("-")?.toInt()
                if (from != null && req.getHeader("If-Range")?.trim('"') == node.etag && from < node.bytes.size)
                    r.setResponseCode(206).setHeader("Content-Range", "bytes $from-${node.bytes.size - 1}/${node.bytes.size}")
                        .setBody(Buffer().write(node.bytes.copyOfRange(from, node.bytes.size)))
                else r.setBody(Buffer().write(node.bytes))
            }
            "PUT" -> {
                if (preconditionFails(req, node)) return MockResponse().setResponseCode(412)
                if (nodes[rel.parent() ?: ""]?.isDir != true) return MockResponse().setResponseCode(409)
                val n = putFile(rel, req.body.readUtf8(), (req.getHeader("X-OC-Mtime")?.toLong() ?: 0) * 1000)
                MockResponse().setResponseCode(if (node == null) 201 else 204).setHeader("OC-ETag", "\"${n.etag}\"")
                    .setHeader("OC-FileId", "%08docinstance".format(n.fileId))
            }
            "MKCOL" -> when {
                node != null -> MockResponse().setResponseCode(405)
                nodes[rel.parent() ?: ""]?.isDir != true -> MockResponse().setResponseCode(409)
                else -> MockResponse().setResponseCode(201).setHeader("OC-FileId", "%08docinstance".format(mkdir(rel).fileId))
            }
            "DELETE" -> {
                node ?: return MockResponse().setResponseCode(404)
                // Like May First: If-Match on a folder DELETE is always refused.
                if (node.isDir && req.getHeader("If-Match") != null) return MockResponse().setResponseCode(412)
                if (preconditionFails(req, node)) return MockResponse().setResponseCode(412)
                trash += rel
                under(rel).forEach { nodes.remove(it) }
                touchAncestors(rel)
                MockResponse().setResponseCode(204)
            }
            "MOVE" -> {
                node ?: return MockResponse().setResponseCode(404)
                if (preconditionFails(req, node)) return MockResponse().setResponseCode(412)
                val to = java.net.URLDecoder.decode(req.getHeader("Destination")!!.substringAfter(filesBase), "UTF-8").trim('/')
                if (nodes.containsKey(to) && req.getHeader("Overwrite") == "F") return MockResponse().setResponseCode(412)
                if (nodes[to.parent() ?: ""]?.isDir != true) return MockResponse().setResponseCode(409)
                for (p in under(rel)) nodes[to + p.removePrefix(rel)] = nodes.remove(p)!!
                touchAncestors(rel); touchAncestors(to)
                MockResponse().setResponseCode(201)
            }
            else -> MockResponse().setResponseCode(405)
        }
    }

    private fun preconditionFails(req: RecordedRequest, node: Node?): Boolean {
        req.getHeader("If-Match")?.let { if (node == null || it.trim('"') != node.etag) return true }
        if (req.getHeader("If-None-Match") == "*" && node != null) return true
        return false
    }

    private fun multistatus(paths: List<String>) = buildString {
        append("""<?xml version="1.0"?><d:multistatus xmlns:d="DAV:" xmlns:oc="http://owncloud.org/ns">""")
        for (p in paths) {
            val n = nodes[p]!!
            val href = filesBase + p.split('/').joinToString("/") { java.net.URLEncoder.encode(it, "UTF-8").replace("+", "%20") } + if (n.isDir && p.isNotEmpty()) "/" else ""
            append("<d:response><d:href>$href</d:href><d:propstat><d:prop><d:getetag>&quot;${n.etag}&quot;</d:getetag><oc:fileid>${n.fileId}</oc:fileid>")
            append(if (n.isDir) "<d:resourcetype><d:collection/></d:resourcetype><oc:size>0</oc:size>"
                else "<d:resourcetype/><d:getcontentlength>${n.bytes.size}</d:getcontentlength>")
            append("</d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>")
        }
        append("</d:multistatus>")
    }

    // ---- bulk upload ----

    /** Parses the multipart/related body the way Nextcloud's MultipartRequestParser does. */
    private fun bulk(req: RecordedRequest): MockResponse {
        val type = req.getHeader("Content-Type")!!
        if (!type.startsWith("multipart/related")) return MockResponse().setResponseCode(400)
        val boundary = type.substringAfter("boundary=").trim('"')
        val body = req.body.readByteArray()
        val text = String(body, Charsets.ISO_8859_1)
        val out = JSONObject()
        var pos = text.indexOf("--$boundary\r\n")
        while (pos >= 0) {
            val headStart = pos + boundary.length + 4
            val headEnd = text.indexOf("\r\n\r\n", headStart)
            val headers = text.substring(headStart, headEnd).split("\r\n").associate {
                it.substringBefore(':').trim().lowercase() to String(it.substringAfter(':').trim().toByteArray(Charsets.ISO_8859_1), Charsets.UTF_8)
            }
            val len = headers["content-length"]?.toInt() ?: return MockResponse().setResponseCode(400)
            val md5 = headers["x-file-md5"] ?: return MockResponse().setResponseCode(400).setBody(out.toString())
            val content = body.copyOfRange(headEnd + 4, headEnd + 4 + len)
            val computed = MessageDigest.getInstance("MD5").digest(content).joinToString("") { "%02x".format(it) }
            if (computed != md5) return MockResponse().setResponseCode(400).setBody(out.toString())
            val userPath = headers.getValue("x-file-path")
            val rel = userPath.removePrefix("/pair/")
            if (nodes[rel.parent() ?: ""]?.isDir != true) {
                out.put(userPath, JSONObject().put("error", true).put("message", "parent missing"))
            } else {
                val n = putFile(rel, String(content), (headers["x-oc-mtime"]?.toLong() ?: 0) * 1000)
                out.put(userPath, JSONObject().put("error", false).put("etag", n.etag).put("fileid", "%08docinstance".format(n.fileId)))
            }
            val nextPos = text.indexOf("--$boundary", headEnd + 4 + len)
            pos = if (nextPos >= 0 && text.startsWith("--$boundary\r\n", nextPos)) nextPos else -1
        }
        return MockResponse().setResponseCode(200).setBody(out.toString())
    }
}
