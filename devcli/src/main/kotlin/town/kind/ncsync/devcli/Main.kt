package town.kind.ncsync.devcli

import okhttp3.OkHttpClient
import town.kind.ncsync.engine.Account
import town.kind.ncsync.engine.DryRun
import town.kind.ncsync.engine.FileRecord
import town.kind.ncsync.engine.IgnoreFile
import town.kind.ncsync.engine.IgnoreRule
import town.kind.ncsync.engine.IgnoreRules
import town.kind.ncsync.engine.InMemoryStateStore
import town.kind.ncsync.engine.LocalScanner
import town.kind.ncsync.engine.LoginFlow
import town.kind.ncsync.engine.Records
import town.kind.ncsync.engine.RemoteEntry
import town.kind.ncsync.engine.RemoteIndex
import town.kind.ncsync.engine.RemoteLister
import town.kind.ncsync.engine.ServerProbe
import town.kind.ncsync.engine.SyncEngine
import town.kind.ncsync.engine.WebDav
import town.kind.ncsync.engine.localSnapshot
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

/**
 * A tool for the hand-run server tests. Read-only, except `write-test`, which
 * writes only to a new folder under the given test folder. It never writes to
 * the local folder. The only file it writes is the state file
 * you name with --state, and only with the `baseline` command.
 *
 * The app password comes from NCSYNC_APP_PASSWORD, or is asked for at a
 * hidden prompt. It is never printed or saved.
 */
private const val USAGE = """ncsync-dev: checks of the sync engine against a real server (read-only except write-test, sync-test and cleanup).

  ncsync-dev login    [--server URL]
             Signs in with Login Flow v2: opens the server's sign-in page in the browser, waits for
             you to approve, then checks the new app password works. It shows as "ncsync" in
             Settings > Security > Devices & sessions. Not printed or kept; revoke it there after.
  ncsync-dev probe    [--server URL] [--user LOGIN]
  ncsync-dev dry-run  [--server URL] [--user LOGIN] --remote FOLDER --local DIR [--state FILE] [--ignore PATTERN]... [--ignore-file FILE]
  ncsync-dev baseline [--server URL] [--user LOGIN] --remote FOLDER --local DIR --state FILE [--ignore ...]

  ncsync-dev write-test [--server URL] [--user LOGIN] --remote FOLDER
             WRITES to the server: makes FOLDER/write-test/run-<time>/ and tests uploads and
             downloads there. Deletes nothing. Use a test folder only.

  ncsync-dev cleanup [--server URL] [--user LOGIN] --remote FOLDER
             DELETES on the server: lists FOLDER/write-test/run-* and FOLDER/sync-test/run-*
             and the trash items from them, asks, then moves the folders to the trash and
             deletes those trash items for good. Nothing outside those folders.

  ncsync-dev sync-test [--server URL] [--user LOGIN] --remote FOLDER [--many N]
             WRITES to the server: syncs a temporary local folder with FOLDER/sync-test/run-<time>/
             a few times (bulk upload, downloads, folder deletes with their ETag). Deletes only
             inside that run folder; the deletes go to the trash bin. Use a test folder only.
             --many N adds a last section: N small files each way plus 3 of 1.5 MiB, synced
             one at a time and then 4 at a time, with the time and requests in flight for each.

  --server, --user  asked for at a prompt when left out. There is no default server; after a
                    run that signs in, they're kept in ~/.config/ncsync-dev/account and offered
                    at the next prompt (Enter keeps them). The app password is never kept.
  --remote   a folder in your Nextcloud files, e.g. ncsync-test (required; the account root is refused)
  --state    the records of the last sync. dry-run reads it if given; baseline writes it,
             recording every path that already matches on both sides.
  --ignore   an ignore pattern (repeatable). --ignore-file reads one pattern per line.
"""

