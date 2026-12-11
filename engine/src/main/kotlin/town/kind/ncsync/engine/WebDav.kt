package town.kind.ncsync.engine

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject
import org.w3c.dom.Element
import java.io.InputStream
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory

/**
 * A Nextcloud account: the server address the user typed, the login name and
 * an app password. Nothing about the server is assumed; see [ServerProbe].
 */
class Account(serverUrl: String, val loginName: String, internal val appPassword: String) {
    /** Normalised: no trailing slash, so a server in a subfolder (`https://host/nextcloud`) works. */
    val server: HttpUrl = normalise(serverUrl)
    internal val authHeader: String = Credentials.basic(loginName, appPassword, Charsets.UTF_8)

    override fun toString() = "Account($loginName @ $server)"

    companion object {
        fun normalise(url: String): HttpUrl {
            val withScheme = if ("://" in url) url.trim() else "https://${url.trim()}"
            val u = withScheme.toHttpUrl()
            val segs = u.pathSegments.filter { it.isNotEmpty() }
            return u.newBuilder().query(null).fragment(null).encodedPath("/").apply {
                segs.forEach { addPathSegment(it) }
            }.build()
        }
    }
}

open class DavException(val status: Int, message: String) : Exception(message)

/** What the server offers, found out at sign-in rather than assumed. */
data class ServerInfo(
    val version: String?,
    val productName: String?,
    /** The user ID used in DAV paths. Often the login name, but not always. */
    val userId: String,
    /** `notify_push` WebSocket URL, if Client Push is installed. */
    val pushWebSocket: String?,
    val bulkUpload: Boolean,
    val chunkingV2: Boolean,
)

object ServerProbe {
    fun detect(http: OkHttpClient, account: Account): ServerInfo {
        val status = getJson(http, account, "status.php", ocs = false)
        if (status.optBoolean("maintenance")) throw DavException(503, "server is in maintenance mode")
        val user = getJson(http, account, "ocs/v2.php/cloud/user?format=json").getJSONObject("ocs").getJSONObject("data")
        val caps = getJson(http, account, "ocs/v2.php/cloud/capabilities?format=json")
            .getJSONObject("ocs").getJSONObject("data").optJSONObject("capabilities") ?: JSONObject()
        val dav = caps.optJSONObject("dav")
        return ServerInfo(
            version = status.optString("versionstring").ifEmpty { null },
            productName = status.optString("productname").ifEmpty { null },
            userId = user.getString("id"),
            pushWebSocket = caps.optJSONObject("notify_push")?.optJSONObject("endpoints")?.optString("websocket")?.ifEmpty { null },
            bulkUpload = dav?.has("bulkupload") == true,
            chunkingV2 = dav?.has("chunking") == true,
        )
    }

    private fun getJson(http: OkHttpClient, account: Account, path: String, ocs: Boolean = true): JSONObject {
        val url = (account.server.toString().trimEnd('/') + "/" + path).toHttpUrl()
        val req = Request.Builder().url(url).header("Authorization", account.authHeader).apply {
            if (ocs) header("OCS-APIRequest", "true")
            header("Accept", "application/json")
        }.build()
        http.newCall(req).execute().use { r ->
            if (!r.isSuccessful) {
                val hint = if (r.code == 401) " (not signed in: check the login name and app password)" else ""
                val said = r.body?.string()?.let { Regex("<message>(.*?)</message>|\"message\":\"(.*?)\"").find(it) }
                    ?.groupValues?.drop(1)?.firstOrNull { it.isNotEmpty() }?.let { ": $it" } ?: ""
                throw DavException(r.code, "GET ${path.substringBefore('?')}: HTTP ${r.code}$hint$said")
            }
            return JSONObject(r.body!!.string())
        }
    }
}

/**
 * The few WebDAV calls the engine needs, for one folder pair whose root is
 * [rootPath] (relative to the user's files, e.g. `Documents/vault`). Entries
 * come back with paths relative to that root.
 */
