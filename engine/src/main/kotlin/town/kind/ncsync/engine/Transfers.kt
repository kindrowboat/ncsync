package town.kind.ncsync.engine

import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.BufferedSink
import okio.source
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

/** The server's side of a file after a transfer. [fileId] is -1 if the server didn't say. */
data class TransferResult(val etag: String, val fileId: Long, val size: Long)

/**
 * The server copy is not the version the plan was made from (HTTP 412 on
 * `If-Match` / `If-None-Match`). The caller treats this path as a conflict.
 */
class PreconditionFailed(val path: RelPath) : DavException(412, "$path changed on the server since the plan was made")

/**
 * Moves file contents between the phone and the server for one folder pair.
 * Everything is streamed; no file is held in memory.
 *
 * - Downloads go to a part file next to the target, then an atomic rename.
 *   An interrupted download resumes with `Range`, but only if the server copy
 *   still has the ETag the part file was started from.
 * - Uploads replace only the version the plan saw (`If-Match`), or create
 *   only when nothing is there (`If-None-Match: *`). A 412 is a conflict.
 * - Files of [chunkedFrom] bytes or more use chunked upload v2 when the server
 *   offers it ([chunkingV2], from [ServerProbe]), and resume after interruption.
 */
class Transfers(
    private val dav: WebDav,
    private val chunkingV2: Boolean,
    private val chunkSize: Long = 10L * 1024 * 1024,
    private val chunkedFrom: Long = chunkSize,
    /** Off only in tests: without it a chunked upload can overwrite a newer server copy. */
    private val checkDestinationFirst: Boolean = true,
) {
    // ---- downloads ----

    /**
     * Downloads [rel] into [target]. [expectedEtag] is the ETag the plan saw;
     * it lets an interrupted download resume. The target's mtime is set from
     * the server's `Last-Modified`.
     */
    fun download(rel: RelPath, target: File, expectedEtag: String?): TransferResult {
        val part = partFile(target)
        val partEtag = etagFile(part)
        val resumeFrom = if (expectedEtag != null && part.exists() && partEtag.exists() &&
            partEtag.readText() == expectedEtag) part.length() else 0L
        if (resumeFrom == 0L) { part.delete(); partEtag.delete() }

        val req = request(dav.url(rel)).get().apply {
            if (resumeFrom > 0) header("Range", "bytes=$resumeFrom-").header("If-Range", quote(expectedEtag!!))
        }.build()
        dav.execute(req).use { r ->
            val append = when (r.code) {
                206 -> true
                200 -> false
                404 -> throw DavException(404, "$rel is gone from the server")
                else -> throw httpError(r, "GET /$rel")
            }
            val etag = etagOf(r) ?: throw DavException(r.code, "GET /$rel: no ETag in the response")
            target.parentFile?.mkdirs()
            if (!append) { part.delete() }
            partEtag.writeText(etag)
            FileOutputStream(part, append).use { out -> r.body!!.byteStream().copyTo(out) }
            val expectedSize = if (append) r.header("Content-Range")?.substringAfterLast('/')?.toLongOrNull()
            else r.body!!.contentLength().takeIf { it >= 0 }
            if (expectedSize != null && part.length() != expectedSize)
                throw DavException(0, "GET /$rel: got ${part.length()} of $expectedSize bytes; will resume")
            r.header("Last-Modified")?.let(WebDav::parseHttpDate)?.let { part.setLastModified(it) }
            Files.move(part.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            partEtag.delete()
            return TransferResult(etag, fileIdOf(r), target.length())
        }
    }

    // ---- uploads ----

    /**
     * Uploads [source] to [rel]. [ifMatch] is the server ETag the plan saw;
     * null means the path must not exist on the server yet. The parent folder
     * must already exist (see [mkdir]).
     */
    fun upload(rel: RelPath, source: File, ifMatch: String?): TransferResult =
        if (chunkingV2 && source.length() >= chunkedFrom) uploadChunked(rel, source, ifMatch)
        else uploadPut(rel, source, ifMatch)

    /** Makes folder [rel] on the server. An existing folder is fine. */
    fun mkdir(rel: RelPath) {
        val req = request(dav.url(rel, dir = true)).method("MKCOL", null).build()
        dav.execute(req).use { r ->
            if (r.code != 201 && r.code != 405) throw httpError(r, "MKCOL /$rel")
        }
    }

    internal fun uploadPut(rel: RelPath, source: File, ifMatch: String?): TransferResult {
        val req = request(dav.url(rel)).put(source.asRequestBody(OCTET))
            .precondition(ifMatch).mtime(source).build()
        dav.execute(req).use { r -> return finished(r, rel, source.length(), "PUT") }
    }

    internal fun uploadChunked(rel: RelPath, source: File, ifMatch: String?): TransferResult {
        val total = source.length()
        val id = uploadId(rel, source)
        val destination = dav.url(rel).toString()
        val chunks = ((total + chunkSize - 1) / chunkSize).toInt()

        // Make the upload folder, or find what an earlier attempt already sent.
        val have: Map<String, Long> = dav.execute(request(dav.uploadUrl(id)).method("MKCOL", null)
            .header("Destination", destination).build()).use { r ->
            when (r.code) {
                201 -> emptyMap()
                405 -> uploadedChunks(id)
                else -> throw httpError(r, "MKCOL upload $id")
            }
        }

        for (i in 1..chunks) {
            val name = "%05d".format(i)
            val offset = (i - 1) * chunkSize
            val length = minOf(chunkSize, total - offset)
            if (have[name] == length) continue
            val req = request(dav.uploadUrl(id, name)).put(FileSlice(source, offset, length))
                .header("Destination", destination).header("OC-Total-Length", total.toString()).build()
            dav.execute(req).use { r -> if (r.code !in 200..299) throw httpError(r, "PUT chunk $name of /$rel") }
        }

        // Nextcloud tests If-Match and If-None-Match on this MOVE against the source
        // (the assembled .file), not the destination: with either header it answers 412
        // (seen on May First, 2026-11-28). So the MOVE carries no precondition, and the
        // destination is checked just before it. That leaves a short race window.
        val now = if (checkDestinationFirst) dav.stat(rel) else null
        if (checkDestinationFirst && if (ifMatch == null) now != null else now?.etag != ifMatch) throw PreconditionFailed(rel)

        val req = request(dav.uploadUrl(id, ".file")).method("MOVE", null)
            .header("Destination", destination).header("OC-Total-Length", total.toString())
            .mtime(source).build()
        dav.execute(req).use { r -> return finished(r, rel, total, "MOVE") }
    }

    /** Chunk name -> size, for the chunks already on the server. */
    private fun uploadedChunks(id: String): Map<String, Long> {
        val req = request(dav.uploadUrl(id)).header("Depth", "1")
            .method("PROPFIND", WebDav.PROPS_FULL.toRequestBody(WebDav.XML)).build()
        dav.execute(req).use { r ->
            if (r.code != 207) throw httpError(r, "PROPFIND upload $id")
            val prefix = dav.uploadUrl(id).pathSegments.filter { it.isNotEmpty() }
            return dav.parseMultistatus(r.body!!.byteStream(), prefix)
                .filter { !it.isDir && it.path.isNotEmpty() }.associate { it.path to it.size }
        }
    }

    private fun finished(r: Response, rel: RelPath, size: Long, what: String): TransferResult {
        if (r.code == 412) throw PreconditionFailed(rel)
        if (r.code !in 200..299) throw httpError(r, "$what /$rel")
        // Without an ETag header the caller can't record the new version; ask the server.
        val etag = etagOf(r) ?: dav.stat(rel)?.etag ?: throw DavException(r.code, "$what /$rel: no ETag after upload")
        return TransferResult(etag, fileIdOf(r), size)
    }

    // ---- helpers ----

    private fun request(url: okhttp3.HttpUrl) = Request.Builder().url(url).header("Authorization", dav.account.authHeader)

    private fun Request.Builder.precondition(ifMatch: String?) =
        if (ifMatch == null) header("If-None-Match", "*") else header("If-Match", quote(ifMatch))

    private fun Request.Builder.mtime(source: File) = header("X-OC-Mtime", (source.lastModified() / 1000).toString())

    private fun httpError(r: Response, what: String) = when (r.code) {
        401 -> DavException(401, "not signed in: check the login name and app password")
        507 -> DavException(507, "$what: the server is out of space (quota)")
        else -> DavException(r.code, "$what: HTTP ${r.code}")
    }

    /** A 1 GiB (or any) slice of a file, streamed. */
    private class FileSlice(val file: File, val offset: Long, val length: Long) : RequestBody() {
        override fun contentType(): MediaType = OCTET
        override fun contentLength() = length
        override fun writeTo(sink: BufferedSink) {
            RandomAccessFile(file, "r").use { raf ->
                raf.seek(offset)
                java.nio.channels.Channels.newInputStream(raf.channel).source().use { src ->
                    var left = length
                    val buf = okio.Buffer()
                    while (left > 0) {
                        val n = src.read(buf, minOf(left, 64L * 1024))
                        if (n < 0) throw java.io.EOFException("${file.name} got shorter during upload")
                        sink.write(buf, n); left -= n
                    }
                }
            }
        }
    }

    companion object {
        private val OCTET = "application/octet-stream".toMediaType()

        fun partFile(target: File) = File(target.parentFile, ".${target.name}.ncsync-part")
        private fun etagFile(part: File) = File(part.parentFile, part.name + "-etag")

        /** True for the files [download] leaves behind while it works; the local scan skips them. */
        fun isPartFile(name: String) = name.endsWith(".ncsync-part") || name.endsWith(".ncsync-part-etag")

        /**
         * The same file at the same path and version gets the same upload ID,
         * so a retry finds the chunks an earlier attempt sent.
         */
        internal fun uploadId(rel: RelPath, source: File): String {
            val md = MessageDigest.getInstance("SHA-256")
            md.update("$rel\n${source.length()}\n${source.lastModified()}".toByteArray())
            return "ncsync-" + md.digest().take(12).joinToString("") { "%02x".format(it) }
        }

        private fun quote(etag: String) = "\"$etag\""
        private fun etagOf(r: Response) = (r.header("OC-ETag") ?: r.header("ETag"))?.trim()?.removePrefix("W/")?.trim('"')

        /** `OC-FileId` looks like `00049458418ocb96bjbbs5t`: the number, then the instance ID. */
        internal fun fileIdOf(r: Response) = r.header("OC-FileId")?.takeWhile { it.isDigit() }?.toLongOrNull() ?: -1L
    }
}