fun main(args: Array<String>) {
    if (args.isEmpty() || args[0] in setOf("-h", "--help", "help")) { print(USAGE); return }
    val cmd = args[0]
    val opts = parse(args.drop(1))
    fun need(k: String) = opts[k]?.firstOrNull() ?: fail("missing --$k")

    if (cmd !in setOf("login", "cleanup", "probe", "dry-run", "baseline", "write-test", "sync-test")) fail("unknown command: $cmd\n\n$USAGE")
    if (cmd == "login") { login(opts["server"]?.firstOrNull()); return }
    if (cmd != "probe" && need("remote").trim('/').isEmpty()) fail("--remote must name a folder, not the account root")
    val saved = SavedAccount.load()
    val server = opts["server"]?.firstOrNull() ?: ask("Server address", saved["server"])
    val user = opts["user"]?.firstOrNull() ?: ask("Login name", saved["user"])
    val appPassword = password()
    val account = Account(server, user, appPassword)
    val http = OkHttpClient.Builder().readTimeout(120, TimeUnit.SECONDS).build()
    try {
        val t0 = System.nanoTime()
        val info = ServerProbe.detect(http, account)
        SavedAccount.save(server, user)   // only once the sign-in worked
        if (cmd == "probe") {
            println("server:       ${account.server}")
            println("product:      ${info.productName ?: "?"} ${info.version ?: "?"}")
            println("DAV user ID:  ${info.userId}${if (info.userId != account.loginName) "  (differs from the login name)" else ""}")
            println("push:         ${info.pushWebSocket ?: "not available (will rely on ETag checks)"}")
            println("bulk upload:  ${if (info.bulkUpload) "yes" else "no"}")
            println("chunking v2:  ${if (info.chunkingV2) "yes" else "no"}")
            return
        }
        if (cmd == "cleanup") { cleanup(http, account, info, need("remote").trim('/'), appPassword); return }
        if (cmd == "write-test") { writeTest(http, account, info, need("remote").trim('/')); return }
        if (cmd == "sync-test") { syncTest(http, account, info, need("remote").trim('/'), opts["many"]?.firstOrNull()?.let { it.toIntOrNull() ?: fail("--many needs a number") } ?: 0); return }
        val remoteRoot = need("remote").trim('/')
        val localRoot = Paths.get(need("local")).toAbsolutePath().normalize()
        val stateFile = opts["state"]?.firstOrNull()?.let { Paths.get(it) }
        if (cmd == "baseline" && stateFile == null) fail("baseline needs --state FILE")

        val rules = buildList {
            opts["ignore"].orEmpty().forEach { add(IgnoreRule(it)) }
            opts["ignore-file"].orEmpty().forEach { f ->
                val parsed = IgnoreFile.parse(Files.readString(Paths.get(f)))
                parsed.unsupported.forEach { System.err.println("ignore file $f: unsupported line skipped: $it") }
                parsed.patterns.forEach { add(IgnoreRule(it)) }
            }
        }

        val store = InMemoryStateStore()
        if (cmd == "dry-run" && stateFile != null && Files.exists(stateFile)) {
            StateFile.read(stateFile, store)
            println("state: ${store.allRecords().size} records, ${store.remoteIndex()?.entries?.size ?: 0} indexed server entries, from $stateFile")
        }

        val dav = WebDav(http, account, info.userId, remoteRoot)
        if (dav.stat() == null) fail("no folder '$remoteRoot' on the server")
        val t1 = System.nanoTime()
        val remote = RemoteLister(dav).snapshot(store)
        val t2 = System.nanoTime()
        val local = localSnapshot(LocalScanner.scan(localRoot))
        val t3 = System.nanoTime()
        println("server: ${account.server}, folder /$remoteRoot: ${remote.snapshot.size} entries" +
            " (${if (remote.fullListing) "full listing" else "from ETags and records"}, ${dav.requestCount} requests, ${ms(t2 - t1)}" +
            "${if (dav.depthInfinityRefused) ", Depth:infinity refused" else ""})")
        println("local:  $localRoot: ${local.size} entries (${ms(t3 - t2)})")
        println("rules:  ${if (rules.isEmpty()) "no ignore rules" else rules.joinToString { it.pattern }}")
        println()

        val plan = SyncEngine(store, IgnoreRules(rules)).plan(local, remote.snapshot)
        if (cmd == "dry-run") {
            print(DryRun.format(plan))
            println()
            println("(sign-in and probe ${ms(t1 - t0)}, total ${ms(System.nanoTime() - t0)})")
        } else {
            // Record every path that already agrees: unchanged ones, and new-on-both-sides that match.
            val agreed = plan.classification.changes.filter {
                it is town.kind.ncsync.engine.Change.Unchanged ||
                    (it is town.kind.ncsync.engine.Change.NewBoth && it.same)
            }.map { it.path }
            val out = InMemoryStateStore()
            for (p in agreed) out.put(Records.of(local[p]!!, remote.snapshot[p]!!))
            out.putRemoteIndex(store.remoteIndex()!!)
            StateFile.write(stateFile!!, out)
            println("baseline: wrote ${agreed.size} records to $stateFile")
            println("left out (not yet the same on both sides): ${plan.classification.changes.size - agreed.size}")
        }
    } catch (e: town.kind.ncsync.engine.DavException) {
        fail("server said: ${e.message}")
    } catch (e: java.io.IOException) {
        fail("couldn't reach the server: ${e.message}")
    } finally {
        http.dispatcher.executorService.shutdown()
        http.connectionPool.evictAll()
    }
}