class WebDav(
    internal val http: OkHttpClient,
    internal val account: Account,
    internal val userId: String,
    rootPath: String,
) {
    private val rootSegments = rootPath.split('/').filter { it.isNotEmpty() }
    private val filesSegments = account.server.pathSegments.filter { it.isNotEmpty() } + listOf("remote.php", "dav", "files", userId)

    /** Learned at run time: does the server refuse `Depth: infinity`? */
    @Volatile var depthInfinityRefused = false
        private set

    var requestCount = 0
        private set

    fun url(rel: RelPath, dir: Boolean = false): HttpUrl = account.server.newBuilder().encodedPath("/").apply {
        (filesSegments + rootSegments + rel.split('/').filter { it.isNotEmpty() }).forEach { addPathSegment(it) }
        if (dir) addPathSegment("")
    }.build()

    /** The root's (or a folder's) ETag, or null if it doesn't exist. One small request. */
    fun etag(rel: RelPath = ""): String? {
        val (code, entries) = propfind(rel, "0", PROPS_ETAG)
        if (code == 404) return null
        return entries.firstOrNull()?.etag
    }

    /** The root itself, with its file ID and ETag, or null if it doesn't exist. */
    fun stat(rel: RelPath = ""): RemoteEntry? {
        val (code, entries) = propfind(rel, "0", PROPS_FULL)
        return if (code == 404) null else entries.firstOrNull()
    }

    /** One folder's direct children (not the folder itself). */
    fun list(rel: RelPath): List<RemoteEntry> {
        val (code, entries) = propfind(rel, "1", PROPS_FULL)
        if (code == 404) throw DavException(404, "no such folder: /$rel")
        return entries.filter { it.path != rel }
    }

    /**
     * Everything under the root. One `Depth: infinity` request when the server
     * allows it; otherwise a parallel `Depth: 1` walk, remembered for next time.
     */
    fun listAll(parallelism: Int = 4): List<RemoteEntry> {
        if (!depthInfinityRefused) {
            val (code, entries) = propfind("", "infinity", PROPS_FULL, allowRefusal = true)
            when (code) {
                207 -> return entries.filter { it.path.isNotEmpty() }
                400, 403, 501 -> depthInfinityRefused = true
                404 -> throw DavException(404, "no such folder: the pair root")
                else -> throw DavException(code, "PROPFIND Depth:infinity: HTTP $code")
            }
        }
        return walk(parallelism) { true }
    }

    /**
     * [rel] and everything under it, or null if [rel] is gone. `Depth: infinity`
     * when the server allows it, otherwise a `Depth: 1` walk from [rel].
     */
    fun listTree(rel: RelPath, parallelism: Int = 4): List<RemoteEntry>? {
        if (!depthInfinityRefused) {
            val (code, entries) = propfind(rel, "infinity", PROPS_FULL, allowRefusal = true)
            when (code) {
                207 -> return entries
                404 -> return null
                else -> depthInfinityRefused = true
            }
        }
        val top = stat(rel) ?: return null
        return listOf(top) + walk(parallelism, from = rel) { true }
    }

    /**
     * A `Depth: 1` walk from [from] (the root by default), [parallelism] folders at a time.
     * [descend] decides which folders to go into: pass a check against the
     * recorded folder ETags to visit only what changed.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun walk(parallelism: Int = 4, from: RelPath = "", descend: (RemoteEntry) -> Boolean): List<RemoteEntry> = runBlocking {
        val io = Dispatchers.IO.limitedParallelism(parallelism)
        val out = mutableListOf<RemoteEntry>()
        var frontier = listOf(from)
        while (frontier.isNotEmpty()) {
            val level = coroutineScope { frontier.map { p -> async(io) { list(p) } }.awaitAll() }.flatten()
            out += level
            frontier = level.filter { it.isDir && descend(it) }.map { it.path }
        }
        out
    }

    /**
     * Finds files by `oc:fileid` with one batched WebDAV `SEARCH`. Returns
     * entries for the IDs found inside this pair's root; IDs elsewhere in the
     * account, or gone, are left out.
     */
    fun searchByFileIds(ids: Collection<Long>): List<RemoteEntry> {
        if (ids.isEmpty()) return emptyList()
        val conds = ids.distinct().joinToString("") { "<d:eq><d:prop><oc:fileid/></d:prop><d:literal>$it</d:literal></d:eq>" }
        val where = if (ids.distinct().size == 1) conds else "<d:or>$conds</d:or>"
        val scope = "/" + (listOf("files", userId) + rootSegments).joinToString("/") { escapeXml(it) }
        val body = """<?xml version="1.0"?>
<d:searchrequest xmlns:d="DAV:" xmlns:oc="http://owncloud.org/ns">
 <d:basicsearch>
  <d:select><d:prop><d:getetag/><oc:fileid/><d:getlastmodified/><d:getcontentlength/><d:resourcetype/><oc:size/></d:prop></d:select>
  <d:from><d:scope><d:href>$scope</d:href><d:depth>infinity</d:depth></d:scope></d:from>
  <d:where>$where</d:where>
  <d:orderby/>
 </d:basicsearch>
</d:searchrequest>"""
        val searchUrl = account.server.newBuilder().encodedPath("/").apply {
            (account.server.pathSegments.filter { it.isNotEmpty() } + listOf("remote.php", "dav", "")).forEach { addPathSegment(it) }
        }.build()
        val req = Request.Builder().url(searchUrl).header("Authorization", account.authHeader)
            .method("SEARCH", body.toRequestBody(XML)).build()
        execute(req).use { r ->
            if (r.code != 207) throw DavException(r.code, "SEARCH: HTTP ${r.code}")
            return parseMultistatus(r.body!!.byteStream()).filter { it.path.isNotEmpty() }
        }
    }

    private fun propfind(rel: RelPath, depth: String, body: String, allowRefusal: Boolean = false): Pair<Int, List<RemoteEntry>> {
        val req = Request.Builder().url(url(rel, dir = rel.isEmpty()))
            .header("Authorization", account.authHeader)
            .header("Depth", depth)
            .method("PROPFIND", body.toRequestBody(XML)).build()
        execute(req).use { r ->
            return when {
                r.code == 207 -> 207 to parseMultistatus(r.body!!.byteStream())
                r.code == 404 -> 404 to emptyList()
                allowRefusal && r.code in setOf(400, 403, 501) -> r.code to emptyList()
                r.code == 401 -> throw DavException(401, "not signed in: check the login name and app password")
                else -> throw DavException(r.code, "PROPFIND /$rel Depth:$depth: HTTP ${r.code}")
            }
        }
    }

    /**
     * Where each item in the user's Nextcloud trash bin came from
     * (`nc:trashbin-original-location`, relative to the user's files), or null
     * if the server has no trash bin. Read-only.
     */
    fun trashbinOriginalLocations(): List<String>? {
        val url = account.server.newBuilder().encodedPath("/").apply {
            (account.server.pathSegments.filter { it.isNotEmpty() } + listOf("remote.php", "dav", "trashbin", userId, "trash", "")).forEach { addPathSegment(it) }
        }.build()
        val body = """<?xml version="1.0"?><d:propfind xmlns:d="DAV:" xmlns:nc="http://nextcloud.org/ns"><d:prop><nc:trashbin-original-location/></d:prop></d:propfind>"""
        val req = Request.Builder().url(url).header("Authorization", account.authHeader).header("Depth", "1")
            .method("PROPFIND", body.toRequestBody(XML)).build()
        execute(req).use { r ->
            if (r.code != 207) return null
            val doc = secureDocumentBuilder().parse(r.body!!.byteStream())
            val nodes = doc.getElementsByTagNameNS("http://nextcloud.org/ns", "trashbin-original-location")
            return (0 until nodes.length).map { nodes.item(it).textContent.trim() }
        }
    }

    /** [rel] as a path in the user's files, as the bulk endpoint wants it: `/Documents/vault/notes/a.md`. */
    internal fun userPath(rel: RelPath): String =
        "/" + (rootSegments + rel.split('/').filter { it.isNotEmpty() }).joinToString("/")

    /** The bulk upload endpoint, `/remote.php/dav/bulk`. */
    internal fun bulkUrl(): HttpUrl = account.server.newBuilder().encodedPath("/").apply {
        (account.server.pathSegments.filter { it.isNotEmpty() } + listOf("remote.php", "dav", "bulk")).forEach { addPathSegment(it) }
    }.build()

    /** Where chunked upload v2 keeps the pieces of one upload: `/remote.php/dav/uploads/<user>/<id>/<name>`. */
    internal fun uploadUrl(uploadId: String, name: String? = null): HttpUrl = account.server.newBuilder().encodedPath("/").apply {
        (account.server.pathSegments.filter { it.isNotEmpty() } + listOf("remote.php", "dav", "uploads", userId, uploadId)).forEach { addPathSegment(it) }
        addPathSegment(name ?: "")
    }.build()

    internal fun execute(req: Request): Response {
        synchronized(this) { requestCount++ }
        return http.newCall(req).execute()
    }

    /** Turns a 207 Multi-Status body into entries relative to the pair root. */
    internal fun parseMultistatus(input: InputStream): List<RemoteEntry> = parseMultistatus(input, filesSegments + rootSegments)

    /** As above, for any collection: paths come back relative to [prefix]. */
    internal fun parseMultistatus(input: InputStream, prefix: List<String>): List<RemoteEntry> {
        val doc = secureDocumentBuilder().parse(input)
        val out = mutableListOf<RemoteEntry>()
        val responses = doc.getElementsByTagNameNS(DAV, "response")
        for (i in 0 until responses.length) {
            val resp = responses.item(i) as Element
            val href = resp.child(DAV, "href")?.textContent?.trim() ?: continue
            val segs = hrefSegments(href)
            if (segs.size < prefix.size || segs.subList(0, prefix.size) != prefix) continue
            val rel = segs.drop(prefix.size).joinToString("/")
            // Use the propstat whose status is 200; missing props come in a 404 propstat.
            val props = resp.children(DAV, "propstat").firstOrNull { ps ->
                ps.child(DAV, "status")?.textContent?.contains(" 200") == true
            }?.child(DAV, "prop") ?: continue
            val isDir = props.child(DAV, "resourcetype")?.child(DAV, "collection") != null
            out += RemoteEntry(
                path = rel,
                isDir = isDir,
                fileId = props.child(OC, "fileid")?.textContent?.trim()?.toLongOrNull() ?: -1,
                etag = props.child(DAV, "getetag")?.textContent?.trim()?.trim('"') ?: "",
                mtime = props.child(DAV, "getlastmodified")?.textContent?.trim()?.let(::parseHttpDate) ?: 0,
                size = (if (isDir) props.child(OC, "size") else props.child(DAV, "getcontentlength"))
                    ?.textContent?.trim()?.toLongOrNull() ?: 0,
            )
        }
        return out
    }

    private fun hrefSegments(href: String): List<String> {
        val url = if (href.startsWith("http://") || href.startsWith("https://")) href.toHttpUrl()
        else account.server.resolve(href) ?: throw DavException(0, "bad href: $href")
        return url.pathSegments.filter { it.isNotEmpty() }
    }

    companion object {
        const val DAV = "DAV:"
        const val OC = "http://owncloud.org/ns"
        internal val XML = "application/xml; charset=utf-8".toMediaType()
        internal const val PROPS_ETAG = """<?xml version="1.0"?><d:propfind xmlns:d="DAV:"><d:prop><d:getetag/></d:prop></d:propfind>"""
        internal const val PROPS_FULL = """<?xml version="1.0"?><d:propfind xmlns:d="DAV:" xmlns:oc="http://owncloud.org/ns"><d:prop><d:getetag/><oc:fileid/><d:getlastmodified/><d:getcontentlength/><d:resourcetype/><oc:size/></d:prop></d:propfind>"""

        fun parseHttpDate(s: String): Long? =
            runCatching { ZonedDateTime.parse(s, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() }.getOrNull()

        // Android's parser rejects these features (ParserConfigurationException), so
        // each is tried and skipped where unsupported. The entity resolver works on
        // both: no server reply can make the parser fetch an external entity.
        private fun secureDocumentBuilder() = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            runCatching { setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true) }
            runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
            isExpandEntityReferences = false
        }.newDocumentBuilder().apply {
            setEntityResolver { _, systemId -> throw org.xml.sax.SAXException("external entity refused: $systemId") }
        }

        private fun escapeXml(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
    }
}

