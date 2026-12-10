package town.kind.ncsync.engine

import okhttp3.Headers
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.BufferedSink
import okio.source
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

/** The server's side of a file after a transfer. [fileId] is -1 if the server didn't say. */
/** [sha256]: of the bytes written, for a download up to [Hashes.MAX_BYTES]; else null. */
/** [resumedAt]: for a download that ended early and was resumed in the same call, how many bytes had come. */
data class TransferResult(val etag: String, val fileId: Long, val size: Long, val sha256: String? = null, val resumedAt: Long? = null)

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
 * - New files under [bulkFileMax] bytes can go many to a request through the
 *   bulk endpoint ([bulkUpload], from [ServerProbe]); see [uploadNew].
 */
class Transfers(
    private val dav: WebDav,
    private val chunkingV2: Boolean,
    private val chunkSize: Long = 10L * 1024 * 1024,
    private val chunkedFrom: Long = chunkSize,
    /** Off only in tests: without it a chunked upload can overwrite a newer server copy. */
    private val checkDestinationFirst: Boolean = true,
    private val bulkUpload: Boolean = false,
    private val bulkFileMax: Long = 1L * 1024 * 1024,
    private val bulkBatchFiles: Int = 100,
    private val bulkBatchBytes: Long = 10L * 1024 * 1024,
) {
    // ---- downloads ----

    /**
     * Downloads [rel] into [target]. [expectedEtag] is the ETag the plan saw;
     * it lets an interrupted download resume. The target's mtime is set from
     * the server's `Last-Modified`.
     */
    fun download(rel: RelPath, target: File, expectedEtag: String?): TransferResult =
        try { downloadResuming(rel, target, expectedEtag) }
        catch (e: RangeNotSatisfiable) {
            // Bug (a): the part was already as long as the file, or longer. It can't be resumed, so start over,
            // once. A fresh download sends no Range, so this can't happen twice.
            partFile(target).delete(); etagFile(partFile(target)).delete()
            downloadResuming(rel, target, null)
        }

    /**
     * Finding (d): during busy syncs the server cut off large downloads mid-stream, and they were
     * resumed only on the next run. So a download that ends early resumes once, right away, from the
     * part and with the ETag its bytes came from (`If-Range` keeps them one version). If that ends
     * early too, it fails, and the part is left for the next run.
     */
    private fun downloadResuming(rel: RelPath, target: File, expectedEtag: String?): TransferResult =
        try { downloadOnce(rel, target, expectedEtag) }
        catch (e: EndedEarly) {
            val part = partFile(target)
            val partEtag = etagFile(part).takeIf { it.exists() }?.readText() ?: throw e
            val cutAt = part.length()
            downloadOnce(rel, target, partEtag).copy(resumedAt = cutAt)
        }

    /** HTTP 416 on a resume: the part reaches past what the server has. */
    private class RangeNotSatisfiable(rel: RelPath) : DavException(416, "GET /$rel: HTTP 416 on resume")

    /** The body ended before all of the file came; what did come is in the part file. */
    private class EndedEarly(message: String) : DavException(0, message)

    /** OkHttp's words when the connection closes before the body is all there. */
    private fun java.io.IOException.endedEarly() =
        this is java.io.EOFException || (this is java.net.ProtocolException && message?.contains("unexpected end of stream") == true)

    private fun downloadOnce(rel: RelPath, target: File, expectedEtag: String?): TransferResult {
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
                416 -> if (resumeFrom > 0) throw RangeNotSatisfiable(rel) else throw httpError(r, "GET /$rel")
                else -> throw httpError(r, "GET /$rel")
            }
            val etag = etagOf(r) ?: throw DavException(r.code, "GET /$rel: no ETag in the response")
            target.parentFile?.mkdirs()
            if (!append) { part.delete() }
            partEtag.writeText(etag)
            try { FileOutputStream(part, append).use { out -> r.body!!.byteStream().copyTo(out) } }
            catch (e: java.io.IOException) {
                if (!e.endedEarly()) throw e
                throw EndedEarly("GET /$rel: the server's reply ended early at ${part.length()} bytes (${e.message}); will resume")
            }
            val expectedSize = if (append) r.header("Content-Range")?.substringAfterLast('/')?.toLongOrNull()
            else r.body!!.contentLength().takeIf { it >= 0 }
            if (expectedSize != null && part.length() != expectedSize)
                throw EndedEarly("GET /$rel: got ${part.length()} of $expectedSize bytes; will resume")
            r.header("Last-Modified")?.let(WebDav::parseHttpDate)?.let { part.setLastModified(it) }
            // Hashed from our own part file, before it takes the name. See [FileRecord.hash] for why.
            val sha = if (part.length() <= Hashes.MAX_BYTES) Hashes.sha256(part) else null
            replaceKeepingDate(part, target)
            partEtag.delete()
            return TransferResult(etag, fileIdOf(r), target.length(), sha)
        }
    }

    /** The file [rel] in memory, with its ETag and file ID. */
    class Bytes(val bytes: ByteArray, val etag: String, val fileId: Long)

    /**
     * Reads the file [rel] into memory, for a merge. Null if it is longer than
     * [maxBytes] (nothing more is read once that's clear). A missing file is a
     * [DavException] 404.
     */
    fun getBytes(rel: RelPath, maxBytes: Int): Bytes? {
        dav.execute(request(dav.url(rel)).get().build()).use { r ->
            when {
                r.code == 404 -> throw DavException(404, "$rel is gone from the server")
                r.code !in 200..299 -> throw httpError(r, "GET /$rel")
            }
            val etag = etagOf(r) ?: throw DavException(r.code, "GET /$rel: no ETag in the response")
            if (r.body!!.contentLength() > maxBytes) return null
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(16 * 1024)
            val s = r.body!!.byteStream()
            while (true) {
                val n = s.read(buf); if (n < 0) break
                out.write(buf, 0, n)
                if (out.size() > maxBytes) return null
            }
            return Bytes(out.toByteArray(), etag, fileIdOf(r))
        }
    }

    /** Whether anything (file or folder) is at [rel] on the server. */
    fun existsRemote(rel: RelPath): Boolean = dav.stat(rel) != null

    // ---- uploads ----

    /**
     * Uploads [source] to [rel]. [ifMatch] is the server ETag the plan saw;
     * null means the path must not exist on the server yet. [knownFileId], if
     * not -1, is the file ID it must still have (checked for chunked uploads,
     * whose final MOVE can't carry `If-Match`). The parent folder must already
     * exist (see [mkdir]).
     */
    fun upload(rel: RelPath, source: File, ifMatch: String?, knownFileId: Long = -1): TransferResult =
        if (chunkingV2 && source.length() >= chunkedFrom) uploadChunked(rel, source, ifMatch, knownFileId)
        else uploadPut(rel, source, ifMatch)

    /**
     * Uploads files that must not exist on the server yet, as [upload] with
     * `ifMatch = null` would, but small ones go many to a request through the
     * bulk endpoint when the server has it. Returns one result per path:
     * a [TransferResult], or the exception ([PreconditionFailed] if something is
     * there now).
     *
     * The bulk endpoint takes no `If-None-Match` and overwrites what's there, so
     * each batch first lists the folders it writes into and sends only paths that
     * are still free. That leaves a short race window, as with the chunked `MOVE`.
     * Anything the bulk reply doesn't confirm is sent again by plain `PUT`, whose
     * own precondition and status codes then decide.
     */
    fun uploadNew(files: List<Pair<RelPath, File>>): Map<RelPath, Result<TransferResult>> {
        val out = linkedMapOf<RelPath, Result<TransferResult>>()
        val (small, rest) = files.partition { (_, f) -> goesInBulk(f) }
        for (batch in bulkBatches(small)) {
            val o = sendBatch(batch)
            out.putAll(o.results)
            for ((rel, f) in o.sendAgain) out[rel] = runCatching { sendAgain(rel, f) }
                .onFailure { if (it is DavException && it.status == 401) throw it }
        }
        for ((rel, f) in rest) out[rel] = runCatching { upload(rel, f, null) }
            .onFailure { if (it is DavException && it.status == 401) throw it }
        return files.associate { it.first to out.getValue(it.first) }
    }

    /*
     * The parts of [uploadNew], for a caller that runs them in parallel (the
     * executor): files that don't [goesInBulk] go up one by one with [upload]
     * and `ifMatch = null`; the rest in [bulkBatches], each sent by [sendBatch],
     * whose leftovers go by [sendAgain]. A 401 is thrown, not returned.
     */

    /** Would [f], as a new file, go up through the bulk endpoint? */
    fun goesInBulk(f: File): Boolean = bulkUpload && f.length() < bulkFileMax

    /** What one bulk batch settled, and the paths still to send by plain `PUT`. */
    class BatchOutcome(val results: Map<RelPath, Result<TransferResult>>, val sendAgain: List<Pair<RelPath, File>>)

    /** Lists the batch's folders, then sends the paths still free in one bulk request. */
    fun sendBatch(batch: List<Pair<RelPath, File>>): BatchOutcome {
        val free = try { stillFree(batch) } catch (e: DavException) {
            if (e.status == 401) throw e
            return BatchOutcome(batch.associate { it.first to Result.failure(e) }, emptyList())
        }
        val results = linkedMapOf<RelPath, Result<TransferResult>>()
        batch.filter { it.first !in free }.forEach { results[it.first] = Result.failure(PreconditionFailed(it.first)) }
        val sent = batch.filter { it.first in free }
        val written = if (sent.isEmpty()) emptyMap() else runCatching { postBulk(sent) }.getOrElse { e ->
            if (e is DavException && e.status == 401) throw e
            emptyMap()
        }
        sent.forEach { (rel, _) -> written[rel]?.let { results[rel] = Result.success(it) } }
        return BatchOutcome(results, sent.filter { it.first !in written })
    }

    /** A file the bulk reply didn't confirm: plain `PUT` with `If-None-Match: *`. */
    fun sendAgain(rel: RelPath, source: File): TransferResult = uploadPut(rel, source, null)

    fun bulkBatches(files: List<Pair<RelPath, File>>) = batches(files)

    private fun batches(files: List<Pair<RelPath, File>>): List<List<Pair<RelPath, File>>> {
        val out = mutableListOf<MutableList<Pair<RelPath, File>>>()
        var bytes = 0L
        for (item in files) {
            val len = item.second.length()
            if (out.isEmpty() || out.last().size >= bulkBatchFiles || bytes + len > bulkBatchBytes) { out += mutableListOf<Pair<RelPath, File>>(); bytes = 0 }
            out.last() += item; bytes += len
        }
        return out
    }

    /** The paths in [batch] that nothing on the server holds yet: one `Depth: 1` listing per folder. */
    private fun stillFree(batch: List<Pair<RelPath, File>>): Set<RelPath> {
        val taken = batch.map { it.first.parent() ?: "" }.distinct()
            .flatMap { dir -> dav.list(dir).map { it.path } }.toHashSet()
        return batch.map { it.first }.filter { it !in taken }.toSet()
    }

    /**
     * One `POST /remote.php/dav/bulk`: a `multipart/related` body, one part per
     * file with `X-File-Path` (in the user's files), `X-File-MD5` (the server
     * checks it), `X-OC-Mtime` and `Content-Length`. The reply is JSON keyed by
     * `X-File-Path`. Returns the files the server says it wrote.
     */
    internal fun postBulk(files: List<Pair<RelPath, File>>): Map<RelPath, TransferResult> {
        val byUserPath = files.associate { dav.userPath(it.first) to it.first }
        val body = MultipartBody.Builder().setType("multipart/related".toMediaType()).apply {
            for ((rel, f) in files) {
                val h = Headers.Builder()
                    .addUnsafeNonAscii("X-File-Path", dav.userPath(rel))
                    .add("X-File-MD5", md5(f))
                    .add("X-OC-Mtime", (f.lastModified() / 1000).toString())
                    .build()
                addPart(h, f.asRequestBody(OCTET))
            }
        }.build()
        val req = request(dav.bulkUrl()).post(body).build()
        dav.execute(req).use { r ->
            if (r.code == 401) throw httpError(r, "POST bulk")
            val text = r.body?.string().orEmpty()
            val json = runCatching { JSONObject(text) }.getOrNull() ?: return emptyMap()
            val out = mutableMapOf<RelPath, TransferResult>()
            for (key in json.keys()) {
                val rel = byUserPath[key] ?: continue
                val o = json.optJSONObject(key) ?: continue
                if (o.optBoolean("error", true)) continue
                val etag = o.optString("etag").trim().removePrefix("W/").trim('"')
                if (etag.isEmpty()) continue
                val id = o.optString("fileid").takeWhile { it.isDigit() }.toLongOrNull() ?: -1L
                out[rel] = TransferResult(etag, id, files.first { it.first == rel }.second.length())
            }
            return out
        }
    }

    /**
     * Makes folder [rel] on the server. An existing folder is fine. Returns the
     * folder's file ID if the server said (`OC-FileId`), else -1.
     */
    fun mkdir(rel: RelPath): Long {
        val req = request(dav.url(rel, dir = true)).method("MKCOL", null).build()
        dav.execute(req).use { r ->
            if (r.code != 201 && r.code != 405) throw httpError(r, "MKCOL /$rel")
            return fileIdOf(r)
        }
    }

    /**
     * Deletes the file [rel] on the server, which puts it in Nextcloud's trash.
     * [ifMatch]: the ETag it must still have. 412 is [PreconditionFailed];
     * already gone is fine. Folders go through [deleteRemoteFolder].
     */
    fun deleteRemote(rel: RelPath, ifMatch: String?) {
        val req = request(dav.url(rel)).delete().apply { if (ifMatch != null) header("If-Match", quote(ifMatch)) }.build()
        dav.execute(req).use { r ->
            if (r.code == 412) throw PreconditionFailed(rel)
            if (r.code !in 200..299 && r.code != 404) throw httpError(r, "DELETE /$rel")
        }
    }

    /**
     * Deletes the folder [rel] on the server (into the trash), but only if
     * everything in it is still what [expected] says: the sync records at and
     * under [rel], from the last sync. Nextcloud answers 412 to a folder
     * `DELETE` with `If-Match`, even with the folder's fresh ETag (seen on
     * May First, 2026-11-28), so the folder is listed again just before, and
     * the `DELETE` carries no precondition. That leaves a short race window,
     * as with the chunked upload's `MOVE`. Anything new, missing or changed is
     * [PreconditionFailed]; a folder already gone is fine.
     */
    fun deleteRemoteFolder(rel: RelPath, expected: Collection<FileRecord>) {
        val now = dav.listTree(rel) ?: return
        if (!sameTree(now, expected)) throw PreconditionFailed(rel)
        dav.execute(request(dav.url(rel, dir = true)).delete().build()).use { r ->
            if (r.code !in 200..299 && r.code != 404) throw httpError(r, "DELETE /$rel/")
        }
    }

    /**
     * Moves [from] to [to] on the server, never over something already there (412 is [PreconditionFailed]).
     * [ifMatch]: the ETag the file at [from] must still have.
     */
    fun moveRemote(from: RelPath, to: RelPath, isDir: Boolean, ifMatch: String? = null) {
        val req = request(dav.url(from, dir = isDir)).method("MOVE", null)
            .header("Destination", dav.url(to, dir = isDir).toString()).header("Overwrite", "F")
            .apply { if (ifMatch != null) header("If-Match", quote(ifMatch)) }.build()
        dav.execute(req).use { r ->
            if (r.code == 412) throw PreconditionFailed(to)
            if (r.code == 404) throw DavException(404, "/$from is gone from the server")
            if (r.code !in 200..299) throw httpError(r, "MOVE /$from")
        }
    }

    internal fun uploadPut(rel: RelPath, source: File, ifMatch: String?): TransferResult {
        val req = request(dav.url(rel)).put(source.asRequestBody(OCTET))
            .precondition(ifMatch).mtime(source).build()
        dav.execute(req).use { r -> return finished(r, rel, source.length(), "PUT") }
    }

    internal fun uploadChunked(rel: RelPath, source: File, ifMatch: String?, knownFileId: Long = -1): TransferResult {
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
        // destination is checked just before it: the ETag the plan saw and, when we
        // know it, the file ID. The ETag alone should catch any change; the ID comes
        // from the same PROPFIND, so checking it costs nothing. That leaves a short
        // race window.
        val now = if (checkDestinationFirst) dav.stat(rel) else null
        if (checkDestinationFirst && if (ifMatch == null) now != null else (now?.etag != ifMatch || (knownFileId >= 0 && now.fileId != knownFileId)))
            throw PreconditionFailed(rel)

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

        private fun md5(f: File): String {
            val md = MessageDigest.getInstance("MD5")
            f.inputStream().use { input ->
                val buf = ByteArray(64 * 1024)
                while (true) { val n = input.read(buf); if (n < 0) break; md.update(buf, 0, n) }
            }
            return md.digest().joinToString("") { "%02x".format(it) }
        }

        /**
         * True if the server tree [now] (a folder and everything under it) holds
         * exactly the [expected] records: the same paths and kinds, and the same
         * file IDs where the record knows one. Files must also have the recorded
         * ETag. Folder ETags aren't compared: they change whenever anything
         * inside does, and the files inside are compared themselves.
         */
        internal fun sameTree(now: List<RemoteEntry>, expected: Collection<FileRecord>): Boolean {
            val want = expected.associateBy { it.path }
            if (now.size != want.size) return false
            return now.all { e ->
                val rec = want[e.path] ?: return@all false
                rec.isDir == e.isDir && (rec.fileId < 0 || rec.fileId == e.fileId) && (e.isDir || rec.etag == e.etag)
            }
        }

        private fun quote(etag: String) = "\"$etag\""
        private fun etagOf(r: Response) = (r.header("OC-ETag") ?: r.header("ETag"))?.trim()?.removePrefix("W/")?.trim('"')

        /** `OC-FileId` looks like `00049458418ocb96bjbbs5t`: the number, then the instance ID. */
        internal fun fileIdOf(r: Response) = r.header("OC-FileId")?.takeWhile { it.isDigit() }?.toLongOrNull() ?: -1L
    }
}

/**
 * Renames [from] over [to], atomically, and gives [to] [from]'s date again afterwards.
 *
 * Finding (f): on Android's shared storage, a file renamed over an existing one takes back the replaced file's
 * date within a few seconds, though the new content stays. Seen with `mv` and `stat` on the phone; setting the
 * date again after the rename held (checked for 28 s), and so did deleting the old file first. Deleting first
 * would leave a moment with no file at all: if the app died then, the next scan would see the file deleted on
 * the phone and delete it on the server too. Setting the date again keeps the rename atomic: the file always
 * holds either the old content or the new.
 *
 * The caller records [to]'s date after this returns. The "date fixed by hash" repair in [SyncEngine] stays as
 * the fallback, should the date still come undone.
 */
internal fun replaceKeepingDate(from: File, to: File) {
    val date = from.lastModified()
    Files.move(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    if (date > 0) to.setLastModified(date)
}