/** Login Flow v2 against a real server. The app password stays in memory and is dropped at the end. */
private fun login(serverOpt: String?) {
    val saved = SavedAccount.load()
    val server = serverOpt ?: ask("Server address", saved["server"])
    val http = OkHttpClient.Builder().readTimeout(60, TimeUnit.SECONDS).build()
    try {
        val flow = LoginFlow(http)
        val started = flow.start(server)
        println("Open this page and approve the sign-in (good for 20 minutes):\n  ${started.loginUrl}")
        runCatching { ProcessBuilder("xdg-open", started.loginUrl).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start() }
        println("Waiting for the approval...")
        val ok = flow.await(started)
        println("approved: ${ok.loginName} @ ${ok.server}")
        val info = ServerProbe.detect(http, ok.account())
        println("the new app password works: DAV user ID ${info.userId}, ${info.productName ?: "?"} ${info.version ?: "?"}")
        SavedAccount.save(server, ok.loginName)
        println("It wasn't printed or kept. Revoke \"ncsync\" in Settings > Security > Devices & sessions when you're done.")
    } catch (e: town.kind.ncsync.engine.LoginTimedOut) {
        fail(e.message!!)
    } catch (e: town.kind.ncsync.engine.DavException) {
        fail("server said: ${e.message}")
    } catch (e: java.io.IOException) {
        fail("couldn't reach the server: ${e.message}")
    } finally {
        http.dispatcher.executorService.shutdown()
        http.connectionPool.evictAll()
    }
}

private fun ms(nanos: Long) = "%.2f s".format(nanos / 1e9)

/** Asks for a value; Enter keeps [default], if there is one. */
private fun ask(prompt: String, default: String? = null): String {
    val console = System.console() ?: return default ?: fail("no terminal to ask in; pass it as an option")
    return console.readLine(if (default != null) "$prompt [$default]: " else "$prompt: ")?.trim()?.ifEmpty { null }
        ?: default ?: fail("nothing entered")
}

/**
 * The server address and login name from the last run that signed in, in
 * `$XDG_CONFIG_HOME/ncsync-dev/account` (default `~/.config`). Never the app password.
 */
private object SavedAccount {
    private val file = java.io.File(System.getenv("XDG_CONFIG_HOME")?.takeIf { it.isNotEmpty() } ?: (System.getProperty("user.home") + "/.config"), "ncsync-dev/account")