private fun Element.children(ns: String, local: String): List<Element> {
    val out = mutableListOf<Element>()
    val nodes = childNodes
    for (i in 0 until nodes.length) {
        val n = nodes.item(i)
        if (n is Element && n.namespaceURI == ns && n.localName == local) out += n
    }
    return out
}

private fun Element.child(ns: String, local: String): Element? = children(ns, local).firstOrNull()

/**
 * The remote side of one folder pair: a full listing when needed, and the
 * cheap "has anything changed?" path otherwise. Works from the store's
 * [RemoteIndex] (the last complete listing), never from the sync records,
 * which leave out whatever hasn't been synced yet.
 */
class RemoteLister(private val dav: WebDav) {
    /**
     * A complete snapshot of the server side, as cheaply as the last listing allows,
     * saved back to the store as the new index.
     * - No index yet: one full listing.
     * - Root ETag unchanged: nothing changed; the index is the snapshot (one request).
     * - Otherwise: walk down only into folders whose ETag changed, and keep the
     *   index's entries for the folders that didn't.
     * The root ETag is read *before* listing, so a change made during the listing
     * shows up as a changed ETag next time rather than being missed.
     */
    fun snapshot(store: StateStore, parallelism: Int = 4): RemoteSnapshotResult {
        val index = store.remoteIndex()
        val now = dav.etag() ?: throw DavException(404, "the pair root is gone from the server")
        val result = when {
            index == null -> RemoteSnapshotResult(remoteSnapshot(dav.listAll(parallelism)), fullListing = true, rootEtag = now)
            index.rootEtag == now -> RemoteSnapshotResult(remoteSnapshot(index.entries), fullListing = false, rootEtag = now)
            else -> {
                val old = index.entries.associateBy { it.path }
                fun unchanged(d: RemoteEntry) = old[d.path]?.let { it.isDir && it.fileId == d.fileId && it.etag == d.etag } == true
                val listed = dav.walk(parallelism) { !unchanged(it) }
                val listedPaths = listed.map { it.path }.toHashSet()
                val unchangedDirs = listed.filter { it.isDir && unchanged(it) }.map { it.path }.toHashSet()
                // Kept: what the index had below a folder the walk didn't go into. Look up each entry's
                // ancestors (a few per path) rather than testing every unchanged folder (thousands, on a whole server).
                fun underUnchanged(p: RelPath): Boolean = generateSequence(p.parent()) { it.parent() }.any { it in unchangedDirs }
                val kept = index.entries.filter { e -> e.path !in listedPaths && underUnchanged(e.path) }
                RemoteSnapshotResult(remoteSnapshot(listed + kept), fullListing = false, rootEtag = now)
            }
        }
        // Root ETag unchanged: the index already is this listing, so don't write it all again.
        if (index == null || index.rootEtag != now) store.putRemoteIndex(RemoteIndex(now, result.snapshot.byPath.values.toList()))
        return result
    }
}

data class RemoteSnapshotResult(val snapshot: Snapshot<RemoteEntry>, val fullListing: Boolean, val rootEtag: String)
