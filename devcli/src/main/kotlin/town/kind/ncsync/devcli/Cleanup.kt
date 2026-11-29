package town.kind.ncsync.devcli

import okhttp3.Credentials
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import town.kind.ncsync.engine.Account
import town.kind.ncsync.engine.DavException
import town.kind.ncsync.engine.ServerInfo
import town.kind.ncsync.engine.WebDav
import org.w3c.dom.Element
import java.io.IOException
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.system.exitProcess

/**
 * Removes the test folders the write and sync tests left behind: every
 * `<remote>/write-test/run-*` and `<remote>/sync-test/run-*` folder goes to the
 * trash bin, then every trash item from those prefixes is deleted for good.
 * Nothing outside those prefixes is touched. Asks first.
 *
 * [appPassword] is needed because the engine keeps its auth header internal;
 * it is used only to build the Basic auth header for the calls made here.
 */
internal fun cleanup(http: OkHttpClient, account: Account, info: ServerInfo, remote: String, appPassword: String) {
    val auth = Credentials.basic(account.loginName, appPassword, Charsets.UTF_8)
    val top = WebDav(http, account, info.userId, remote)
    val base = remote.trim('/').let { if (it.isEmpty()) "" else "$it/" }
    val prefixes = listOf("${base}write-test/run-", "${base}sync-test/run-")
    fun fromTheTests(original: String) = prefixes.any { original.trimStart('/').startsWith(it) }

    // The run folders on the server. A missing parent folder means none.
    val folders = listOf("write-test", "sync-test").flatMap { parent ->
        try {
            top.list(parent).filter { it.isDir && it.path.substringAfterLast('/').startsWith("run-") }.map { it.path }
        } catch (e: DavException) {
            if (e.status == 404) emptyList() else throw e
        }
    }
    val trash = trashBin(http, account, auth, info.userId).filter { fromTheTests(it.original) }

    if (folders.isEmpty() && trash.isEmpty()) {
        println("Nothing to clean up under ${base}write-test/ or ${base}sync-test/.")
        return
    }
    println("Run folders to move to the trash bin (${folders.size}):")
    folders.forEach { println("  /$base$it") }
    println("Trash items to delete for good now (${trash.size}):")
    trash.forEach { println("  ${it.original}") }

    val console = System.console() ?: run {
        System.err.println("no terminal to ask in; run cleanup from a terminal")
        exitProcess(2)
    }
    val answer = console.readLine("Delete these ${folders.size} folders and permanently delete the trash items from them? Type yes: ")
    if (answer != "yes") {
        println("Not deleted.")
        return
    }

    var folderFailed = 0
    for (f in folders) {
        val failure = call(http, Request.Builder().url(top.url(f)).header("Authorization", auth).delete().build())
        if (failure == null) println("  MOVED TO TRASH  /$base$f") else { folderFailed++; println("  FAIL  DELETE /$base$f: $failure") }
    }

    // The folders just moved to the trash are in the bin now, so list it again.
    val purge = trashBin(http, account, auth, info.userId).filter { fromTheTests(it.original) }
    var purgeFailed = 0
    for (item in purge) {
        val url = account.server.resolve(item.href)
        val failure = if (url == null) "bad href: ${item.href}"
        else call(http, Request.Builder().url(url).header("Authorization", auth).delete().build())
        if (failure == null) println("  DELETED FOR GOOD  ${item.original}") else { purgeFailed++; println("  FAIL  purge ${item.original}: $failure") }
    }

    println("Done: ${folders.size - folderFailed} of ${folders.size} folders moved to the trash, " +
        "${purge.size - purgeFailed} of ${purge.size} trash items deleted for good, ${folderFailed + purgeFailed} failed.")
    if (folderFailed + purgeFailed > 0) exitProcess(1)
}

private class TrashItem(val href: String, val original: String)

/** Every top-level item in the user's trash bin, with its href and original location. */
private fun trashBin(http: OkHttpClient, account: Account, auth: String, userId: String): List<TrashItem> {
    val url = account.server.newBuilder().encodedPath("/").apply {
        (account.server.pathSegments.filter { it.isNotEmpty() } + listOf("remote.php", "dav", "trashbin", userId, "trash", "")).forEach { addPathSegment(it) }
    }.build()
    val body = """<?xml version="1.0"?><d:propfind xmlns:d="DAV:" xmlns:nc="http://nextcloud.org/ns"><d:prop><nc:trashbin-original-location/></d:prop></d:propfind>"""
    val req = Request.Builder().url(url).header("Authorization", auth).header("Depth", "1")
        .method("PROPFIND", body.toRequestBody("application/xml; charset=utf-8".toMediaType())).build()
    http.newCall(req).execute().use { r ->
        if (r.code == 404) return emptyList()
        if (r.code != 207) throw DavException(r.code, "PROPFIND trash bin: HTTP ${r.code}")
        val doc = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
        }.newDocumentBuilder().parse(r.body!!.byteStream())
        val responses = doc.getElementsByTagNameNS("DAV:", "response")
        val out = mutableListOf<TrashItem>()
        for (i in 0 until responses.length) {
            val resp = responses.item(i) as Element
            val href = resp.getElementsByTagNameNS("DAV:", "href").item(0)?.textContent?.trim() ?: continue
            // The bin's own entry has no original location, so it is skipped here.
            val original = resp.getElementsByTagNameNS("http://nextcloud.org/ns", "trashbin-original-location")
                .item(0)?.textContent?.trim() ?: continue
            out += TrashItem(href, original)
        }
        return out
    }
}

/** Sends [req]; null on HTTP 2xx, otherwise a short reason. */
private fun call(http: OkHttpClient, req: Request): String? = try {
    http.newCall(req).execute().use { r -> if (r.isSuccessful) null else "HTTP ${r.code}" }
} catch (e: IOException) {
    e.message ?: "no response"
}