    fun load(): Map<String, String> = runCatching {
        file.readLines().mapNotNull { l -> l.split('=', limit = 2).takeIf { it.size == 2 }?.let { it[0].trim() to it[1].trim() } }.toMap()
    }.getOrDefault(emptyMap())

    fun save(server: String, user: String) {
        if (load() == mapOf("server" to server, "user" to user)) return
        runCatching { file.parentFile.mkdirs(); file.writeText("server=$server\nuser=$user\n") }
            .onFailure { System.err.println("(couldn't save the server and login name to $file: ${it.message})") }
    }
}

private fun password(): String {
    System.getenv("NCSYNC_APP_PASSWORD")?.takeIf { it.isNotEmpty() }?.let { return it }
    val console = System.console() ?: fail("no terminal for the password prompt; set NCSYNC_APP_PASSWORD in this shell instead")
    val pw = console.readPassword("App password (hidden): ") ?: fail("no password given")
    return String(pw).also { pw.fill(' ') }
}

private fun parse(args: List<String>): Map<String, List<String>> {
    val out = linkedMapOf<String, MutableList<String>>()
    var i = 0
    while (i < args.size) {
        val a = args[i]
        if (!a.startsWith("--") || i + 1 >= args.size) fail("bad argument: $a\n\n$USAGE")
        out.getOrPut(a.removePrefix("--")) { mutableListOf() } += args[i + 1]
        i += 2
    }
    return out
}

private fun fail(msg: String): Nothing {
    System.err.println(msg)
    exitProcess(2)
}

/** A plain tab-separated dump of records, for testing between runs. Not the app's format. */
object StateFile {
    private const val HEADER = "# ncsync-dev state v1"

    /** Lines: `rec` (a sync record), `idx` (an entry of the server index), `root` (the index's root ETag). */
    fun write(file: Path, store: InMemoryStateStore) {
        val lines = mutableListOf(HEADER)
        store.remoteIndex()?.let { ix ->
            lines += "root\t${esc(ix.rootEtag)}"
            ix.entries.sortedBy { it.path }.forEach { e ->
                lines += listOf("idx", esc(e.path), if (e.isDir) "d" else "f", e.fileId, esc(e.etag), e.mtime, e.size).joinToString("\t")
            }
        }
        store.allRecords().sortedBy { it.path }.forEach { r ->
            lines += listOf("rec", esc(r.path), if (r.isDir) "d" else "f", r.fileId, esc(r.etag), r.localMtime, r.localSize, r.remoteMtime).joinToString("\t")
        }
        Files.write(file, lines)
    }

    fun read(file: Path, store: InMemoryStateStore) {
        val lines = Files.readAllLines(file)
        require(lines.firstOrNull() == HEADER) { "$file is not an ncsync-dev state file" }
        var root: String? = null
        val idx = mutableListOf<RemoteEntry>()
        for (line in lines.drop(1)) {
            val f = line.split('\t')
            when (f[0]) {
                "root" -> root = unesc(f[1])
                "idx" -> idx += RemoteEntry(unesc(f[1]), f[2] == "d", f[3].toLong(), unesc(f[4]), f[5].toLong(), f[6].toLong())
                "rec" -> store.put(FileRecord(unesc(f[1]), f[2] == "d", f[3].toLong(), unesc(f[4]), f[5].toLong(), f[6].toLong(), f[7].toLong()))
            }
        }
        if (root != null) store.putRemoteIndex(RemoteIndex(root, idx))
    }

    private fun esc(s: String) = s.replace("\\", "\\\\").replace("\t", "\\t").replace("\n", "\\n")
    private fun unesc(s: String) = buildString {
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '\\' && i + 1 < s.length) {
                append(when (s[i + 1]) { 't' -> '\t'; 'n' -> '\n'; else -> s[i + 1] }); i += 2
            } else { append(c); i++ }
        }
    }
}
