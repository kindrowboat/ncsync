package town.kind.ncsync.devcli

import okhttp3.OkHttpClient
import town.kind.ncsync.engine.Account
import town.kind.ncsync.engine.PreconditionFailed
import town.kind.ncsync.engine.ServerInfo
import town.kind.ncsync.engine.Transfers
import town.kind.ncsync.engine.WebDav
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import kotlin.random.Random

/**
 * The hand-run write test. Everything happens in a new folder,
 * `<remote>/write-test/run-<time>/`, and nothing is deleted on the server.
 * Local files live in a temporary folder that is removed at the end.
 */
internal fun writeTest(http: OkHttpClient, account: Account, info: ServerInfo, remote: String) {
    val run = "run-" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))
    val top = WebDav(http, account, info.userId, remote)
    Transfers(top, false).run { mkdir("write-test"); mkdir("write-test/$run") }
    val dav = WebDav(http, account, info.userId, "$remote/write-test/$run")
    val chunk = 5L * 1024 * 1024   // Nextcloud wants chunks of at least 5 MiB, except the last
    val t = Transfers(dav, info.chunkingV2, chunkSize = chunk)
    val tmp = Files.createTempDirectory("ncsync-write-test").toFile()
    var bad = 0
    fun pass(s: String) = println("  PASS  $s")
    fun failed(s: String) { bad++; println("  FAIL  $s") }
    fun note(s: String) = println("  INFO  $s")
    fun expect412(what: String, block: () -> Unit) =
        try { block(); failed("$what: the server accepted it") } catch (e: PreconditionFailed) { pass("$what: 412, so a conflict") }

    println("Writing to /$remote/write-test/$run/ (chunking v2: ${if (info.chunkingV2) "yes" else "no"})")
    try {
        val small = File(tmp, "small.txt").apply { writeText("first version\n"); setLastModified(1_700_000_000_000) }
        println("\nPlain PUT")
        val v1 = t.upload("small.txt", small, ifMatch = null)
        pass("new file with If-None-Match: * -> ETag ${v1.etag}, file ID ${v1.fileId}")
        expect412("same path again as new") { t.upload("small.txt", small, ifMatch = null) }
        small.writeText("second version\n"); small.setLastModified(1_700_000_100_000)
        val v2 = t.upload("small.txt", small, ifMatch = v1.etag)
        if (v2.etag != v1.etag) pass("replace with If-Match -> new ETag ${v2.etag}") else failed("replace: ETag didn't change")
        expect412("replace with the old ETag") { t.upload("small.txt", small, ifMatch = v1.etag) }
        dav.stat("small.txt")?.let {
            if (it.mtime == 1_700_000_100_000) pass("X-OC-Mtime kept the phone's mtime")
            else failed("mtime on the server is ${it.mtime}, sent 1700000100000")
            if (it.fileId == v1.fileId) pass("file ID unchanged by the replace") else note("file ID after replace: ${it.fileId} (PUT said ${v1.fileId})")
        }

        val big = File(tmp, "big.bin").apply { writeBytes(Random(7).nextBytes((2 * chunk + 1024 * 1024).toInt())) }
        println("\nChunked upload (${big.length() / 1024 / 1024} MiB in ${chunk / 1024 / 1024} MiB chunks)")
        val t0 = System.nanoTime()
        val b1 = t.upload("big.bin", big, ifMatch = null)
        pass("chunked upload -> ETag ${b1.etag}, file ID ${b1.fileId}, %.1f s".format((System.nanoTime() - t0) / 1e9))
        dav.stat("big.bin")?.let { if (it.size == big.length()) pass("server size matches") else failed("server size ${it.size}") }

        val listed = dav.stat("big.bin")!!.etag
        if (listed == b1.etag) pass("MOVE's ETag matches the listing") else note("MOVE answered ETag ${b1.etag}, the listing says $listed")
        big.appendBytes(ByteArray(5)); big.setLastModified(1_700_000_150_000)
        val b2 = t.upload("big.bin", big, ifMatch = listed)
        pass("chunked replace of the version we saw -> ETag ${b2.etag}")
        expect412("chunked replace with the old ETag") { t.upload("big.bin", big, ifMatch = listed) }

        println("\nDownloads")
        val serverBig = dav.stat("big.bin")!!
        val got = File(tmp, "down/big.bin")
        val d1 = t.download("big.bin", got, serverBig.etag)
        val expected = sha(big)
        if (sha(got) == expected) pass("download matches what was uploaded") else failed("download differs")
        if (d1.fileId > 0) pass("GET sends OC-FileId (${d1.fileId})") else note("GET sends no OC-FileId; the caller keeps the listing's file ID")
        // Cut it short, as if the connection dropped, then resume.
        val part = Transfers.partFile(got)
        got.copyTo(part, overwrite = true); java.io.RandomAccessFile(part, "rw").use { it.setLength(3L * 1024 * 1024) }
        File(part.parentFile, part.name + "-etag").writeText(d1.etag)
        got.delete()
        val before = dav.requestCount
        t.download("big.bin", got, d1.etag)
        if (sha(got) == expected) pass("resumed download matches (${dav.requestCount - before} request)") else failed("resumed download differs")
    } catch (e: Exception) {
        failed("stopped: ${e.message}")
    } finally {
        tmp.deleteRecursively()
    }
    println(if (bad == 0) "\nAll checks passed. Left on the server: /$remote/write-test/$run/" else "\n$bad check(s) failed. Left on the server: /$remote/write-test/$run/")
    if (bad > 0) kotlin.system.exitProcess(1)
}

private fun sha(f: File): String = MessageDigest.getInstance("SHA-256").let { md ->
    f.inputStream().use { s -> val b = ByteArray(65536); while (true) { val n = s.read(b); if (n < 0) break; md.update(b, 0, n) } }
    md.digest().joinToString("") { "%02x".format(it) }
}
